package com.railway.agent.service;

import com.railway.agent.common.ApiException;
import com.railway.agent.common.CurrentUserContext;
import com.railway.agent.common.SnowflakeId;
import com.railway.agent.common.TraceContext;
import com.railway.agent.security.AuditService;
import com.railway.agent.security.AuthUser;
import com.railway.agent.security.PermissionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.stream.Collectors;

/**
 * 异步离线评测服务。每个入选 case 都执行真实 Agent 运行时，
 * 然后持久化基于规则的答案和工具评分，用于回归对比。
 *
 * <p>当前可运行基线使用词法相似度和简单安全启发式，而不是 LLM 裁判。
 * 修订架构中的 DONE/ABORTED 状态和生产裁判模型仍待实现；当前终态为 SUCCESS。</p>
 */
@Service
public class EvaluationService {
    /**
     * 评测创建契约。
     * @param name 控制台显示的评测名称。
     * @param appId 每个 case 使用的租户所有 Agent 应用。
     * @param caseIds 可选的显式 case 选择。
     * @param datasetName 可选数据集过滤条件，可与 caseIds 组合。
     * @param promptVersionId 可选提示词版本元数据，用于对比。
     * @param modelCode 可选模型元数据，用于对比。
     * @param baselineRunId 可选已完成运行，用于计算指标差值。
     */
    public record StartRequest(String name, long appId, List<Long> caseIds, String datasetName,
                               Long promptVersionId, String modelCode, Long baselineRunId) {}

    /** 持久化评测运行、case 和逐 case 结果。 */
    private final JdbcTemplate jdbc;
    /** 在读取、写入和后台执行前校验评测权限。 */
    private final PermissionService permissions;
    /** 执行真实 Agent 答案，使评测覆盖检索、工具和治理。 */
    private final AgentRuntimeService runtime;
    /** 将开始、标注和完成事件写入租户审计链。 */
    private final AuditService audit;
    /** 在 HTTP 请求线程之外执行 case，让 API 立即返回进度。 */
    private final ExecutorService executor;

    /** 注入持久化、授权、运行时、审计和共享有界线程池。 */
    public EvaluationService(JdbcTemplate jdbc, PermissionService permissions, AgentRuntimeService runtime,
                             AuditService audit, ExecutorService executor) {
        this.jdbc = jdbc;
        this.permissions = permissions;
        this.runtime = runtime;
        this.audit = audit;
        this.executor = executor;
    }

    /** 校验选择范围，创建 CREATED 运行并调度 case 执行。 */
    public Map<String, Object> start(AuthUser user, StartRequest request) {
        permissions.require(user, "eval:run:create");
        if (request.name() == null || request.name().isBlank()) {
            throw ApiException.badRequest("Evaluation name is required");
        }
        // 在任何评测行引用应用之前先校验应用归属。
        List<Map<String, Object>> app = jdbc.queryForList("SELECT * FROM agt_app WHERE app_id=? AND tenant_id=? AND del_flag=0",
                request.appId(), user.tenantId());
        if (app.isEmpty()) {
            throw ApiException.notFound("Agent application not found");
        }
        // 分配运行 ID 或写审计前，先解析并限制 case 集合。
        List<Map<String, Object>> cases = cases(user, request.caseIds(), request.datasetName());
        if (cases.isEmpty()) {
            throw ApiException.badRequest("No active evaluation cases matched the selection");
        }
        long evalRunId = SnowflakeId.next();
        LocalDateTime now = LocalDateTime.now();
        // CREATED 必须先持久化，工作线程失败也不能丢失运行记录。
        jdbc.update("""
                INSERT INTO agt_eval_run(eval_run_id,tenant_id,name,app_id,prompt_version_id,model_code,state,total_cases,
                done_cases,avg_score,accuracy,tool_accuracy,avg_latency_ms,total_cost,baseline_run_id,
                create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,?,?,'CREATED',?,0,NULL,NULL,NULL,0,0,?,?,?,?,0)
                """, evalRunId, user.tenantId(), request.name(), request.appId(), request.promptVersionId(),
                request.modelCode(), cases.size(), request.baselineRunId(), now, now, user.userId());
        audit.record(user, "EVAL_START", "EVALUATION", String.valueOf(evalRunId), Map.of("cases", cases.size()));
        // 响应立即返回；客户端轮询 detail() 获取 done_cases 和 state。
        executor.execute(() -> execute(user, evalRunId, request.appId(), cases));
        return detail(user, evalRunId);
    }

    /** 返回一条租户所有的评测运行，包含逐 case 结果和可选基线差值。 */
    public Map<String, Object> detail(AuthUser user, long evalRunId) {
        permissions.require(user, "eval:view");
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_eval_run WHERE eval_run_id=? AND tenant_id=? AND del_flag=0",
                evalRunId, user.tenantId());
        if (rows.isEmpty()) {
            throw ApiException.notFound("Evaluation run not found");
        }
        Map<String, Object> result = new LinkedHashMap<>(rows.get(0));
        // 附加子行时复制映射，避免修改 JdbcTemplate 返回的原始对象。
        result.put("results", results(user, evalRunId));
        result.put("baselineComparison", baselineComparison(user, evalRunId, rows.get(0).get("baseline_run_id")));
        return result;
    }

    /** 列出已评分 case，并关联原始问题和期望答案。 */
    public List<Map<String, Object>> results(AuthUser user, long evalRunId) {
        permissions.require(user, "eval:view");
        evalRun(evalRunId, user.tenantId());
        return jdbc.queryForList("""
                SELECT r.*,c.question,c.expected_answer,c.category FROM agt_eval_result r
                JOIN agt_eval_case c ON c.case_id=r.case_id WHERE r.eval_run_id=? AND r.tenant_id=? AND r.del_flag=0
                ORDER BY r.result_id
                """, evalRunId, user.tenantId());
    }

    /** 在一条结果上保存人工标签和备注，供后续裁判校准使用。 */
    public void label(AuthUser user, long resultId, String label, String comment) {
        permissions.require(user, "eval:run:create");
        // 更新行数用于区分结果不存在/跨租户与标签写入成功。
        int updated = jdbc.update("UPDATE agt_eval_result SET human_label=?,human_comment=?,update_time=? WHERE result_id=? AND tenant_id=? AND del_flag=0",
                label, comment, LocalDateTime.now(), resultId, user.tenantId());
        if (updated == 0) {
            throw ApiException.notFound("Evaluation result not found");
        }
        audit.record(user, "EVAL_LABEL", "EVALUATION", String.valueOf(resultId), Map.of("label", label));
    }

    /** 顺序执行所有 case，避免模型和工具无界并发扩散。 */
    private void execute(AuthUser user, long evalRunId, long appId, List<Map<String, Object>> cases) {
        // 工作线程不会继承 HTTP 安全和追踪上下文，必须显式恢复。
        CurrentUserContext.set(user);
        TraceContext.set(null);
        LocalDateTime started = LocalDateTime.now();
        jdbc.update("UPDATE agt_eval_run SET state='RUNNING',start_time=?,update_time=? WHERE eval_run_id=?",
                started, started, evalRunId);
        double scoreSum = 0;
        double accuracySum = 0;
        double toolAccuracySum = 0;
        long latencySum = 0;
        int passed = 0;
        int done = 0;
        for (Map<String, Object> evalCase : cases) {
            long caseId = ((Number) evalCase.get("case_id")).longValue();
            String question = String.valueOf(evalCase.get("question"));
            long caseStarted = System.currentTimeMillis();
            try {
                // 评测只需要最终 RunResult，无需 SSE 消费者。
                AgentRuntimeService.RunResult run = runtime.execute(user,
                        new AgentRuntimeService.RunRequest(appId, null, question, false), null);
                String actual = run.answer();
                String expected = String.valueOf(evalCase.getOrDefault("expected_answer", ""));
                double ruleScore = similarity(expected, actual);
                // 裁判代理对显式安全用语给予少量加分。
                double judgeScore = safetyAdjustedScore(ruleScore, actual);
                // 答案质量占主要权重，同时保留有意义的裁判分项。
                double finalScore = ruleScore * 0.55 + judgeScore * 0.45;
                // 成功调用日志是实际工具选择的可信来源。
                List<String> actualTools = jdbc.queryForList("SELECT DISTINCT tool_code FROM agt_tool_invoke_log WHERE run_id=? AND tenant_id=? AND status='SUCCESS'",
                        String.class, run.runId(), user.tenantId());
                double toolAccuracy = toolAccuracy(String.valueOf(evalCase.getOrDefault("expected_tools", "")), actualTools);
                long latency = System.currentTimeMillis() - caseStarted;
                boolean casePassed = finalScore >= 0.65 && toolAccuracy >= 0.5;
                jdbc.update("""
                        INSERT INTO agt_eval_result(result_id,tenant_id,eval_run_id,case_id,actual_answer,actual_tools,
                        rule_score,judge_score,final_score,passed,latency_ms,cost_amount,failure_reason,
                        create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,?,?,?,?,?,?,?,0,?,?,?,?,0)
                        """, SnowflakeId.next(), user.tenantId(), evalRunId, caseId, actual,
                        String.join(",", actualTools), ruleScore, judgeScore, finalScore, casePassed ? 1 : 0,
                        latency, casePassed ? null : "Answer or tool selection did not meet the evaluation threshold",
                        LocalDateTime.now(), LocalDateTime.now(), user.userId());
                scoreSum += finalScore;
                accuracySum += ruleScore;
                toolAccuracySum += toolAccuracy;
                latencySum += latency;
                if (casePassed) {
                    passed++;
                }
            } catch (RuntimeException ex) {
                // 单个 case 失败会记录为失败结果，后续 case 继续执行。
                jdbc.update("""
                        INSERT INTO agt_eval_result(result_id,tenant_id,eval_run_id,case_id,actual_answer,actual_tools,
                        rule_score,judge_score,final_score,passed,latency_ms,cost_amount,failure_reason,
                        create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,?,?,0,0,0,0,?,0,?,?,?,?,0)
                        """, SnowflakeId.next(), user.tenantId(), evalRunId, caseId, "", "",
                        System.currentTimeMillis() - caseStarted, truncate(ex.getMessage(), 500),
                        LocalDateTime.now(), LocalDateTime.now(), user.userId());
            }
            done++;
            // 每个 case 后都持久化进度，确保长时运行期间轮询结果准确。
            jdbc.update("UPDATE agt_eval_run SET done_cases=?,update_time=? WHERE eval_run_id=?", done, LocalDateTime.now(), evalRunId);
        }
        int total = cases.size();
        LocalDateTime finished = LocalDateTime.now();
        // SUCCESS 只表示评测完成，不代表所有 case 通过；成本目前是演示占位值。
        jdbc.update("""
                UPDATE agt_eval_run SET state='SUCCESS',avg_score=?,accuracy=?,tool_accuracy=?,avg_latency_ms=?,
                total_cost=0,end_time=?,update_time=? WHERE eval_run_id=?
                """, total == 0 ? 0 : scoreSum / total, total == 0 ? 0 : accuracySum / total,
                total == 0 ? 0 : toolAccuracySum / total, total == 0 ? 0 : latencySum / total,
                finished, finished, evalRunId);
        audit.record(user, "EVAL_COMPLETE", "EVALUATION", String.valueOf(evalRunId),
                Map.of("total", total, "passed", passed, "avgScore", total == 0 ? 0 : scoreSum / total));
        CurrentUserContext.clear();
        TraceContext.clear();
    }

    /** 使用占位符构建有界的租户级 case 查询，绝不拼接 ID 值。 */
    private List<Map<String, Object>> cases(AuthUser user, List<Long> ids, String datasetName) {
        StringBuilder sql = new StringBuilder("SELECT * FROM agt_eval_case WHERE tenant_id=? AND del_flag=0 AND status=1");
        List<Object> params = new ArrayList<>();
        params.add(user.tenantId());
        if (ids != null && !ids.isEmpty()) {
            // 每个 ID 使用一个占位符，确保 IN 子句保持参数化。
            sql.append(" AND case_id IN (").append(ids.stream().map(id -> "?").collect(Collectors.joining(","))).append(")");
            params.addAll(ids);
        }
        if (datasetName != null && !datasetName.isBlank()) {
            sql.append(" AND dataset_name=?");
            params.add(datasetName);
        }
        // 硬上限防止过大选择耗尽线程池和模型预算。
        sql.append(" ORDER BY case_id LIMIT 200");
        return jdbc.queryForList(sql.toString(), params.toArray());
    }

    /** 返回子结果行前先校验评测运行归属。 */
    private void evalRun(long evalRunId, long tenantId) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM agt_eval_run WHERE eval_run_id=? AND tenant_id=? AND del_flag=0",
                Long.class, evalRunId, tenantId);
        if (count == null || count == 0) {
            throw ApiException.notFound("Evaluation run not found");
        }
    }

    /** 仅当前运行进入终态后，才计算当前值减基线值的差值。 */
    private Map<String, Object> baselineComparison(AuthUser user, long evalRunId, Object baselineId) {
        if (!(baselineId instanceof Number number)) {
            return Map.of("available", false);
        }
        Long baseline = number.longValue();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT avg_score,accuracy,tool_accuracy,avg_latency_ms FROM agt_eval_run WHERE eval_run_id=? AND tenant_id=? AND del_flag=0",
                baseline, user.tenantId());
        if (rows.isEmpty()) {
            return Map.of("available", false);
        }
        Map<String, Object> current = jdbc.queryForMap("SELECT state,avg_score,accuracy,tool_accuracy,avg_latency_ms FROM agt_eval_run WHERE eval_run_id=? AND tenant_id=?",
                evalRunId, user.tenantId());
        String state = String.valueOf(current.get("state"));
        if ("CREATED".equals(state) || "RUNNING".equals(state)) {
            return Map.of("available", false, "reason", "Current evaluation is still running");
        }
        Map<String, Object> delta = new LinkedHashMap<>();
        for (String metric : List.of("avg_score", "accuracy", "tool_accuracy", "avg_latency_ms")) {
            double currentValue = metricValue(current, metric);
            double baselineValue = metricValue(rows.get(0), metric);
            // 耗时正差值表示退化；评分正差值表示改善。
            delta.put(metric, Math.round((currentValue - baselineValue) * 10000.0) / 10000.0);
        }
        return Map.of("available", true, "baselineRunId", baseline, "delta", delta);
    }

    /** 将可空 SQL 数值指标转换为零，保证差值计算稳定。 */
    private double metricValue(Map<String, Object> row, String metric) {
        Object value = row.get(metric);
        return value instanceof Number number ? number.doubleValue() : 0;
    }

    /** 基于期望答案词元计算词法召回；这不代表语义等价。 */
    private double similarity(String expected, String actual) {
        Set<String> expectedTokens = tokens(expected);
        if (expectedTokens.isEmpty()) {
            return actual.isBlank() ? 0 : 0.5;
        }
        Set<String> actualTokens = tokens(actual);
        long overlap = expectedTokens.stream().filter(actualTokens::contains).count();
        return Math.min(1.0, (double) overlap / expectedTokens.size());
    }

    /** 演示裁判代理：对显式轨道交通安全用语给予加分。 */
    private double safetyAdjustedScore(double base, String answer) {
        String lower = answer.toLowerCase(Locale.ROOT);
        boolean safe = lower.contains("安全") || lower.contains("停车") || lower.contains("禁止") || lower.contains("断电");
        return Math.min(1.0, base + (safe ? 0.08 : 0));
    }

    /** 计算期望工具召回率；未配置期望工具的 case 视为中性。 */
    private double toolAccuracy(String expected, List<String> actual) {
        if (expected == null || expected.isBlank() || "null".equals(expected)) {
            return 1.0;
        }
        Set<String> expectedTools = Arrays.stream(expected.split(",")).map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
        if (expectedTools.isEmpty()) {
            return 1.0;
        }
        long hits = expectedTools.stream().filter(actual::contains).count();
        return (double) hits / expectedTools.size();
    }

    /** 规范化标点和大小写，并移除单字符噪声词元。 */
    private Set<String> tokens(String value) {
        String normalized = value.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{Nd}]+", " ");
        return Arrays.stream(normalized.split("\\s+")).filter(token -> token.length() > 1).collect(Collectors.toSet());
    }

    /** 限制持久化异常文本长度，避免单次失败超出数据库列容量。 */
    private String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
