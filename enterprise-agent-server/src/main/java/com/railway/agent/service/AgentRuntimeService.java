package com.railway.agent.service;

import com.railway.agent.common.ApiException;
import com.railway.agent.common.SnowflakeId;
import com.railway.agent.common.TraceContext;
import com.railway.agent.security.AuditService;
import com.railway.agent.security.AuthUser;
import com.railway.agent.security.PermissionService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Agent 主执行循环。这是修订架构中的 Java 编排边界：
 * Python 和外部 MCP 服务只提供能力，本服务负责状态流转、预算、风控、持久化和审计。
 *
 * <p>当前实现将检查点保存在关系型数据库中。生产拆分可把本类迁入 enterprise-agent-core 而不改变契约；
 * Redis Streams 和跨实例恢复仍属于后续基础设施工作。</p>
 */
@Service
public class AgentRuntimeService {
    /** 同步和 SSE 执行端点共用的输入结构。 */
    public record RunRequest(long appId, Long sessionId, String question, Boolean simulateFailure) {}
    /** 一个具名 SSE 事件；数据由控制器序列化，而不是由本服务序列化。 */
    public record RuntimeEvent(String type, Map<String, Object> data) {}
    /** 持久化完成后返回给 API 客户端的不可变执行摘要。 */
    public record RunResult(long runId, Long sessionId, String state, String answer,
                            List<Map<String, Object>> steps, List<Map<String, Object>> citations,
                            int promptTokens, int completionTokens, String modelCode,
                            long latencyMs, String traceId) {}

    // 构造器注入让每个外部能力都可替换、可测试。
    private final JdbcTemplate jdbc;
    private final PermissionService permissions;
    private final KnowledgeService knowledge;
    private final MemoryService memory;
    private final ModelGatewayService modelGateway;
    private final ToolService tools;
    private final QuotaService quota;
    private final RiskService risk;
    private final AuditService audit;
    private final ObjectMapper objectMapper;

    // 硬性执行预算来自 application.yml，并在循环内检查。
    private final int maxIterations;
    private final int tokenBudget;
    private final long timeoutMs;

    /** 使用注入的能力和有界执行配置创建运行时。 */
    public AgentRuntimeService(JdbcTemplate jdbc, PermissionService permissions, KnowledgeService knowledge,
                               MemoryService memory, ModelGatewayService modelGateway, ToolService tools,
                               QuotaService quota, RiskService risk, AuditService audit, ObjectMapper objectMapper,
                               @Value("${app.runtime.max-iterations:6}") int maxIterations,
                               @Value("${app.runtime.token-budget:8000}") int tokenBudget,
                               @Value("${app.runtime.timeout-ms:60000}") long timeoutMs) {
        this.jdbc = jdbc;
        this.permissions = permissions;
        this.knowledge = knowledge;
        this.memory = memory;
        this.modelGateway = modelGateway;
        this.tools = tools;
        this.quota = quota;
        this.risk = risk;
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.maxIterations = maxIterations;
        this.tokenBudget = tokenBudget;
        this.timeoutMs = timeoutMs;
    }

    /**
     * 执行一次完整运行，并可选择向 SSE 客户端发布进度事件。
     * 普通 JSON 请求可以传入 null 消费者。
     */
    public RunResult execute(AuthUser user, RunRequest request, Consumer<RuntimeEvent> eventConsumer) {
        // 授权必须早于资源查询和任何副作用。
        permissions.require(user, "chat:use");
        if (request.question() == null || request.question().isBlank()) {
            throw ApiException.badRequest("Question is required");
        }
        if (request.question().length() > 8000) {
            throw ApiException.badRequest("Question must be 8000 characters or fewer");
        }
        // 单一绝对截止时间可避免每次子调用重新重置超时。
        long started = System.currentTimeMillis();
        long deadline = started + timeoutMs;
        Map<String, Object> app = app(request.appId(), user.tenantId());
        long appId = ((Number) app.get("app_id")).longValue();
        long sessionId = session(user, appId, request.sessionId());
        quota.check(user, Math.min(tokenBudget, Math.max(256, request.question().length() / 2)));

        // 主键由应用生成，让 MySQL 和 DM8 保持完全一致的语义。
        long runId = SnowflakeId.next();
        String traceId = TraceContext.current();
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO agt_run(run_id,tenant_id,app_id,session_id,user_id,run_type,input_text,state,iterations,
                prompt_tokens,completion_tokens,cost_ms,trace_id,start_time,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?,?,'SYNC',?,'INIT',0,0,0,0,?,?,?,?,?,0)
                """, runId, user.tenantId(), appId, sessionId, user.userId(), request.question(), traceId, now, now, now, user.userId());
        // 推理前先持久化用户问题，确保进程崩溃也不会丢失输入。
        int seq = nextMessageSeq(sessionId);
        jdbc.update("""
                INSERT INTO agt_message(msg_id,tenant_id,session_id,run_id,role,content,content_type,token_count,seq,
                citations,feedback,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?, 'USER',?,'TEXT',?,?,NULL,0,?,?,?,0)
                """, SnowflakeId.next(), user.tenantId(), sessionId, runId, request.question(),
                Math.max(1, request.question().length() / 2), seq++, now, now, user.userId());
        jdbc.update("UPDATE agt_session SET msg_count=msg_count+1,last_active_time=?,update_time=? WHERE session_id=?",
                now, now, sessionId);
        emit(eventConsumer, "run_started", Map.of("runId", runId, "sessionId", sessionId, "traceId", traceId));

        int promptTokens = 0;
        int completionTokens = 0;
        int iterations = 0;
        int stepSeq = 1;
        try {
            jdbc.update("UPDATE agt_run SET state='RUNNING',update_time=? WHERE run_id=?", LocalDateTime.now(), runId);
            // 输入风控：不安全请求在检索、工具调用或模型计费之前停止。
            RiskService.Decision inputDecision = risk.inspect(user, "INPUT", request.question(), runId);
            step(runId, stepSeq++, "INPUT", request.question(), inputDecision.action(), "OK", 0, user);
            if (inputDecision.blocked()) {
                return blocked(user, appId, sessionId, runId, inputDecision, "输入内容未通过企业安全策略，请调整后重试。", started, eventConsumer);
            }
            String question = inputDecision.replacement() == null ? request.question() : inputDecision.replacement();
            emit(eventConsumer, "input_accepted", Map.of("action", inputDecision.action()));

            // 先检索租户隔离的证据，引用信息随最终答案一起返回。
            Map<String, Object> retrieval = knowledge.retrieveForRun(user, app, question, 5);
            String kbContext = String.valueOf(retrieval.getOrDefault("context", ""));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> citations = (List<Map<String, Object>>) retrieval.getOrDefault("citations", List.of());
            step(runId, stepSeq++, "RETRIEVAL", question, kbContext, "OK", 0, user);
            emit(eventConsumer, "retrieval_completed", Map.of("citationCount", citations.size(), "citations", citations));

            // SHORT 只读取最近消息；LONG 还会召回持久化用户记忆。
            String memoryPolicy = String.valueOf(app.getOrDefault("memory_policy", "SHORT"));
            StringBuilder context = new StringBuilder();
            if (!"NONE".equals(memoryPolicy)) {
                int memoryWindow = Math.max(1, Math.min(((Number) app.getOrDefault("memory_window", 10)).intValue(), 30));
                // 先读取最新消息，再反转为提示词所需的时间顺序。
                List<Map<String, Object>> recent = jdbc.queryForList("""
                        SELECT role,content FROM agt_message WHERE session_id=? AND tenant_id=? AND seq<? AND del_flag=0
                        ORDER BY seq DESC LIMIT ?
                        """, sessionId, user.tenantId(), seq - 1, memoryWindow * 2);
                Collections.reverse(recent);
                if (!recent.isEmpty()) {
                    context.append("最近对话：\n");
                    for (Map<String, Object> message : recent) {
                        context.append("USER".equals(message.get("role")) ? "学员：" : "助教：")
                                .append(message.get("content")).append('\n');
                    }
                    context.append('\n');
                }
            }
            if ("LONG".equals(memoryPolicy)) {
                String memoryContext = memory.contextFor(user, appId, question);
                if (!memoryContext.isBlank()) {
                    context.append("用户记忆：\n").append(memoryContext).append("\n\n");
                }
            }
            if (!kbContext.isBlank()) {
                context.append("知识库依据：\n").append(kbContext);
            }

            // 工具候选已限制为启用绑定且通过审核的工具。
            List<Map<String, Object>> candidates = appTools(appId, user.tenantId());
            // 防止同一工具在一次运行中重复执行。
            Set<String> invoked = new HashSet<>();
            for (int iteration = 0; iteration < Math.min(maxIterations, 4); iteration++) {
                checkDeadline(deadline);
                iterations = iteration + 1;
                jdbc.update("UPDATE agt_run SET iterations=?,update_time=? WHERE run_id=?", iterations, LocalDateTime.now(), runId);
                // 这个确定性演示选择器可替换为模型发出的工具调用。
                Map<String, Object> selected = selectTool(candidates, question, invoked);
                if (selected == null) {
                    break;
                }
                String code = String.valueOf(selected.get("tool_code"));
                Map<String, Object> args = toolArgs(code, question);
                long toolStarted = System.currentTimeMillis();
                emit(eventConsumer, "tool_started", Map.of("tool", code, "arguments", args));
                try {
                    // ToolService 负责授权、模式校验、限流和幂等控制。
                    ToolService.ToolResult result = tools.invoke(user, code, args, runId, appId);
                    context.append("\n\n工具 ").append(code).append(" 返回：\n").append(json(result.output()));
                    step(runId, stepSeq++, "TOOL_CALL", json(args), json(result.output()), "OK",
                            System.currentTimeMillis() - toolStarted, user);
                    emit(eventConsumer, "tool_completed", Map.of("tool", code, "output", result.output(),
                            "costMs", result.costMs(), "idempotentHit", result.idempotentHit()));
                } catch (ApiException ex) {
                    // 工具失败时降级为文本上下文，不让整个运行失败。
                    context.append("\n\n工具 ").append(code).append(" 暂不可用，请基于已有知识回答并提示联系管理员。");
                    step(runId, stepSeq++, "TOOL_CALL", json(args), ex.getMessage(), "ERROR",
                            System.currentTimeMillis() - toolStarted, user);
                    emit(eventConsumer, "tool_failed", Map.of("tool", code, "message", ex.getMessage()));
                }
                invoked.add(code);
            }

            checkDeadline(deadline);
            emit(eventConsumer, "model_started", Map.of("appId", appId));
            // 网关负责供应商回退，并返回实际使用的模型。
            ModelGatewayService.Generation generation = modelGateway.generate(app, question, context.toString(),
                    Boolean.TRUE.equals(request.simulateFailure()));
            promptTokens = generation.promptTokens();
            completionTokens = generation.completionTokens();
            if (promptTokens + completionTokens > tokenBudget) {
                throw ApiException.tooMany("Run exceeded the configured token budget");
            }
            step(runId, stepSeq++, "MODEL", context.toString(), generation.text(), "OK", generation.costMs(), user);
            emit(eventConsumer, "model_completed", Map.of("model", generation.modelCode(), "fallbackUsed", generation.fallbackUsed(),
                    "promptTokens", promptTokens, "completionTokens", completionTokens));

            // 输出风控先于答案展示和成功持久化执行。
            RiskService.Decision outputDecision = risk.inspect(user, "OUTPUT", generation.text(), runId);
            step(runId, stepSeq++, "OUTPUT_RISK", generation.text(), outputDecision.action(), "OK", 0, user);
            String answer;
            String state;
            if (outputDecision.blocked()) {
                answer = "该回答未通过企业安全策略，已阻止展示。请联系知识库管理员复核规则。";
                state = "BLOCKED";
            } else {
                answer = outputDecision.replacement() == null ? generation.text() : outputDecision.replacement();
                state = "SUCCESS";
            }

            LocalDateTime finished = LocalDateTime.now();
            long costMs = System.currentTimeMillis() - started;
            jdbc.update("""
                    UPDATE agt_run SET state=?,output_text=?,iterations=?,prompt_tokens=?,completion_tokens=?,cost_ms=?,
                    model_code=?,end_time=?,update_time=? WHERE run_id=?
                    """, state, answer, iterations, promptTokens, completionTokens, costMs,
                    generation.modelCode(), finished, finished, runId);
            jdbc.update("""
                    INSERT INTO agt_message(msg_id,tenant_id,session_id,run_id,role,content,content_type,token_count,seq,
                    citations,feedback,create_time,update_time,create_by,del_flag)
                    VALUES(?,?,?,?, 'ASSISTANT',?,'MARKDOWN',?,?,?,0,?,?,?,0)
                    """, SnowflakeId.next(), user.tenantId(), sessionId, runId, answer, completionTokens, seq,
                    json(citations), finished, finished, user.userId());
            jdbc.update("UPDATE agt_session SET msg_count=msg_count+1,last_active_time=?,update_time=? WHERE session_id=?",
                    finished, finished, sessionId);
            Map<String, Object> model = jdbc.queryForMap("SELECT * FROM agt_model_config WHERE model_code=? AND tenant_id=? AND del_flag=0",
                    generation.modelCode(), user.tenantId());
            // 计费具有事务性；成功或被输出风控阻止的运行都只结算一次。
            quota.consume(user, appId, runId, generation.modelCode(), promptTokens, completionTokens,
                    modelGateway.cost(model, promptTokens, completionTokens));
            memory.remember(user, appId, question, runId);
            audit.record(user, "AGENT_RUN", "APP", String.valueOf(appId),
                    Map.of("runId", runId, "state", state, "model", generation.modelCode(), "citations", citations.size()));
            emit(eventConsumer, "answer", Map.of("runId", runId, "answer", answer, "citations", citations));
            emit(eventConsumer, "done", Map.of("runId", runId, "state", state, "latencyMs", costMs));
            return new RunResult(runId, sessionId, state, answer, steps(runId), citations, promptTokens,
                    completionTokens, generation.modelCode(), costMs, traceId);
        } catch (RuntimeException ex) {
            // 所有意外失败在重新抛出前都转换为持久化 FAILED 检查点。
            LocalDateTime finished = LocalDateTime.now();
            jdbc.update("UPDATE agt_run SET state='FAILED',error_code=?,error_msg=?,prompt_tokens=?,completion_tokens=?,cost_ms=?,end_time=?,update_time=? WHERE run_id=?",
                    ex instanceof ApiException api ? String.valueOf(api.getCode()) : "RUNTIME_ERROR",
                    truncate(ex.getMessage(), 500), promptTokens, completionTokens,
                    System.currentTimeMillis() - started, finished, finished, runId);
            audit.record(user, "AGENT_RUN_FAILED", "APP", String.valueOf(appId), Map.of("runId", runId, "error", truncate(ex.getMessage(), 300)));
            emit(eventConsumer, "error", Map.of("runId", runId, "message", ex.getMessage()));
            throw ex;
        }
    }

    /** 返回租户所有的运行及其按执行顺序排列的检查点。 */
    public Map<String, Object> runDetail(AuthUser user, long runId) {
        permissions.require(user, "monitor:run:view");
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_run WHERE run_id=? AND tenant_id=? AND del_flag=0", runId, user.tenantId());
        if (rows.isEmpty()) {
            throw ApiException.notFound("Run not found");
        }
        Map<String, Object> result = new LinkedHashMap<>(rows.get(0));
        result.put("steps", steps(runId));
        return result;
    }

    /** 确认会话属于当前用户后，才列出其中的消息。 */
    public List<Map<String, Object>> sessionMessages(AuthUser user, long sessionId) {
        permissions.require(user, "chat:use");
        session(sessionId, user);
        return jdbc.queryForList("SELECT * FROM agt_message WHERE session_id=? AND tenant_id=? AND del_flag=0 ORDER BY seq", sessionId, user.tenantId());
    }

    /** 列出当前用户最近的会话，可按 Agent 过滤。 */
    public List<Map<String, Object>> sessions(AuthUser user, Long appId) {
        permissions.require(user, "chat:use");
        return jdbc.queryForList("""
                SELECT s.*,a.app_name,a.icon FROM agt_session s JOIN agt_app a ON a.app_id=s.app_id
                WHERE s.tenant_id=? AND s.user_id=? AND s.del_flag=0 AND (? IS NULL OR s.app_id=?)
                ORDER BY s.last_active_time DESC LIMIT 100
                """, user.tenantId(), user.userId(), appId, appId);
    }

    /** 为一个已发布且租户隔离的 Agent 创建空会话。 */
    public long createSession(AuthUser user, long appId, String title) {
        permissions.require(user, "chat:use");
        app(appId, user.tenantId());
        return session(user, appId, null, title == null || title.isBlank() ? "新对话" : title);
    }

    /** 软删除用户会话及其全部消息，保留可恢复的历史数据。 */
    public void deleteSession(AuthUser user, long sessionId) {
        permissions.require(user, "chat:use");
        session(sessionId, user);
        jdbc.update("UPDATE agt_session SET del_flag=1,update_time=? WHERE session_id=? AND tenant_id=? AND user_id=?",
                LocalDateTime.now(), sessionId, user.tenantId(), user.userId());
        jdbc.update("UPDATE agt_message SET del_flag=1,update_time=? WHERE session_id=? AND tenant_id=?", LocalDateTime.now(), sessionId, user.tenantId());
    }

    /** 加载 Agent，并强制执行所需的已发布状态规则。 */
    private Map<String, Object> app(long appId, long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_app WHERE app_id=? AND tenant_id=? AND del_flag=0", appId, tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("Agent application not found");
        }
        if (((Number) rows.get(0).getOrDefault("status", 0)).intValue() != 1) {
            throw ApiException.forbidden("Agent application is not published");
        }
        return rows.get(0);
    }

    private long session(AuthUser user, long appId, Long requestedId) {
        return session(user, appId, requestedId, null);
    }

    /** 复用用户已有的会话或新建会话；会话绝不能跨 Agent 或跨用户。 */
    private long session(AuthUser user, long appId, Long requestedId, String title) {
        if (requestedId != null) {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT app_id FROM agt_session WHERE session_id=? AND tenant_id=? AND user_id=? AND del_flag=0",
                    requestedId, user.tenantId(), user.userId());
            if (rows.isEmpty()) {
                throw ApiException.notFound("Session not found");
            }
            if (((Number) rows.get(0).get("app_id")).longValue() != appId) {
                throw ApiException.badRequest("Session does not belong to the selected Agent application");
            }
            return requestedId;
        }
        long id = SnowflakeId.next();
        LocalDateTime now = LocalDateTime.now();
        String sessionTitle = title == null ? "新对话" : truncate(title, 40);
        jdbc.update("""
                INSERT INTO agt_session(session_id,tenant_id,app_id,user_id,title,msg_count,status,channel,device_context,
                last_active_time,expire_time,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?,?,0,1,'WEB',NULL,?,?,?,?,?,0)
                """, id, user.tenantId(), appId, user.userId(), sessionTitle, now, now.plusDays(30), now, now, user.userId());
        return id;
    }

    /** 消息列表和删除端点共用的归属校验。 */
    private void session(long sessionId, AuthUser user) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM agt_session WHERE session_id=? AND tenant_id=? AND user_id=? AND del_flag=0",
                Long.class, sessionId, user.tenantId(), user.userId());
        if (count == null || count == 0) {
            throw ApiException.notFound("Session not found");
        }
    }

    /** 解析启用的 Agent 工具绑定，同时重新校验租户和工具状态。 */
    private List<Map<String, Object>> appTools(long appId, long tenantId) {
        return jdbc.queryForList("""
                SELECT t.* FROM agt_app_tool at JOIN agt_tool t ON t.tool_id=at.tool_id
                WHERE at.app_id=? AND at.tenant_id=? AND at.enabled=1 AND at.del_flag=0
                AND t.tenant_id=? AND t.del_flag=0 AND t.status IN ('APPROVED','ONLINE') ORDER BY at.sort_no
                """, appId, tenantId, tenantId);
    }

    /** 仅供演示的关键词路由；生产环境应消费模型输出的工具调用。 */
    private Map<String, Object> selectTool(List<Map<String, Object>> candidates, String question, Set<String> invoked) {
        String q = question.toLowerCase(Locale.ROOT);
        for (Map<String, Object> tool : candidates) {
            String code = String.valueOf(tool.get("tool_code"));
            if (invoked.contains(code)) {
                continue;
            }
            boolean matches = switch (code) {
                case "rail.fault.query" -> q.contains("故障码") || q.contains("pto") || q.contains("台架");
                case "rail.manual.search" -> q.contains("手册") || q.contains("规程") || q.contains("资料");
                case "rail.bench.reset" -> q.contains("复位") || q.contains("重置");
                case "edu.course.get" -> q.contains("课程") || q.contains("学习进度");
                default -> false;
            };
            if (matches) {
                return tool;
            }
        }
        return null;
    }

    /** 构建有界的演示参数；用户提供台架编号时提取该编号。 */
    private Map<String, Object> toolArgs(String code, String question) {
        Matcher bench = Pattern.compile("(?:台架(?:编号)?|bench)\\s*[:：]?\\s*([A-Za-z0-9-]+)", Pattern.CASE_INSENSITIVE).matcher(question);
        String benchId = bench.find() ? bench.group(1).toUpperCase(Locale.ROOT) : "BENCH-A03";
        return switch (code) {
            case "rail.fault.query", "rail.bench.reset" -> Map.of("benchId", benchId);
            case "rail.manual.search" -> Map.of("query", question);
            case "edu.course.get" -> Map.of("courseId", "RAIL-101");
            default -> Map.of();
        };
    }

    /** 输入风控阻止运行时，持久化并发布安全的终态结果。 */
    private RunResult blocked(AuthUser user, long appId, Long sessionId, long runId, RiskService.Decision decision,
                              String answer, long started, Consumer<RuntimeEvent> eventConsumer) {
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("UPDATE agt_run SET state='BLOCKED',output_text=?,error_code='RISK_BLOCK',error_msg=?,end_time=?,update_time=? WHERE run_id=?",
                answer, decision.ruleName(), now, now, runId);
        int seq = nextMessageSeq(sessionId);
        jdbc.update("""
                INSERT INTO agt_message(msg_id,tenant_id,session_id,run_id,role,content,content_type,token_count,seq,
                citations,feedback,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?, 'ASSISTANT',?,'MARKDOWN',1,?,NULL,0,?,?,?,0)
                """, SnowflakeId.next(), user.tenantId(), sessionId, runId, answer, seq, now, now, user.userId());
        jdbc.update("UPDATE agt_session SET msg_count=msg_count+1,last_active_time=?,update_time=? WHERE session_id=?", now, now, sessionId);
        audit.record(user, "AGENT_RUN_BLOCKED", "APP", String.valueOf(appId), Map.of("runId", runId, "rule", decision.ruleName()));
        emit(eventConsumer, "answer", Map.of("runId", runId, "answer", answer, "citations", List.of()));
        emit(eventConsumer, "done", Map.of("runId", runId, "state", "BLOCKED", "latencyMs", System.currentTimeMillis() - started));
        return new RunResult(runId, sessionId, "BLOCKED", answer, steps(runId), List.of(), 0, 0,
                "risk-engine", System.currentTimeMillis() - started, TraceContext.current());
    }

    /** 计算下一条展示序号；高并发部署需要原子计数器。 */
    private int nextMessageSeq(long sessionId) {
        Integer max = jdbc.queryForObject("SELECT COALESCE(MAX(seq),0) FROM agt_message WHERE session_id=? AND del_flag=0",
                Integer.class, sessionId);
        return max == null ? 1 : max + 1;
    }

    /** 按执行顺序读取检查点，用于运行明细和最终响应。 */
    private List<Map<String, Object>> steps(long runId) {
        return jdbc.queryForList("SELECT * FROM agt_step WHERE run_id=? AND del_flag=0 ORDER BY seq", runId);
    }

    /** 写入有界的步骤快照，用于监控、回放和崩溃诊断。 */
    private void step(long runId, int seq, String type, String input, String output, String status, long costMs, AuthUser user) {
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO agt_step(step_id,tenant_id,run_id,seq,step_type,input_snapshot,output_snapshot,status,cost_ms,
                create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,0)
                """, SnowflakeId.next(), user.tenantId(), runId, seq, type, truncate(input, 12000),
                truncate(output, 12000), status, costMs, now, now, user.userId());
    }

    /** 空值安全的事件发布，让同步和流式执行保持一致。 */
    private void emit(Consumer<RuntimeEvent> consumer, String type, Map<String, Object> data) {
        if (consumer != null) {
            consumer.accept(new RuntimeEvent(type, data));
        }
    }

    /** 超过运行级截止时间后立即停止循环。 */
    private void checkDeadline(long deadline) {
        if (System.currentTimeMillis() > deadline) {
            throw new ApiException(408, "Agent run timed out");
        }
    }

    /** 序列化工具输出和引用，且不泄露序列化异常。 */
    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to serialize runtime data", ex);
        }
    }

    /** 限制持久化快照长度，避免单个大型响应耗尽数据库存储。 */
    private String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
