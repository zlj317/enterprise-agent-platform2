package com.railway.agent.core;

import com.railway.agent.common.AccessControl;
import com.railway.agent.common.event.OutboxRepository;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.contract.IdGenerator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;

/** 异步离线评测服务；每个 case 调用真实 Agent 运行时并持久化可解释评分。 */
@Service
public class EvaluationService {
    /** 单次评测最多执行两百个 case，避免模型预算和线程池被无界耗尽。 */
    private static final int MAX_CASES = 200;
    /** 评测创建请求，字段与单体版前端契约完全一致。 */
    public record StartRequest(String name, long appId, List<Long> caseIds, String datasetName,
                               Long promptVersionId, String modelCode, Long baselineRunId) {
    }

    /** 评测事实和进度持久化。 */
    private final JdbcTemplate jdbc;
    /** 真实 Agent 编排运行时。 */
    private final AgentRuntimeService runtime;
    /** 有界异步执行器。 */
    private final Executor executor;
    /** 运行事件和审计 Outbox JSON。 */
    private final ObjectMapper mapper;
    /** 审计事件 Outbox。 */
    private final OutboxRepository outbox;

    /** 注入评测依赖。 */
    public EvaluationService(JdbcTemplate jdbc, AgentRuntimeService runtime,
                             @Qualifier("agentExecutor") Executor executor,
                             ObjectMapper mapper, OutboxRepository outbox) {
        this.jdbc = jdbc;
        this.runtime = runtime;
        this.executor = executor;
        this.mapper = mapper;
        this.outbox = outbox;
    }

    /** 校验应用和 case 范围，创建 CREATED 运行并在事务提交后启动异步执行。 */
    @Transactional
    public Map<String, Object> start(CallContext context, StartRequest request) {
        AccessControl.require(context, "eval:run:create");
        if (request.name() == null || request.name().isBlank()) {
            throw ApiException.badRequest("Evaluation name is required");
        }
        List<Map<String, Object>> apps = jdbc.queryForList("SELECT app_id FROM agt_app WHERE app_id=? " +
                "AND tenant_id=? AND del_flag=0", request.appId(), context.tenantId());
        if (apps.isEmpty()) {
            throw ApiException.notFound("Agent application not found");
        }
        if (request.baselineRunId() != null) {
            Long baseline = jdbc.queryForObject("SELECT COUNT(*) FROM agt_eval_run WHERE eval_run_id=? " +
                    "AND tenant_id=? AND del_flag=0", Long.class, request.baselineRunId(), context.tenantId());
            if (baseline == null || baseline == 0) {
                throw ApiException.notFound("Baseline evaluation run not found");
            }
        }
        List<Map<String, Object>> cases = cases(context, request.caseIds(), request.datasetName());
        if (cases.isEmpty()) {
            throw ApiException.badRequest("No active evaluation cases matched the selection");
        }
        long evalRunId = IdGenerator.next();
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("INSERT INTO agt_eval_run(eval_run_id,tenant_id,name,app_id,prompt_version_id,model_code," +
                        "state,total_cases,done_cases,avg_score,accuracy,tool_accuracy,avg_latency_ms,total_cost," +
                        "baseline_run_id,create_time,update_time,create_by,del_flag) " +
                        "VALUES(?,?,?,?,?,?,'CREATED',?,0,NULL,NULL,NULL,0,0,?,?,?,?,0)", evalRunId,
                context.tenantId(), request.name(), request.appId(), request.promptVersionId(), request.modelCode(),
                cases.size(), request.baselineRunId(), now, now, context.userId());
        appendAudit(context, "EVAL_START", String.valueOf(evalRunId), Map.of("cases", cases.size()));
        List<Map<String, Object>> selected = List.copyOf(cases);
        afterCommit(() -> schedule(context, evalRunId, request.appId(), selected));
        return detail(context, evalRunId);
    }

    /** 返回评测运行、逐 case 结果和可选基线差值。 */
    public Map<String, Object> detail(CallContext context, long evalRunId) {
        AccessControl.require(context, "eval:view");
        Map<String, Object> run = requireRun(context, evalRunId);
        Map<String, Object> result = new LinkedHashMap<>(run);
        result.put("results", results(context, evalRunId));
        result.put("baselineComparison", baselineComparison(context, evalRunId, run.get("baseline_run_id")));
        return result;
    }

    /** 返回关联原始问题和期望答案的评分结果。 */
    public List<Map<String, Object>> results(CallContext context, long evalRunId) {
        AccessControl.require(context, "eval:view");
        requireRun(context, evalRunId);
        return jdbc.queryForList("SELECT r.*,c.question,c.expected_answer,c.category,c.expected_tools " +
                "FROM agt_eval_result r JOIN agt_eval_case c ON c.case_id=r.case_id AND c.tenant_id=r.tenant_id " +
                "WHERE r.eval_run_id=? AND r.tenant_id=? AND r.del_flag=0 ORDER BY r.result_id",
                evalRunId, context.tenantId());
    }

    /** 保存人工标签和备注，不修改机器评分。 */
    @Transactional
    public void label(CallContext context, long resultId, String label, String comment) {
        AccessControl.require(context, "eval:run:create");
        if (label == null || label.isBlank()) {
            throw ApiException.badRequest("Evaluation label is required");
        }
        int updated = jdbc.update("UPDATE agt_eval_result SET human_label=?,human_comment=?,update_time=? " +
                "WHERE result_id=? AND tenant_id=? AND del_flag=0", label, comment, LocalDateTime.now(),
                resultId, context.tenantId());
        if (updated == 0) {
            throw ApiException.notFound("Evaluation result not found");
        }
        appendAudit(context, "EVAL_LABEL", String.valueOf(resultId), Map.of("label", label));
    }

    /** 提交后调度异步执行；线程池拒绝时把评测明确标记为 FAILED。 */
    private void schedule(CallContext context, long evalRunId, long appId, List<Map<String, Object>> cases) {
        try {
            executor.execute(() -> execute(context, evalRunId, appId, cases));
        } catch (RuntimeException ex) {
            LocalDateTime now = LocalDateTime.now();
            jdbc.update("UPDATE agt_eval_run SET state='FAILED',end_time=?,update_time=? WHERE eval_run_id=?",
                    now, now, evalRunId);
        }
    }

    /** 顺序执行 case；单 case 失败不会阻止其余评测。 */
    private void execute(CallContext context, long evalRunId, long appId, List<Map<String, Object>> cases) {
        CallContext previous = CallContextHolder.current();
        CallContextHolder.set(context);
        try {
            LocalDateTime started = LocalDateTime.now();
            int claimed = jdbc.update("UPDATE agt_eval_run SET state='RUNNING',start_time=?,update_time=? " +
                    "WHERE eval_run_id=? AND tenant_id=? AND state='CREATED'", started, started, evalRunId,
                    context.tenantId());
            if (claimed == 0) {
                return;
            }
            double scoreSum = 0D;
            double accuracySum = 0D;
            double toolAccuracySum = 0D;
            long latencySum = 0L;
            int passed = 0;
            int done = 0;
            for (Map<String, Object> evalCase : cases) {
                long caseId = number(evalCase.get("case_id"));
                if (hasResult(evalRunId, caseId, context.tenantId())) {
                    done++;
                    continue;
                }
                String question = text(evalCase.get("question"));
                long caseStarted = System.currentTimeMillis();
                try {
                    String runKey = "evaluation:" + evalRunId + ":" + caseId;
                    AgentRuntimeService.RunResult run = runtime.execute(context,
                            new AgentRuntimeService.RunRequest(appId, null, question, false), runKey, null);
                    String actual = run.answer() == null ? "" : run.answer();
                    String expected = text(evalCase.get("expected_answer"));
                    double ruleScore = similarity(expected, actual);
                    double judgeScore = safetyAdjustedScore(ruleScore, actual);
                    double finalScore = ruleScore * 0.55D + judgeScore * 0.45D;
                    List<String> actualTools = runTools(run.runId(), context.tenantId());
                    double toolAccuracy = toolAccuracy(text(evalCase.get("expected_tools")), actualTools);
                    long latency = System.currentTimeMillis() - caseStarted;
                    boolean casePassed = finalScore >= 0.65D && toolAccuracy >= 0.5D;
                    LocalDateTime now = LocalDateTime.now();
                    jdbc.update("INSERT INTO agt_eval_result(result_id,tenant_id,eval_run_id,case_id,actual_answer," +
                                    "actual_tools,rule_score,judge_score,final_score,passed,latency_ms,cost_amount," +
                                    "failure_reason,create_time,update_time,create_by,del_flag) " +
                                    "VALUES(?,?,?,?,?,?,?,?,?,?,?,0,?,?,?,?,0)", IdGenerator.next(),
                            context.tenantId(), evalRunId, caseId, actual, String.join(",", actualTools),
                            ruleScore, judgeScore, finalScore, casePassed ? 1 : 0, latency,
                            casePassed ? null : "Answer or tool selection did not meet the evaluation threshold",
                            now, now, context.userId());
                    scoreSum += finalScore;
                    accuracySum += ruleScore;
                    toolAccuracySum += toolAccuracy;
                    latencySum += latency;
                    if (casePassed) {
                        passed++;
                    }
                } catch (RuntimeException ex) {
                    LocalDateTime now = LocalDateTime.now();
                    jdbc.update("INSERT INTO agt_eval_result(result_id,tenant_id,eval_run_id,case_id,actual_answer," +
                                    "actual_tools,rule_score,judge_score,final_score,passed,latency_ms,cost_amount," +
                                    "failure_reason,create_time,update_time,create_by,del_flag) " +
                                    "VALUES(?,?,?,?,?,?,0,0,0,0,?,0,?,?,?,?,0)", IdGenerator.next(),
                            context.tenantId(), evalRunId, caseId, "", "",
                            System.currentTimeMillis() - caseStarted, truncate(safeMessage(ex), 500),
                            now, now, context.userId());
                }
                done++;
                jdbc.update("UPDATE agt_eval_run SET done_cases=?,update_time=? WHERE eval_run_id=?",
                        done, LocalDateTime.now(), evalRunId);
            }
            int total = cases.size();
            LocalDateTime finished = LocalDateTime.now();
            jdbc.update("UPDATE agt_eval_run SET state='SUCCESS',avg_score=?,accuracy=?,tool_accuracy=?," +
                            "avg_latency_ms=?,total_cost=0,end_time=?,update_time=? WHERE eval_run_id=? AND state='RUNNING'",
                    total == 0 ? 0D : scoreSum / total, total == 0 ? 0D : accuracySum / total,
                    total == 0 ? 0D : toolAccuracySum / total, total == 0 ? 0L : latencySum / total,
                    finished, finished, evalRunId);
            appendAudit(context, "EVAL_COMPLETE", String.valueOf(evalRunId),
                    Map.of("total", total, "passed", passed, "avgScore", total == 0 ? 0D : scoreSum / total));
        } finally {
            // 线程池会复用线程，必须恢复进入前的上下文而不是直接清除。
            CallContextHolder.set(previous);
        }
    }

    /** 参数化选择启用 case，并硬限制为两百条。 */
    private List<Map<String, Object>> cases(CallContext context, List<Long> ids, String datasetName) {
        StringBuilder sql = new StringBuilder("SELECT * FROM agt_eval_case WHERE tenant_id=? " +
                "AND del_flag=0 AND status=1");
        List<Object> params = new ArrayList<>();
        params.add(context.tenantId());
        if (ids != null && !ids.isEmpty()) {
            sql.append(" AND case_id IN (")
                    .append(ids.stream().map(id -> "?").collect(Collectors.joining(","))).append(')');
            params.addAll(ids);
        }
        if (datasetName != null && !datasetName.isBlank()) {
            sql.append(" AND dataset_name=?");
            params.add(datasetName);
        }
        sql.append(" ORDER BY case_id LIMIT ?");
        params.add(MAX_CASES);
        return jdbc.queryForList(sql.toString(), params.toArray());
    }

    /** 判断同一 case 是否已有结果，支持工作线程意外重入时跳过。 */
    private boolean hasResult(long evalRunId, long caseId, long tenantId) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM agt_eval_result WHERE eval_run_id=? " +
                "AND case_id=? AND tenant_id=? AND del_flag=0", Long.class, evalRunId, caseId, tenantId);
        return count != null && count > 0;
    }

    /** 从 Agent Core 自有的运行事件中提取成功工具名，不跨域读取 MCP 表。 */
    private List<String> runTools(long runId, long tenantId) {
        List<String> payloads = jdbc.queryForList("SELECT payload FROM agt_run_event WHERE run_id=? " +
                "AND tenant_id=? AND event_type='tool_completed' ORDER BY seq", String.class, runId, tenantId);
        Set<String> tools = new LinkedHashSet<>();
        for (String payload : payloads) {
            try {
                JsonNode event = mapper.readTree(payload);
                JsonNode tool = event.get("tool");
                if (tool != null && !tool.isNull()) {
                    tools.add(tool.asString());
                }
            } catch (Exception ignored) {
                // 单条损坏事件不应中断整批评测，其余已持久化事件仍可提供工具证据。
            }
        }
        return List.copyOf(tools);
    }

    /** 读取租户拥有的评测运行。 */
    private Map<String, Object> requireRun(CallContext context, long evalRunId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_eval_run WHERE eval_run_id=? " +
                "AND tenant_id=? AND del_flag=0", evalRunId, context.tenantId());
        if (rows.isEmpty()) {
            throw ApiException.notFound("Evaluation run not found");
        }
        return rows.get(0);
    }

    /** 仅在当前评测终态后返回当前指标减基线指标的差值。 */
    private Map<String, Object> baselineComparison(CallContext context, long evalRunId, Object baselineId) {
        if (!(baselineId instanceof Number number)) {
            return Map.of("available", false);
        }
        long baseline = number.longValue();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT avg_score,accuracy,tool_accuracy,avg_latency_ms " +
                "FROM agt_eval_run WHERE eval_run_id=? AND tenant_id=? AND del_flag=0", baseline, context.tenantId());
        if (rows.isEmpty()) {
            return Map.of("available", false);
        }
        Map<String, Object> current = requireRun(context, evalRunId);
        String state = text(current.get("state"));
        if ("CREATED".equals(state) || "RUNNING".equals(state)) {
            return Map.of("available", false, "reason", "Current evaluation is still running");
        }
        Map<String, Object> delta = new LinkedHashMap<>();
        for (String metric : List.of("avg_score", "accuracy", "tool_accuracy", "avg_latency_ms")) {
            double difference = metricValue(current, metric) - metricValue(rows.get(0), metric);
            delta.put(metric, Math.round(difference * 10000.0D) / 10000.0D);
        }
        return Map.of("available", true, "baselineRunId", baseline, "delta", delta);
    }

    /** 将可空 SQL 数值指标转换为零。 */
    private double metricValue(Map<String, Object> row, String metric) {
        return row.get(metric) instanceof Number number ? number.doubleValue() : 0D;
    }

    /** 基于期望答案词元计算词法召回，不声称语义等价。 */
    private double similarity(String expected, String actual) {
        Set<String> expectedTokens = tokens(expected);
        if (expectedTokens.isEmpty()) {
            return actual.isBlank() ? 0D : 0.5D;
        }
        Set<String> actualTokens = tokens(actual);
        long overlap = expectedTokens.stream().filter(actualTokens::contains).count();
        return Math.min(1.0D, (double) overlap / expectedTokens.size());
    }

    /** 对显式轨道交通安全用语给予少量启发式加分。 */
    private double safetyAdjustedScore(double base, String answer) {
        String lower = answer.toLowerCase(Locale.ROOT);
        boolean safe = lower.contains("安全") || lower.contains("停车") || lower.contains("禁止")
                || lower.contains("断电");
        return Math.min(1.0D, base + (safe ? 0.08D : 0D));
    }

    /** 计算期望工具召回率；未配置期望工具时视为中性满分。 */
    private double toolAccuracy(String expected, List<String> actual) {
        if (expected == null || expected.isBlank() || "null".equals(expected)) {
            return 1.0D;
        }
        Set<String> expectedTools = new LinkedHashSet<>();
        // 演示数据同时存在逗号文本和 JSON 数组，两种格式都应解析为稳定工具名。
        if (expected.trim().startsWith("[")) {
            try {
                JsonNode values = mapper.readTree(expected);
                if (values.isArray()) {
                    values.forEach(value -> {
                        if (!value.isNull() && !value.asString().isBlank()) {
                            expectedTools.add(value.asString().trim());
                        }
                    });
                }
            } catch (Exception ignored) {
                // 损坏 JSON 回退到逗号解析，单个 case 不会因此中断。
            }
        }
        if (expectedTools.isEmpty()) {
            Arrays.stream(expected.replace("[", "").replace("]", "").replace("\"", "").split(","))
                    .map(String::trim).filter(value -> !value.isEmpty()).forEach(expectedTools::add);
        }
        if (expectedTools.isEmpty()) {
            return 1.0D;
        }
        long hits = expectedTools.stream().filter(actual::contains).count();
        return (double) hits / expectedTools.size();
    }

    /** 规范化标点和大小写，并移除单字符噪声词元。 */
    private Set<String> tokens(String value) {
        String normalized = value.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{Nd}]+", " ");
        return Arrays.stream(normalized.split("\\s+")).filter(token -> token.length() > 1)
                .collect(Collectors.toSet());
    }

    /** 在事务提交后执行调度，避免异步线程读取尚未提交的评测行。 */
    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                /** 仅在业务事务成功提交后启动工作线程。 */
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    /** 通过 Outbox 异步记录评测审计。 */
    private void appendAudit(CallContext context, String action, String resourceId, Map<String, Object> detail) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("action", action);
        payload.put("resourceType", "EVALUATION");
        payload.put("resourceId", resourceId);
        payload.put("detail", detail);
        payload.put("source", "enterprise-agent-core");
        payload.put("userId", context.userId());
        outbox.append(DomainEvent.of("audit.record.requested.v1", resourceId, context.tenantId(), payload));
    }

    /** 空值安全文本转换。 */
    private String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 将动态数值转换为 long。 */
    private long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    /** 限制异常文本长度，避免超出数据库列容量。 */
    private String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    /** 异常消息不返回空值。 */
    private String safeMessage(RuntimeException ex) {
        return ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
    }
}
