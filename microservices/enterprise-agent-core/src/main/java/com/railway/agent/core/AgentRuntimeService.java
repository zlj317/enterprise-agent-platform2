package com.railway.agent.core;

import com.railway.agent.common.AccessControl;
import com.railway.agent.common.IdempotencyService;
import com.railway.agent.common.JsonNumbers;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.contract.IdGenerator;
import com.railway.agent.common.event.OutboxRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Agent Core 的唯一编排边界；跨域能力通过内部契约调用，本服务负责状态、预算和持久化。 */
@Service
public class AgentRuntimeService {
    /** v1/v2 共用的运行输入。 */
    public record RunRequest(long appId, Long sessionId, String question, Boolean simulateFailure) {
    }

    /** 已持久化但尚未执行的运行句柄。 */
    public record PreparedRun(long runId, long sessionId, long appId, String question,
                              boolean simulateFailure, String traceId, long startedAt) {
        /** 转换为可幂等重放的稳定 Map。 */
        public Map<String, Object> toMap() {
            return Map.of("runId", runId, "sessionId", sessionId, "appId", appId,
                    "question", question, "simulateFailure", simulateFailure,
                    "traceId", traceId == null ? "" : traceId, "startedAt", startedAt);
        }

        /** 从幂等存储恢复运行句柄。 */
        public static PreparedRun fromMap(Map<String, Object> row) {
            return new PreparedRun(number(row, "runId"), number(row, "sessionId"), number(row, "appId"),
                    String.valueOf(row.get("question")), Boolean.TRUE.equals(row.get("simulateFailure")),
                    String.valueOf(row.getOrDefault("traceId", "")), number(row, "startedAt"));
        }
    }

    /** 一个具名 SSE 事件。 */
    public record RuntimeEvent(String type, Map<String, Object> data) {
    }

    /** API 返回的不可变运行摘要。 */
    public record RunResult(long runId, Long sessionId, String state, String answer,
                            List<Map<String, Object>> steps, List<Map<String, Object>> citations,
                            int promptTokens, int completionTokens, String modelCode,
                            long latencyMs, String traceId) {
        /** 转换为前端兼容的响应 Map。 */
        public Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("runId", runId);
            result.put("sessionId", sessionId);
            result.put("state", state);
            result.put("answer", answer);
            result.put("steps", steps);
            result.put("citations", citations);
            result.put("promptTokens", promptTokens);
            result.put("completionTokens", completionTokens);
            result.put("modelCode", modelCode);
            result.put("latencyMs", latencyMs);
            result.put("traceId", traceId);
            return result;
        }
    }

    /** JDBC 持久化。 */
    private final JdbcTemplate jdbc;
    /** 跨域能力适配器。 */
    private final DomainServiceClient domains;
    /** 持久化运行事件。 */
    private final RunEventRepository events;
    /** 请求幂等。 */
    private final IdempotencyService idempotency;
    /** JSON 序列化。 */
    private final ObjectMapper mapper;
    /** 终态与领域事件的本地事务。 */
    private final TransactionTemplate transactions;
    /** 跨服务最终一致 Outbox。 */
    private final OutboxRepository outbox;
    /** 最大工具迭代数。 */
    private final int maxIterations;
    /** 单次运行 Token 上限。 */
    private final int tokenBudget;
    /** 单次运行绝对超时。 */
    private final long timeoutMs;
    /** 应用维度取消标记，避免轮询数据库成为每一步的额外热点。 */
    private final Set<Long> cancelledRuns = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 注入编排依赖和执行预算。 */
    public AgentRuntimeService(JdbcTemplate jdbc, DomainServiceClient domains, RunEventRepository events,
                               IdempotencyService idempotency, ObjectMapper mapper,
                               TransactionTemplate transactions, OutboxRepository outbox,
                               @Value("${app.runtime.max-iterations:6}") int maxIterations,
                               @Value("${app.runtime.token-budget:8000}") int tokenBudget,
                               @Value("${app.runtime.timeout-ms:60000}") long timeoutMs) {
        this.jdbc = jdbc;
        this.domains = domains;
        this.events = events;
        this.idempotency = idempotency;
        this.mapper = mapper;
        this.transactions = transactions;
        this.outbox = outbox;
        this.maxIterations = maxIterations;
        this.tokenBudget = tokenBudget;
        this.timeoutMs = timeoutMs;
    }

    /** 校验输入、幂等创建运行和首条用户消息，不执行任何外部能力。 */
    public PreparedRun prepare(CallContext context, RunRequest request, String key) {
        AccessControl.require(context, "chat:use");
        requireKey(key);
        validate(request);
        Map<String, Object> saved = idempotency.execute("agent:run:" + request.appId(), key, request,
                () -> insertPrepared(context, request));
        return PreparedRun.fromMap(saved);
    }

    /** 同步或 SSE 执行一次新运行；重试已终态请求时返回首次结果。 */
    public RunResult execute(CallContext context, RunRequest request, String key,
                             Consumer<RuntimeEvent> consumer) {
        PreparedRun prepared = prepare(context, request, key);
        return executePrepared(context, prepared, consumer);
    }

    /** 无幂等键的 v1 流式入口仍先生成稳定运行 ID。 */
    public RunResult stream(CallContext context, RunRequest request, Consumer<RuntimeEvent> consumer) {
        AccessControl.require(context, "chat:use");
        validate(request);
        return executePrepared(context, PreparedRun.fromMap(insertPrepared(context, request)), consumer);
    }

    /** 领取 INIT 运行并执行完整有界编排；同一运行不会在并发请求下重复执行。 */
    public RunResult executePrepared(CallContext context, PreparedRun prepared,
                                     Consumer<RuntimeEvent> consumer) {
        Map<String, Object> app = app(prepared.appId(), context.tenantId());
        int claimed = jdbc.update("UPDATE agt_run SET state='RUNNING',start_time=?,update_time=? " +
                "WHERE run_id=? AND tenant_id=? AND user_id=? AND state='INIT'", LocalDateTime.now(),
                LocalDateTime.now(), prepared.runId(), context.tenantId(), context.userId());
        if (claimed == 0) {
            return existingResult(context, prepared);
        }
        long deadline = prepared.startedAt() + timeoutMs;
        List<Map<String, Object>> citations = new ArrayList<>();
        AtomicInteger stepSeq = new AtomicInteger(nextStepSeq(prepared.runId()));
        AtomicInteger iterations = new AtomicInteger();
        int[] tokens = {0, 0};
        long reservationId = 0;
        boolean settled = false;
        String modelCode = "pending";
        try {
            checkCancelled(prepared.runId());
            checkDeadline(deadline);
            int estimate = Math.min(tokenBudget, Math.max(256, prepared.question().length() / 2));
            DomainServiceClient.QuotaReservation reservation = domains.reserve(prepared.appId(),
                    prepared.runId(), estimate);
            if (!reservation.accepted()) {
                throw ApiException.quota("Token quota reservation was rejected");
            }
            reservationId = reservation.reservationId();
            emit(prepared, "run_started", Map.of("runId", prepared.runId(), "sessionId", prepared.sessionId(),
                    "traceId", prepared.traceId()), consumer);

            DomainServiceClient.RiskDecision input = domains.risk("INPUT", prepared.question(), prepared.runId());
            step(prepared, stepSeq.getAndIncrement(), "INPUT", prepared.question(), input.action(), "OK", 0, context);
            emit(prepared, "input_accepted", Map.of("action", input.action()), consumer);
            if (input.blocked()) {
                domains.settle(reservationId, prepared.runId(), "risk-engine", 0, 0, 0);
                settled = true;
                return blocked(context, prepared, input, consumer);
            }
            String question = input.replacement() == null || input.replacement().isBlank()
                    ? prepared.question() : input.replacement();

            // RAG 域不读取应用表，Agent Core 只传递已经授权的应用知识集绑定快照。
            Object boundDatasets = app.getOrDefault("kb_dataset_ids", "");
            String datasetIds = boundDatasets == null ? "" : String.valueOf(boundDatasets);
            DomainServiceClient.RetrievalResult retrieval = domains.retrieve(datasetIds, question, 5);
            String kbContext = retrieval.context() == null ? "" : retrieval.context();
            if (retrieval.citations() != null) {
                citations.addAll(retrieval.citations());
            }
            step(prepared, stepSeq.getAndIncrement(), "RETRIEVAL", question, kbContext, "OK", 0, context);
            emit(prepared, "retrieval_completed", Map.of("citationCount", citations.size(), "citations", citations), consumer);

            String memory = memoryContext(context, app, prepared, question);
            StringBuilder promptContext = new StringBuilder(memory);
            if (!kbContext.isBlank()) {
                promptContext.append("\n\n知识库依据：\n").append(kbContext);
            }
            List<DomainServiceClient.ToolCandidate> tools = domains.tools(prepared.appId());
            Set<String> invoked = new HashSet<>();
            for (int iteration = 0; iteration < Math.min(maxIterations, 4); iteration++) {
                checkCancelled(prepared.runId());
                checkDeadline(deadline);
                iterations.set(iteration + 1);
                jdbc.update("UPDATE agt_run SET iterations=?,update_time=? WHERE run_id=?",
                        iterations.get(), LocalDateTime.now(), prepared.runId());
                DomainServiceClient.ToolCandidate selected = selectTool(tools, question, invoked);
                if (selected == null) {
                    break;
                }
                Map<String, Object> args = toolArgs(selected.toolCode(), question);
                long toolStarted = System.currentTimeMillis();
                emit(prepared, "tool_started", Map.of("tool", selected.toolCode(), "arguments", args), consumer);
                try {
                    DomainServiceClient.ToolResult result = domains.invoke(selected.toolCode(), args,
                            prepared.runId(), prepared.appId());
                    String output = json(result.output());
                    promptContext.append("\n\n工具 ").append(selected.toolCode()).append(" 返回：\n").append(output);
                    step(prepared, stepSeq.getAndIncrement(), "TOOL_CALL", json(args), output, "OK",
                            result.costMs(), context);
                    emit(prepared, "tool_completed", Map.of("tool", selected.toolCode(), "output", result.output(),
                            "costMs", result.costMs(), "idempotentHit", result.idempotentHit()), consumer);
                } catch (RuntimeException ex) {
                    promptContext.append("\n\n工具 ").append(selected.toolCode()).append(" 暂不可用，请基于已有知识回答。");
                    step(prepared, stepSeq.getAndIncrement(), "TOOL_CALL", json(args), safeMessage(ex), "ERROR",
                            System.currentTimeMillis() - toolStarted, context);
                    emit(prepared, "tool_failed", Map.of("tool", selected.toolCode(), "message", safeMessage(ex)), consumer);
                }
                invoked.add(selected.toolCode());
            }

            checkCancelled(prepared.runId());
            checkDeadline(deadline);
            emit(prepared, "model_started", Map.of("appId", prepared.appId()), consumer);
            DomainServiceClient.Generation generation = domains.generate(app, question,
                    promptContext.toString(), prepared.simulateFailure(), prepared.runId());
            tokens[0] = generation.promptTokens();
            tokens[1] = generation.completionTokens();
            modelCode = generation.modelCode();
            if (tokens[0] + tokens[1] > tokenBudget) {
                throw ApiException.quota("Run exceeded the configured token budget");
            }
            step(prepared, stepSeq.getAndIncrement(), "MODEL", promptContext.toString(), generation.text(),
                    "OK", generation.costMs(), context);
            emit(prepared, "model_completed", Map.of("model", modelCode, "fallbackUsed", generation.fallbackUsed(),
                    "promptTokens", tokens[0], "completionTokens", tokens[1]), consumer);

            DomainServiceClient.RiskDecision output = domains.risk("OUTPUT", generation.text(), prepared.runId());
            step(prepared, stepSeq.getAndIncrement(), "OUTPUT_RISK", generation.text(), output.action(), "OK", 0, context);
            String answer = output.blocked() ? "该回答未通过企业安全策略，已阻止展示。" :
                    (output.replacement() == null || output.replacement().isBlank() ? generation.text() : output.replacement());
            String state = output.blocked() ? "BLOCKED" : "SUCCESS";
            domains.settle(reservationId, prepared.runId(), modelCode, tokens[0], tokens[1], generation.costAmount());
            settled = true;
            long latency = System.currentTimeMillis() - prepared.startedAt();
            LocalDateTime now = LocalDateTime.now();
            // 事务 Lambda 只能捕获初始化时即为最终的快照，避免状态和模型在并发路径被改写。
            String finalState = state;
            String finalModelCode = modelCode;
            transactions.executeWithoutResult(status -> {
                jdbc.update("""
                        UPDATE agt_run SET state=?,output_text=?,iterations=?,prompt_tokens=?,completion_tokens=?,
                        model_code=?,cost_ms=?,end_time=?,update_time=? WHERE run_id=? AND state='RUNNING'
                        """, finalState, answer, iterations.get(), tokens[0], tokens[1], finalModelCode, latency, now, now,
                        prepared.runId());
                appendAssistant(context, prepared, answer, tokens[1], citations, now);
                remember(context, prepared, question);
                outbox.append(DomainEvent.of("agent.run.completed.v1", String.valueOf(prepared.runId()),
                        context.tenantId(), Map.of("runId", prepared.runId(), "appId", prepared.appId(),
                        "userId", context.userId(), "state", finalState, "modelCode", finalModelCode,
                        "promptTokens", tokens[0], "completionTokens", tokens[1], "costAmount", generation.costAmount())));
            });
            emit(prepared, "answer", Map.of("runId", prepared.runId(), "answer", answer, "citations", citations), consumer);
            emit(prepared, "done", Map.of("runId", prepared.runId(), "state", state, "latencyMs", latency), consumer);
            return new RunResult(prepared.runId(), prepared.sessionId(), state, answer, steps(prepared.runId()),
                    citations, tokens[0], tokens[1], modelCode, latency, prepared.traceId());
        } catch (RunCancelledException ex) {
            release(reservationId, prepared, settled);
            LocalDateTime now = LocalDateTime.now();
            transactions.executeWithoutResult(status -> {
                jdbc.update("UPDATE agt_run SET state='CANCELLED',error_code='RUN_CANCELLED',error_msg=?," +
                        "prompt_tokens=?,completion_tokens=?,cost_ms=?,end_time=?,update_time=? WHERE run_id=? AND state='RUNNING'",
                        "Run cancelled", tokens[0], tokens[1], System.currentTimeMillis() - prepared.startedAt(),
                        now, now, prepared.runId());
                outbox.append(DomainEvent.of("agent.run.cancelled.v1", String.valueOf(prepared.runId()),
                        context.tenantId(), Map.of("runId", prepared.runId(), "appId", prepared.appId())));
            });
            emit(prepared, "done", Map.of("runId", prepared.runId(), "state", "CANCELLED"), consumer);
            return new RunResult(prepared.runId(), prepared.sessionId(), "CANCELLED", null,
                    steps(prepared.runId()), citations, tokens[0], tokens[1], modelCode,
                    System.currentTimeMillis() - prepared.startedAt(), prepared.traceId());
        } catch (RuntimeException ex) {
            release(reservationId, prepared, settled);
            LocalDateTime now = LocalDateTime.now();
            transactions.executeWithoutResult(status -> {
                jdbc.update("UPDATE agt_run SET state='FAILED',error_code=?,error_msg=?,prompt_tokens=?," +
                        "completion_tokens=?,cost_ms=?,end_time=?,update_time=? WHERE run_id=? AND state='RUNNING'",
                        ex instanceof ApiException api ? String.valueOf(api.getCode()) : "RUNTIME_ERROR",
                        truncate(safeMessage(ex), 500), tokens[0], tokens[1], System.currentTimeMillis() - prepared.startedAt(),
                        now, now, prepared.runId());
                outbox.append(DomainEvent.of("agent.run.failed.v1", String.valueOf(prepared.runId()),
                        context.tenantId(), Map.of("runId", prepared.runId(), "appId", prepared.appId(),
                        "error", truncate(safeMessage(ex), 300))));
            });
            emit(prepared, "error", Map.of("runId", prepared.runId(), "message", safeMessage(ex)), consumer);
            throw ex;
        } finally {
            cancelledRuns.remove(prepared.runId());
        }
    }

    /** 幂等写入 INIT 运行、会话和用户消息。 */
    private Map<String, Object> insertPrepared(CallContext context, RunRequest request) {
        Map<String, Object> app = app(request.appId(), context.tenantId());
        long sessionId = session(context, request.appId(), request.sessionId(), null);
        long runId = IdGenerator.next();
        long started = System.currentTimeMillis();
        String trace = context.traceId() == null ? "" : context.traceId();
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO agt_run(run_id,tenant_id,app_id,session_id,user_id,run_type,input_text,state,
                iterations,prompt_tokens,completion_tokens,cost_ms,trace_id,start_time,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?,?,'SYNC',?,'INIT',0,0,0,0,?,?,?,?,?,0)
                """, runId, context.tenantId(), request.appId(), sessionId, context.userId(), request.question(),
                trace, now, now, now, context.userId());
        int seq = nextMessageSeq(sessionId);
        jdbc.update("""
                INSERT INTO agt_message(msg_id,tenant_id,session_id,run_id,role,content,content_type,token_count,seq,
                citations,feedback,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?,'USER',?,'TEXT',?,?,NULL,0,?,?,?,0)
                """, IdGenerator.next(), context.tenantId(), sessionId, runId, request.question(),
                Math.max(1, request.question().length() / 2), seq, now, now, context.userId());
        jdbc.update("UPDATE agt_session SET msg_count=msg_count+1,last_active_time=?,update_time=? WHERE session_id=?",
                now, now, sessionId);
        return new PreparedRun(runId, sessionId, request.appId(), request.question(),
                Boolean.TRUE.equals(request.simulateFailure()), trace, started).toMap();
    }

    /** 已存在运行只允许返回终态，运行中重试返回冲突。 */
    private RunResult existingResult(CallContext context, PreparedRun prepared) {
        Map<String, Object> run = ownedRun(context, prepared.runId());
        String state = String.valueOf(run.get("state"));
        if (!Set.of("SUCCESS", "BLOCKED", "FAILED", "CANCELLED").contains(state)) {
            throw ApiException.conflict("The original run is still being processed");
        }
        return new RunResult(prepared.runId(), prepared.sessionId(), state, text(run.get("output_text")),
                steps(prepared.runId()), List.of(), (int) number(run, "prompt_tokens"), (int) number(run, "completion_tokens"),
                text(run.get("model_code")), number(run, "cost_ms"), text(run.get("trace_id")));
    }

    /** 读取运行明细；监控权限可读租户运行，普通用户只能读自己的运行。 */
    public Map<String, Object> runDetail(CallContext context, long runId) {
        if (!context.hasPermission("monitor:run:view")) {
            AccessControl.require(context, "chat:use");
        }
        Map<String, Object> run = ownedRun(context, runId);
        run.put("steps", steps(runId));
        run.put("messages", jdbc.queryForList("SELECT * FROM agt_message WHERE run_id=? AND tenant_id=? " +
                "AND del_flag=0 ORDER BY seq", runId, context.tenantId()));
        return run;
    }

    /** 列出当前用户会话。 */
    public List<Map<String, Object>> sessions(CallContext context, Long appId) {
        AccessControl.require(context, "chat:use");
        return jdbc.queryForList("""
                SELECT s.*,a.app_name,a.icon FROM agt_session s JOIN agt_app a ON a.app_id=s.app_id
                WHERE s.tenant_id=? AND s.user_id=? AND s.del_flag=0 AND (? IS NULL OR s.app_id=?)
                ORDER BY s.last_active_time DESC LIMIT 100
                """, context.tenantId(), context.userId(), appId, appId);
    }

    /** 创建用户拥有的空会话。 */
    public long createSession(CallContext context, long appId, String title) {
        AccessControl.require(context, "chat:use");
        app(appId, context.tenantId());
        return session(context, appId, null, title == null || title.isBlank() ? "新对话" : title);
    }

    /** 软删除用户会话及消息。 */
    public void deleteSession(CallContext context, long sessionId) {
        AccessControl.require(context, "chat:use");
        session(context, sessionId);
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("UPDATE agt_session SET del_flag=1,update_time=? WHERE session_id=? AND tenant_id=? AND user_id=?",
                now, sessionId, context.tenantId(), context.userId());
        jdbc.update("UPDATE agt_message SET del_flag=1,update_time=? WHERE session_id=? AND tenant_id=?",
                now, sessionId, context.tenantId());
    }

    /** 读取用户拥有的会话消息。 */
    public List<Map<String, Object>> sessionMessages(CallContext context, long sessionId) {
        AccessControl.require(context, "chat:use");
        session(context, sessionId);
        return jdbc.queryForList("SELECT * FROM agt_message WHERE session_id=? AND tenant_id=? " +
                "AND del_flag=0 ORDER BY seq", sessionId, context.tenantId());
    }

    /** 取消 INIT/RUNNING 运行；取消标记会在下一次阶段边界生效。 */
    public Map<String, Object> cancel(CallContext context, long runId) {
        AccessControl.require(context, "chat:use");
        Map<String, Object> run = ownedRun(context, runId);
        if (Set.of("SUCCESS", "BLOCKED", "FAILED", "CANCELLED").contains(String.valueOf(run.get("state")))) {
            return run;
        }
        cancelledRuns.add(runId);
        int updated = jdbc.update("UPDATE agt_run SET state='CANCELLED',end_time=?,update_time=? " +
                "WHERE run_id=? AND tenant_id=? AND state IN ('INIT','RUNNING')", LocalDateTime.now(),
                LocalDateTime.now(), runId, context.tenantId());
        if (updated > 0) {
            emit(new PreparedRun(runId, number(run, "session_id"), number(run, "app_id"), "", false,
                    text(run.get("trace_id")), System.currentTimeMillis()), "run_cancelled",
                    Map.of("runId", runId), null);
        }
        return ownedRun(context, runId);
    }

    /** 返回运行租户内事件，供 v2 SSE 续收和回放。 */
    public List<Map<String, Object>> eventsAfter(CallContext context, long runId, long lastSeq) {
        if (!context.hasPermission("monitor:run:view")) {
            AccessControl.require(context, "chat:use");
        }
        ownedRun(context, runId);
        return events.after(runId, context.tenantId(), lastSeq);
    }

    /** 返回运行当前状态，供 SSE 判断终态。 */
    public Map<String, Object> runState(CallContext context, long runId) {
        if (!context.hasPermission("monitor:run:view")) {
            AccessControl.require(context, "chat:use");
        }
        return ownedRun(context, runId);
    }

    /** 校验输入长度和基本结构。 */
    private void validate(RunRequest request) {
        if (request.question() == null || request.question().isBlank()) {
            throw ApiException.badRequest("Question is required");
        }
        if (request.question().length() > 8000) {
            throw ApiException.badRequest("Question must be 8000 characters or fewer");
        }
    }

    /** 读取已发布应用，并隐藏跨租户资源存在性。 */
    private Map<String, Object> app(long appId, long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_app WHERE app_id=? " +
                "AND tenant_id=? AND del_flag=0", appId, tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("Agent application not found");
        }
        if (number(rows.get(0), "status") != 1) {
            throw ApiException.forbidden("Agent application is not published");
        }
        return rows.get(0);
    }

    /** 复用或创建会话，严格限制 Agent、租户和用户归属。 */
    private long session(CallContext context, long appId, Long requested, String title) {
        if (requested != null) {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT app_id FROM agt_session WHERE session_id=? " +
                    "AND tenant_id=? AND user_id=? AND del_flag=0", requested, context.tenantId(), context.userId());
            if (rows.isEmpty()) {
                throw ApiException.notFound("Session not found");
            }
            if (number(rows.get(0), "app_id") != appId) {
                throw ApiException.badRequest("Session does not belong to the selected Agent application");
            }
            return requested;
        }
        long id = IdGenerator.next();
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO agt_session(session_id,tenant_id,app_id,user_id,title,msg_count,status,channel,
                device_context,last_active_time,expire_time,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?,?,0,1,'WEB',NULL,?,?,?,?,?,0)
                """, id, context.tenantId(), appId, context.userId(), truncate(title == null ? "新对话" : title, 40),
                now, now.plusDays(30), now, now, context.userId());
        return id;
    }

    /** 校验会话归属。 */
    private void session(CallContext context, long sessionId) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM agt_session WHERE session_id=? AND tenant_id=? " +
                "AND user_id=? AND del_flag=0", Long.class, sessionId, context.tenantId(), context.userId());
        if (count == null || count == 0) {
            throw ApiException.notFound("Session not found");
        }
    }

    /** 构建最近消息和长期记忆上下文。 */
    private String memoryContext(CallContext context, Map<String, Object> app, PreparedRun prepared, String question) {
        String policy = String.valueOf(app.getOrDefault("memory_policy", "SHORT"));
        if ("NONE".equals(policy)) {
            return "";
        }
        StringBuilder result = new StringBuilder();
        int window = Math.max(1, Math.min((int) number(app, "memory_window"), 30));
        List<Map<String, Object>> recent = jdbc.queryForList("""
                SELECT role,content FROM agt_message WHERE session_id=? AND tenant_id=? AND run_id<>? AND del_flag=0
                ORDER BY seq DESC LIMIT ?
                """, prepared.sessionId(), context.tenantId(), prepared.runId(), window * 2);
        Collections.reverse(recent);
        if (!recent.isEmpty()) {
            result.append("最近对话：\n");
            recent.forEach(message -> result.append("USER".equals(message.get("role")) ? "学员：" : "助教：")
                    .append(message.get("content")).append('\n'));
        }
        if ("LONG".equals(policy)) {
            List<Map<String, Object>> memories = jdbc.queryForList("""
                    SELECT content FROM agt_memory WHERE tenant_id=? AND user_id=? AND app_id=? AND status=1
                    AND del_flag=0 AND (expire_time IS NULL OR expire_time>?) ORDER BY importance DESC LIMIT 8
                    """, context.tenantId(), context.userId(), prepared.appId(), LocalDateTime.now());
            if (!memories.isEmpty()) {
                result.append("\n用户记忆：\n");
                memories.forEach(memory -> result.append(memory.get("content")).append('\n'));
            }
        }
        return result.toString();
    }

    /** 成功运行提取一条有界用户记忆；重复内容不重复插入。 */
    private void remember(CallContext context, PreparedRun prepared, String question) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM agt_memory WHERE tenant_id=? AND user_id=? " +
                "AND app_id=? AND content=? AND del_flag=0", Long.class, context.tenantId(), context.userId(),
                prepared.appId(), truncate(question, 1000));
        if (count != null && count > 0) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO agt_memory(memory_id,tenant_id,user_id,app_id,memory_type,content,importance,
                source_run_id,hit_count,status,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?,'FACT',?,0.50,?,0,1,?,?,?,0)
                """, IdGenerator.next(), context.tenantId(), context.userId(), prepared.appId(),
                truncate(question, 1000), prepared.runId(), now, now, context.userId());
    }

    /** 确定性选择与问题匹配的工具。 */
    private DomainServiceClient.ToolCandidate selectTool(List<DomainServiceClient.ToolCandidate> tools,
                                                           String question, Set<String> invoked) {
        String q = question.toLowerCase(Locale.ROOT);
        for (DomainServiceClient.ToolCandidate tool : tools) {
            if (invoked.contains(tool.toolCode())) {
                continue;
            }
            boolean match = switch (tool.toolCode()) {
                case "rail.fault.query" -> q.contains("故障码") || q.contains("pto") || q.contains("台架");
                case "rail.manual.search" -> q.contains("手册") || q.contains("规程") || q.contains("资料");
                case "rail.bench.reset" -> q.contains("复位") || q.contains("重置");
                case "edu.course.get" -> q.contains("课程") || q.contains("学习进度");
                default -> false;
            };
            if (match) {
                return tool;
            }
        }
        return null;
    }

    /** 从问题提取台架编号，并构建有界工具参数。 */
    private Map<String, Object> toolArgs(String code, String question) {
        Matcher bench = Pattern.compile("(?:台架(?:编号)?|bench)\\s*[:：]?\\s*([A-Za-z0-9-]+)",
                Pattern.CASE_INSENSITIVE).matcher(question);
        String benchId = bench.find() ? bench.group(1).toUpperCase(Locale.ROOT) : "BENCH-A03";
        return switch (code) {
            case "rail.fault.query", "rail.bench.reset" -> Map.of("benchId", benchId);
            case "rail.manual.search" -> Map.of("query", question);
            case "edu.course.get" -> Map.of("courseId", "RAIL-101");
            default -> Map.of();
        };
    }

    /** 输入风控阻止时持久化安全答案并结算零用量预占。 */
    private RunResult blocked(CallContext context, PreparedRun prepared, DomainServiceClient.RiskDecision decision,
                              Consumer<RuntimeEvent> consumer) {
        String answer = "输入内容未通过企业安全策略，请调整后重试。";
        LocalDateTime now = LocalDateTime.now();
        transactions.executeWithoutResult(status -> {
            jdbc.update("UPDATE agt_run SET state='BLOCKED',output_text=?,error_code='RISK_BLOCK',error_msg=?," +
                    "end_time=?,update_time=? WHERE run_id=? AND state='RUNNING'", answer, decision.action(), now, now,
                    prepared.runId());
            appendAssistant(context, prepared, answer, 1, List.of(), now);
            outbox.append(DomainEvent.of("agent.run.blocked.v1", String.valueOf(prepared.runId()),
                    context.tenantId(), Map.of("runId", prepared.runId(), "appId", prepared.appId(),
                    "action", decision.action())));
        });
        emit(prepared, "answer", Map.of("runId", prepared.runId(), "answer", answer, "citations", List.of()), consumer);
        emit(prepared, "done", Map.of("runId", prepared.runId(), "state", "BLOCKED",
                "latencyMs", System.currentTimeMillis() - prepared.startedAt()), consumer);
        return new RunResult(prepared.runId(), prepared.sessionId(), "BLOCKED", answer, steps(prepared.runId()),
                List.of(), 0, 0, "risk-engine", System.currentTimeMillis() - prepared.startedAt(), prepared.traceId());
    }

    /** 写入助手答案并增加会话计数。 */
    private void appendAssistant(CallContext context, PreparedRun prepared, String answer, int tokens,
                                 List<Map<String, Object>> citations, LocalDateTime now) {
        jdbc.update("""
                INSERT INTO agt_message(msg_id,tenant_id,session_id,run_id,role,content,content_type,token_count,seq,
                citations,feedback,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?,'ASSISTANT',?,'MARKDOWN',?,?,?,0,?,?,?,0)
                """, IdGenerator.next(), context.tenantId(), prepared.sessionId(), prepared.runId(), answer,
                tokens, nextMessageSeq(prepared.sessionId()), mapper.writeValueAsString(citations), now, now, context.userId());
        jdbc.update("UPDATE agt_session SET msg_count=msg_count+1,last_active_time=?,update_time=? WHERE session_id=?",
                now, now, prepared.sessionId());
    }

    /** 释放未结算预占；释放失败不覆盖原始运行错误。 */
    private void release(long reservationId, PreparedRun prepared, boolean settled) {
        if (reservationId <= 0 || settled) {
            return;
        }
        try {
            domains.release(reservationId, prepared.runId(), "Run did not reach settlement");
        } catch (RuntimeException ignored) {
            // 调度服务后续按运行 ID 补偿释放，避免外部故障掩盖原始错误。
        }
    }

    /** 持久化事件并可同时发送给当前 v1 SSE 连接。 */
    private void emit(PreparedRun prepared, String type, Map<String, Object> data,
                      Consumer<RuntimeEvent> consumer) {
        events.append(prepared.runId(), CallContextHolder.current().tenantId(), type, data);
        if (consumer != null) {
            consumer.accept(new RuntimeEvent(type, data));
        }
    }

    /** 写入执行检查点。 */
    private void step(PreparedRun prepared, int seq, String type, String input, String output,
                      String status, long costMs, CallContext context) {
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO agt_step(step_id,tenant_id,run_id,seq,step_type,input_snapshot,output_snapshot,status,
                cost_ms,create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,0)
                """, IdGenerator.next(), context.tenantId(), prepared.runId(), seq, type, truncate(input, 12000),
                truncate(output, 12000), status, costMs, now, now, context.userId());
    }

    /** 检查取消标记和数据库状态。 */
    private void checkCancelled(long runId) {
        if (cancelledRuns.contains(runId)) {
            throw new RunCancelledException();
        }
        String state = jdbc.queryForObject("SELECT state FROM agt_run WHERE run_id=?", String.class, runId);
        if ("CANCELLED".equals(state)) {
            throw new RunCancelledException();
        }
    }

    /** 检查绝对截止时间。 */
    private void checkDeadline(long deadline) {
        if (System.currentTimeMillis() > deadline) {
            throw new ApiException(408, "Agent run timed out");
        }
    }

    /** 查询租户和用户拥有的运行。 */
    private Map<String, Object> ownedRun(CallContext context, long runId) {
        List<Map<String, Object>> rows = context.hasPermission("monitor:run:view")
                ? jdbc.queryForList("SELECT * FROM agt_run WHERE run_id=? AND tenant_id=? AND del_flag=0",
                runId, context.tenantId())
                : jdbc.queryForList("SELECT * FROM agt_run WHERE run_id=? AND tenant_id=? AND user_id=? AND del_flag=0",
                runId, context.tenantId(), context.userId());
        if (rows.isEmpty()) {
            throw ApiException.notFound("Run not found");
        }
        return rows.get(0);
    }

    /** 计算下一条消息序号。 */
    private int nextMessageSeq(long sessionId) {
        Integer max = jdbc.queryForObject("SELECT COALESCE(MAX(seq),0) FROM agt_message WHERE session_id=? " +
                "AND del_flag=0", Integer.class, sessionId);
        return max == null ? 1 : max + 1;
    }

    /** 计算下一条步骤序号。 */
    private int nextStepSeq(long runId) {
        Integer max = jdbc.queryForObject("SELECT COALESCE(MAX(seq),0) FROM agt_step WHERE run_id=? AND del_flag=0",
                Integer.class, runId);
        return max == null ? 1 : max + 1;
    }

    /** 按顺序返回步骤。 */
    private List<Map<String, Object>> steps(long runId) {
        return jdbc.queryForList("SELECT * FROM agt_step WHERE run_id=? AND del_flag=0 ORDER BY seq", runId);
    }

    /** 安全序列化动态对象。 */
    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to serialize runtime data", ex);
        }
    }

    /** 限制快照长度。 */
    private String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    /** 将动态 Map 数值转换为 long，并兼容幂等 JSON 中的十进制字符串。 */
    private static long number(Map<String, Object> row, String key) {
        return JsonNumbers.longValue(row.get(key));
    }

    /** 空值安全文本转换。 */
    private String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /** 异常消息不向客户端暴露空值。 */
    private String safeMessage(RuntimeException ex) {
        return ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
    }

    /** 拒绝缺少幂等键的运行创建。 */
    private void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
    }

    /** 内部取消控制异常。 */
    private static final class RunCancelledException extends RuntimeException {
    }
}
