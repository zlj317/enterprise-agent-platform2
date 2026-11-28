package com.railway.agent.api;

import com.railway.agent.common.*;
import com.railway.agent.security.AuditService;
import com.railway.agent.security.AuthUser;
import com.railway.agent.security.PermissionService;
import com.railway.agent.service.AgentRuntimeService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ExecutorService;

/** Agent 执行、SSE 对话、会话、反馈和应用版本管理的 HTTP 边界。 */
@RestController
@RequestMapping("/api/v1/agent")
public class AgentController {
    /** 执行有界模型/工具循环，并负责租户级会话持久化。 */
    private final AgentRuntimeService runtime;
    /** 在敏感控制器操作前校验显式动作权限。 */
    private final PermissionService permissions;
    /** 将发布和回滚事件追加到租户哈希链审计日志。 */
    private final AuditService audit;
    /** 客户端使用相同 key 重试写操作时，防止重复副作用。 */
    private final IdempotencyService idempotency;
    /** 执行控制器级反馈和应用版本 SQL。 */
    private final JdbcTemplate jdbc;
    /** 使用应用 Jackson 配置序列化 SSE 事件载荷。 */
    private final ObjectMapper objectMapper;
    /** 将长耗时流式执行移出 Servlet 请求线程。 */
    private final ExecutorService executor;

    /** 注入运行时、安全、持久化和异步流式协作者。 */
    public AgentController(AgentRuntimeService runtime, PermissionService permissions, AuditService audit,
                           IdempotencyService idempotency, JdbcTemplate jdbc, ObjectMapper objectMapper,
                           ExecutorService executor) {
        this.runtime = runtime;
        this.permissions = permissions;
        this.audit = audit;
        this.idempotency = idempotency;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.executor = executor;
    }

    /** 执行一次完整 Agent 运行并返回持久化结果。 */
    @PostMapping("/runs")
    public ApiResponse<AgentRuntimeService.RunResult> run(@AuthenticationPrincipal AuthUser user,
            @RequestBody AgentRuntimeService.RunRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        // 按操作人和应用隔离重放保护，重试不能再次产生计费运行。
        return ApiResponse.ok(idempotency.execute(user.userId() + ":agent:run:" + request.appId() + ":" + key,
                () -> runtime.execute(user, request, null)));
    }

    /** 流式发送分阶段 SSE 事件，同时运行时继续持久化完整记录。 */
    @PostMapping(value = "/runs/stream", produces = "text/event-stream")
    public SseEmitter stream(@AuthenticationPrincipal AuthUser user, @RequestBody AgentRuntimeService.RunRequest request) {
        permissions.require(user, "chat:use");
        // 单个浏览器连接最多 65 秒；超时后仍可通过运行记录查询结果。
        SseEmitter emitter = new SseEmitter(65000L);
        executor.execute(() -> {
            // 线程级身份和追踪状态不会自动传播到线程池线程。
            CurrentUserContext.set(user);
            TraceContext.set(null);
            try {
                runtime.execute(user, request, event -> {
                    try {
                        emitter.send(SseEmitter.event().name(event.type()).data(objectMapper.writeValueAsString(event.data())));
                    } catch (IOException ignored) {
                        // 浏览器断开不能取消持久化、配额结算或审计。
                    }
                });
                emitter.complete();
            } catch (RuntimeException ex) {
                try {
                    emitter.send(SseEmitter.event().name("error").data(Map.of("message", ex.getMessage())));
                } catch (IOException ignored) {
                    // 客户端已断开连接。
                }
                emitter.complete();
            } finally {
                // 线程池复用前必须清除上一个请求的租户和追踪身份。
                CurrentUserContext.clear();
                TraceContext.clear();
            }
        });
        return emitter;
    }

    /** 读取一条租户拥有的运行记录及其消息、步骤、用量和终态。 */
    @GetMapping("/runs/{runId}")
    public ApiResponse<Map<String, Object>> run(@AuthenticationPrincipal AuthUser user, @PathVariable long runId) {
        return ApiResponse.ok(runtime.runDetail(user, runId));
    }

    /** 列出当前用户会话，可按 Agent 应用过滤。 */
    @GetMapping("/sessions")
    public ApiResponse<List<Map<String, Object>>> sessions(@AuthenticationPrincipal AuthUser user,
            @RequestParam(required = false) Long appId) {
        return ApiResponse.ok(runtime.sessions(user, appId));
    }

    /** 创建会话并重新查询数据库默认/生成字段。 */
    @PostMapping("/sessions")
    public ApiResponse<Map<String, Object>> createSession(@AuthenticationPrincipal AuthUser user,
            @RequestBody SessionRequest request, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        long id = idempotency.execute(user.userId() + ":agent:session:" + key,
                () -> runtime.createSession(user, request.appId(), request.title()));
        return ApiResponse.ok(jdbc.queryForMap("SELECT * FROM agt_session WHERE session_id=? AND tenant_id=? AND del_flag=0", id, user.tenantId()));
    }

    /** 软删除当前用户拥有的会话。 */
    @DeleteMapping("/sessions/{sessionId}")
    public ApiResponse<Void> deleteSession(@AuthenticationPrincipal AuthUser user, @PathVariable long sessionId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        idempotency.execute(user.userId() + ":agent:session:delete:" + sessionId + ":" + key, () -> {
            runtime.deleteSession(user, sessionId);
            return null;
        });
        return ApiResponse.ok("Session deleted", null);
    }

    /** 按时间顺序返回租户拥有会话的消息。 */
    @GetMapping("/sessions/{sessionId}/messages")
    public ApiResponse<List<Map<String, Object>>> messages(@AuthenticationPrincipal AuthUser user, @PathVariable long sessionId) {
        return ApiResponse.ok(runtime.sessionMessages(user, sessionId));
    }

    /** 仅当消息属于调用方会话时保存点赞/点踩反馈。 */
    @PutMapping("/messages/{messageId}/feedback")
    public ApiResponse<Void> feedback(@AuthenticationPrincipal AuthUser user, @PathVariable long messageId,
            @RequestBody FeedbackRequest request, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        idempotency.execute(user.userId() + ":agent:feedback:" + messageId + ":" + key, () -> {
            int updated = jdbc.update("""
                    UPDATE agt_message m SET feedback=?,update_time=? WHERE msg_id=? AND tenant_id=? AND del_flag=0
                    AND EXISTS (SELECT 1 FROM agt_session s WHERE s.session_id=m.session_id AND s.user_id=? AND s.del_flag=0)
                    """, request.feedback(), LocalDateTime.now(), messageId, user.tenantId(), user.userId());
            if (updated == 0) {
                // 不暴露消息 ID 是否存在于其他租户或属于其他用户。
                throw ApiException.notFound("Message not found");
            }
            return null;
        });
        return ApiResponse.ok("Feedback saved", null);
    }

    /** 对当前应用配置生成快照，并将该不可变版本标记为已发布。 */
    @PostMapping("/apps/{appId}/publish")
    public ApiResponse<Map<String, Object>> publish(@AuthenticationPrincipal AuthUser user, @PathVariable long appId,
            @RequestBody PublishRequest request, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        permissions.require(user, "agent:app:publish");
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":agent:publish:" + appId + ":" + key, () -> {
            // 先按租户解析应用，其他租户的 ID 统一视为不存在。
            Map<String, Object> app = app(appId, user.tenantId());
            int version = ((Number) app.getOrDefault("published_version", 0)).intValue() + 1;
            long versionId = SnowflakeId.next();
            LocalDateTime now = LocalDateTime.now();
            jdbc.update("""
                    INSERT INTO agt_app_version(version_id,tenant_id,app_id,version_no,snapshot,change_note,operator_id,
                    create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,?,?,?,?,?,?,0)
                    """, versionId, user.tenantId(), appId, version, writeJson(app),
                    request.changeNote(), user.userId(), now, now, user.userId());
            // 迁移到集群部署时，发布指针和快照插入应放在同一事务中。
            jdbc.update("UPDATE agt_app SET status=1,published_version=?,update_time=? WHERE app_id=? AND tenant_id=?",
                    version, now, appId, user.tenantId());
            audit.record(user, "APP_PUBLISH", "APP", String.valueOf(appId), Map.of("version", version));
            return jdbc.queryForMap("SELECT * FROM agt_app WHERE app_id=? AND tenant_id=? AND del_flag=0", appId, user.tenantId());
        }));
    }

    /** 从租户拥有的快照恢复可编辑配置，不重写归属元数据。 */
    @PostMapping("/apps/{appId}/rollback/{versionId}")
    public ApiResponse<Map<String, Object>> rollback(@AuthenticationPrincipal AuthUser user, @PathVariable long appId,
            @PathVariable long versionId, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        permissions.require(user, "agent:app:publish");
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":agent:rollback:" + appId + ":" + versionId + ":" + key, () -> {
            Map<String, Object> version = jdbc.queryForMap("SELECT * FROM agt_app_version WHERE version_id=? AND app_id=? AND tenant_id=? AND del_flag=0",
                    versionId, appId, user.tenantId());
            Map<String, Object> snapshot = readJson(String.valueOf(version.get("snapshot")));
            // 回滚可恢复业务配置，但绝不能恢复身份和版本管理字段。
            Set<String> reserved = Set.of("appId", "tenantId", "createTime", "updateTime", "createBy", "delFlag", "publishedVersion");
            Map<String, Object> allowed = new LinkedHashMap<>();
            snapshot.forEach((name, value) -> {
                if (!reserved.contains(name)) {
                    allowed.put(name, value);
                }
            });
            // 列名来自可信的已存快照，值仍使用命名绑定参数。
            String assignments = allowed.keySet().stream().map(name -> name.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT) + "=:" + name)
                    .collect(java.util.stream.Collectors.joining(","));
            Map<String, Object> params = new HashMap<>(allowed);
            params.put("appId", appId);
            params.put("tenantId", user.tenantId());
            params.put("updateTime", LocalDateTime.now());
            jdbc.update("UPDATE agt_app SET " + assignments + ",update_time=:updateTime WHERE app_id=:appId AND tenant_id=:tenantId", params);
            audit.record(user, "APP_ROLLBACK", "APP", String.valueOf(appId), Map.of("versionId", versionId));
            return app(appId, user.tenantId());
        }));
    }

    /** 加载未删除应用；不存在时统一返回 404，不泄露跨租户存在性。 */
    private Map<String, Object> app(long appId, long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_app WHERE app_id=? AND tenant_id=? AND del_flag=0", appId, tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("Agent application not found");
        }
        return rows.get(0);
    }

    /** 序列化应用快照；失败表示服务端状态损坏，而非客户端输入错误。 */
    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to serialize application snapshot", ex);
        }
    }

    /** 反序列化可信快照；JSON 损坏时转换为受控服务端错误。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> readJson(String value) {
        try {
            return objectMapper.readValue(value, Map.class);
        } catch (Exception ex) {
            throw new ApiException(500, "Stored application snapshot is invalid");
        }
    }

    /** 拒绝缺少重试安全请求头的变更请求。 */
    private void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
    }

    /** 在已有应用下创建会话的客户端入参。 */
    public record SessionRequest(long appId, String title) {}
    /** 客户端反馈值，运行界面使用正/负整数选项。 */
    public record FeedbackRequest(int feedback) {}
    /** 与应用版本快照一起保存的可选发布说明。 */
    public record PublishRequest(String changeNote) {}
}
