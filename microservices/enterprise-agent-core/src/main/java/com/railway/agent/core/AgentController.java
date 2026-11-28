package com.railway.agent.core;

import com.railway.agent.common.AccessControl;
import com.railway.agent.common.IdempotencyService;
import com.railway.agent.common.JsonNumbers;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.IdGenerator;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

/** Agent Core v1 HTTP 边界，完整兼容单体版运行、会话、消息和 SSE 契约。 */
@RestController
@RequestMapping("/api/v1/agent")
public class AgentController {
    /** Agent 编排运行时。 */
    private final AgentRuntimeService runtime;
    /** 持久化幂等。 */
    private final IdempotencyService idempotency;
    /** 会话和反馈持久化。 */
    private final JdbcTemplate jdbc;
    /** SSE JSON 序列化。 */
    private final ObjectMapper mapper;
    /** 有界异步执行器。 */
    private final Executor executor;

    /** 应用发布与回滚服务。 */
    private final ApplicationReleaseService releases;
    /** 注入运行、幂等和流式协作者。 */
    public AgentController(AgentRuntimeService runtime, IdempotencyService idempotency, JdbcTemplate jdbc,
                           ObjectMapper mapper, @Qualifier("agentExecutor") Executor executor,
                           ApplicationReleaseService releases) {
        this.runtime = runtime;
        this.idempotency = idempotency;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.executor = executor;
        this.releases = releases;
    }

    /** 同步运行必须携带幂等键，防止重试造成重复计费。 */
    @PostMapping("/runs")
    public ApiResponse<Map<String, Object>> run(@RequestAttribute("callContext") CallContext context,
            @RequestBody AgentRuntimeService.RunRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return ApiResponse.ok(runtime.execute(context, request, key, null).toMap());
    }

    /** v1 SSE 按阶段推送事件，浏览器断开不会取消后台持久化。 */
    @PostMapping(value = "/runs/stream", produces = "text/event-stream")
    public SseEmitter stream(@RequestAttribute("callContext") CallContext context,
                             @RequestBody AgentRuntimeService.RunRequest request) {
        AccessControl.require(context, "chat:use");
        SseEmitter emitter = new SseEmitter(65000L);
        executor.execute(() -> {
            try {
                runtime.stream(context, request, event -> {
                    try {
                        emitter.send(SseEmitter.event().name(event.type())
                                .data(mapper.writeValueAsString(event.data())));
                    } catch (IOException ignored) {
                        // 客户端断开只停止发送，不中断模型、配额或审计收尾。
                    }
                });
                emitter.complete();
            } catch (RuntimeException ex) {
                try {
                    emitter.send(SseEmitter.event().name("error").data(Map.of("message", ex.getMessage())));
                } catch (IOException ignored) {
                    // 客户端已经断开。
                }
                emitter.complete();
            }
        });
        return emitter;
    }

    /** 读取运行、步骤和消息明细。 */
    @GetMapping("/runs/{runId}")
    public ApiResponse<Map<String, Object>> run(@RequestAttribute("callContext") CallContext context,
                                                @PathVariable long runId) {
        return ApiResponse.ok(runtime.runDetail(context, runId));
    }

    /** 列出当前用户会话。 */
    @GetMapping("/sessions")
    public ApiResponse<List<Map<String, Object>>> sessions(@RequestAttribute("callContext") CallContext context,
            @RequestParam(required = false) Long appId) {
        return ApiResponse.ok(runtime.sessions(context, appId));
    }

    /** 幂等创建会话并返回数据库完整字段。 */
    @PostMapping("/sessions")
    public ApiResponse<Map<String, Object>> createSession(@RequestAttribute("callContext") CallContext context,
            @RequestBody SessionRequest request, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        Map<String, Object> saved = idempotency.execute("agent:session:" + request.appId(), key, request,
                () -> Map.of("id", runtime.createSession(context, request.appId(), request.title())));
        long id = JsonNumbers.longValue(saved.get("id"));
        if (id <= 0) {
            throw new ApiException(409, "Stored session idempotency result is invalid",
                    "REQUEST_CONFLICT", "IDEMPOTENCY_RESULT_INVALID");
        }
        return ApiResponse.ok(jdbc.queryForMap("SELECT * FROM agt_session WHERE session_id=? AND tenant_id=? " +
                "AND del_flag=0", id, context.tenantId()));
    }

    /** 幂等软删除用户会话。 */
    @DeleteMapping("/sessions/{sessionId}")
    public ApiResponse<Void> deleteSession(@RequestAttribute("callContext") CallContext context,
            @PathVariable long sessionId, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        idempotency.execute("agent:session:delete:" + sessionId, key, Map.of("sessionId", sessionId), () -> {
            runtime.deleteSession(context, sessionId);
            return Map.of("deleted", true);
        });
        return ApiResponse.ok("Session deleted", null);
    }

    /** 返回会话时间顺序消息。 */
    @GetMapping("/sessions/{sessionId}/messages")
    public ApiResponse<List<Map<String, Object>>> messages(@RequestAttribute("callContext") CallContext context,
                                                           @PathVariable long sessionId) {
        return ApiResponse.ok(runtime.sessionMessages(context, sessionId));
    }

    /** 保存消息反馈，并通过会话归属条件防止跨用户修改。 */
    @PutMapping("/messages/{messageId}/feedback")
    public ApiResponse<Void> feedback(@RequestAttribute("callContext") CallContext context,
            @PathVariable long messageId, @RequestBody FeedbackRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        AccessControl.require(context, "chat:use");
        requireKey(key);
        idempotency.execute("agent:feedback:" + messageId, key, request, () -> {
            int updated = jdbc.update("""
                    UPDATE agt_message m SET feedback=?,update_time=? WHERE msg_id=? AND tenant_id=? AND del_flag=0
                    AND EXISTS (SELECT 1 FROM agt_session s WHERE s.session_id=m.session_id AND s.user_id=? AND s.del_flag=0)
                    """, request.feedback(), LocalDateTime.now(), messageId, context.tenantId(), context.userId());
            if (updated == 0) {
                throw ApiException.notFound("Message not found");
            }
            return Map.of("saved", true);
        });
        return ApiResponse.ok("Feedback saved", null);
    }

    /** 发布当前应用配置，服务端创建不可变快照并更新发布指针。 */
    @PostMapping("/apps/{appId}/publish")
    public ApiResponse<Map<String, Object>> publish(@RequestAttribute("callContext") CallContext context,
            @PathVariable long appId, @RequestBody PublishRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        Map<String, Object> saved = idempotency.execute("agent:publish:" + appId, key, request,
                () -> releases.publish(context, appId, request.changeNote()));
        return ApiResponse.ok(saved);
    }

    /** 从指定历史快照恢复业务配置，保留租户归属和当前发布版本号。 */
    @PostMapping("/apps/{appId}/rollback/{versionId}")
    public ApiResponse<Map<String, Object>> rollback(@RequestAttribute("callContext") CallContext context,
            @PathVariable long appId, @PathVariable long versionId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        Map<String, Object> saved = idempotency.execute("agent:rollback:" + appId + ":" + versionId, key,
                Map.of("appId", appId, "versionId", versionId),
                () -> releases.rollback(context, appId, versionId));
        return ApiResponse.ok(saved);
    }

    /** 校验变更请求的幂等键。 */
    private void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
    }

    /** 创建会话请求。 */
    public record SessionRequest(long appId, String title) {
    }

    /** 消息反馈请求。 */
    public record FeedbackRequest(int feedback) {
    }

    /** 应用发布变更说明。 */
    public record PublishRequest(String changeNote) {
    }
}
