package com.railway.agent.api;

import com.railway.agent.common.*;
import com.railway.agent.security.AuditService;
import com.railway.agent.security.AuthUser;
import com.railway.agent.service.MemoryService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** 租户和用户级长期记忆 API：提供检查、检索及显式生命周期操作。 */
@RestController
@RequestMapping("/api/v1/memory")
public class MemoryController {
    /** 执行归属校验、过期清理、去重和词法检索规则。 */
    private final MemoryService memory;
    /** 将手动记忆变更写入租户审计链。 */
    private final AuditService audit;
    /** 让重试的新建、更新、删除和清空请求返回原始执行结果。 */
    private final IdempotencyService idempotency;

    /** 注入记忆服务、审计和重试保护依赖。 */
    public MemoryController(MemoryService memory, AuditService audit, IdempotencyService idempotency) {
        this.memory = memory;
        this.audit = audit;
        this.idempotency = idempotency;
    }

    /** 按类型和范围返回当前主体的记忆数量汇总。 */
    @GetMapping("/summary")
    public ApiResponse<Map<String, Object>> summary(@AuthenticationPrincipal AuthUser user) {
        return ApiResponse.ok(memory.summary(user));
    }

    /** 支持按应用和类型过滤，并对分页参数做规范化后列出记忆。 */
    @GetMapping
    public ApiResponse<PageResult<Map<String, Object>>> page(@AuthenticationPrincipal AuthUser user,
            @RequestParam(required = false) Long appId, @RequestParam(required = false) String type,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(memory.page(user, appId, type, page, size));
    }

    /** 执行词法记忆召回；服务层负责归属校验和 top-K 上限控制。 */
    @GetMapping("/search")
    public ApiResponse<List<Map<String, Object>>> search(@AuthenticationPrincipal AuthUser user,
            @RequestParam String query, @RequestParam(required = false) Long appId,
            @RequestParam(defaultValue = "5") int topK) {
        return ApiResponse.ok(memory.search(user, query, appId, topK));
    }

    /** 新建记忆；未提供重要度时默认为 0.5，审计仅记录类型。 */
    @PostMapping
    public ApiResponse<Map<String, Object>> create(@AuthenticationPrincipal AuthUser user,
            @RequestBody CreateRequest request, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
        return ApiResponse.ok(idempotency.execute(user.userId() + ":memory:create:" + key, () -> {
            Map<String, Object> value = memory.create(user, request.appId(), request.type(), request.content(),
                    request.importance() == null ? 0.5 : request.importance(), request.expiresInDays());
            // 避免把可能敏感的记忆正文复制到审计明细载荷中。
            audit.record(user, "MEMORY_CREATE", "MEMORY", String.valueOf(value.get("memory_id")), Map.of("type", String.valueOf(request.type())));
            return value;
        }));
    }

    /** 更新当前用户拥有的单条记忆的应用、类型、正文和重要度。 */
    @PutMapping("/{id}")
    public ApiResponse<Map<String, Object>> update(@AuthenticationPrincipal AuthUser user, @PathVariable long id,
            @RequestBody UpdateRequest request, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
        return ApiResponse.ok(idempotency.execute(user.userId() + ":memory:update:" + id + ":" + key, () -> {
            Map<String, Object> value = memory.update(user, id, request.appId(), request.type(), request.content(), request.importance());
            // 审计只记录变更元数据，不重复保存记忆正文。
            audit.record(user, "MEMORY_UPDATE", "MEMORY", String.valueOf(id), Map.of("type", String.valueOf(request.type())));
            return value;
        }));
    }

    /** 删除一条由当前租户和用户拥有的记忆。 */
    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@AuthenticationPrincipal AuthUser user, @PathVariable long id,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
        idempotency.execute(user.userId() + ":memory:delete:" + id + ":" + key, () -> {
            memory.delete(user, id);
            audit.record(user, "MEMORY_DELETE", "MEMORY", String.valueOf(id), Map.of());
            return null;
        });
        return ApiResponse.ok("Memory deleted", null);
    }

    /** 清空当前用户拥有的全部记忆，或仅清空可选应用过滤范围内的记忆。 */
    @DeleteMapping
    public ApiResponse<Map<String, Object>> clear(@AuthenticationPrincipal AuthUser user,
            @RequestParam(required = false) Long appId, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
        int count = idempotency.execute(user.userId() + ":memory:clear:" + appId + ":" + key, () -> memory.clear(user, appId));
        // 返回删除数量，便于管理员区分“范围为空”和“清空成功”。
        audit.record(user, "MEMORY_CLEAR", "MEMORY", appId == null ? "all" : String.valueOf(appId), Map.of("count", count));
        return ApiResponse.ok(Map.of("cleared", count));
    }

    /** 新建记忆字段；appId 为空表示当前用户归属范围内的应用全局记忆。 */
    public record CreateRequest(Long appId, String type, String content, Double importance, Integer expiresInDays) {}
    /** 可编辑记忆字段；过期时间和身份字段由独立流程管理，不在此更新。 */
    public record UpdateRequest(Long appId, String type, String content, Double importance) {}
}
