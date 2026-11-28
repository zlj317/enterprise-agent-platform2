package com.railway.agent.core;

import com.railway.agent.common.IdempotencyService;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.PageResult;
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

import java.util.List;
import java.util.Map;

/** 用户记忆兼容 HTTP 边界；保留单体版路径，并强制所有写操作使用持久化幂等键。 */
@RestController
@RequestMapping("/api/v1/memory")
public class MemoryController {
    /** 用户记忆领域服务。 */
    private final MemoryService memory;
    /** 数据库持久化幂等。 */
    private final IdempotencyService idempotency;

    /** 注入记忆服务和幂等组件。 */
    public MemoryController(MemoryService memory, IdempotencyService idempotency) {
        this.memory = memory;
        this.idempotency = idempotency;
    }

    /** 返回当前用户记忆汇总。 */
    @GetMapping("/summary")
    public ApiResponse<Map<String, Object>> summary(@RequestAttribute("callContext") CallContext context) {
        return ApiResponse.ok(memory.summary(context));
    }

    /** 分页查询记忆，支持应用和类型过滤。 */
    @GetMapping
    public ApiResponse<PageResult<Map<String, Object>>> page(@RequestAttribute("callContext") CallContext context,
            @RequestParam(required = false) Long appId, @RequestParam(required = false) String type,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(memory.page(context, appId, type, page, size));
    }

    /** 执行当前用户范围内的词法记忆召回。 */
    @GetMapping("/search")
    public ApiResponse<List<Map<String, Object>>> search(@RequestAttribute("callContext") CallContext context,
            @RequestParam String query, @RequestParam(required = false) Long appId,
            @RequestParam(defaultValue = "5") int topK) {
        return ApiResponse.ok(memory.search(context, query, appId, topK));
    }

    /** 新建记忆，默认重要度为零点五。 */
    @PostMapping
    public ApiResponse<Map<String, Object>> create(@RequestAttribute("callContext") CallContext context,
            @RequestBody CreateRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        Map<String, Object> saved = idempotency.execute("memory:create", key, request,
                () -> memory.create(context, request.appId(), request.type(), request.content(),
                        request.importance() == null ? 0.5D : request.importance(), request.expiresInDays()));
        return ApiResponse.ok(saved);
    }

    /** 更新单条记忆，请求重试返回首次保存结果。 */
    @PutMapping("/{id}")
    public ApiResponse<Map<String, Object>> update(@RequestAttribute("callContext") CallContext context,
            @PathVariable long id, @RequestBody UpdateRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        Map<String, Object> saved = idempotency.execute("memory:update:" + id, key, request,
                () -> memory.update(context, id, request.appId(), request.type(), request.content(),
                        request.importance()));
        return ApiResponse.ok(saved);
    }

    /** 软删除单条记忆，幂等响应只保存删除事实而不返回正文。 */
    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@RequestAttribute("callContext") CallContext context,
            @PathVariable long id,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        idempotency.execute("memory:delete:" + id, key, Map.of("memoryId", id),
                () -> memory.delete(context, id));
        return ApiResponse.ok("Memory deleted", null);
    }

    /** 清空当前用户全部记忆或指定应用范围，并返回实际删除数量。 */
    @DeleteMapping
    public ApiResponse<Map<String, Object>> clear(@RequestAttribute("callContext") CallContext context,
            @RequestParam(required = false) Long appId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        Map<String, Object> saved = idempotency.execute("memory:clear:" + appId, key,
                Map.of("appId", appId == null ? "" : appId), () -> memory.clear(context, appId));
        return ApiResponse.ok(saved);
    }

    /** 拒绝缺少幂等键的写请求，避免浏览器重试产生重复副作用。 */
    private void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
    }

    /** 新建记忆字段；appId 为空表示当前用户归属范围内的全局记忆。 */
    public record CreateRequest(Long appId, String type, String content, Double importance, Integer expiresInDays) {
    }

    /** 可编辑记忆字段；过期时间和身份字段由独立流程管理。 */
    public record UpdateRequest(Long appId, String type, String content, Double importance) {
    }
}
