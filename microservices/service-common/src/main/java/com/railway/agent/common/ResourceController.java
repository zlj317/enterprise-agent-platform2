package com.railway.agent.common;

import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.ServiceHeaders;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** 领域资源兼容端点；所有写操作要求调用方具备平台通配管理权限。 */
@RestController
@RequestMapping("/api/v1/resources")
public class ResourceController {
    /** 白名单 CRUD 服务。 */
    private final ResourceCrudService resources;
    /** 数据库持久化幂等服务。 */
    private final IdempotencyService idempotency;

    /** 注入资源和幂等服务。 */
    public ResourceController(ResourceCrudService resources, IdempotencyService idempotency) {
        this.resources = resources;
        this.idempotency = idempotency;
    }

    /** 分页读取当前租户资源。 */
    @GetMapping("/{resource}")
    public ApiResponse<Map<String, Object>> list(@PathVariable String resource,
                                                 @RequestParam(defaultValue = "1") int page,
                                                 @RequestParam(defaultValue = "20") int size) {
        requireManager();
        return ApiResponse.ok(Map.of("records", resources.list(resource, page, size),
                "total", resources.count(resource), "page", page, "size", size));
    }

    /** 读取单条资源。 */
    @GetMapping("/{resource}/{id}")
    public ApiResponse<Map<String, Object>> get(@PathVariable String resource, @PathVariable long id) {
        requireManager();
        return ApiResponse.ok(resources.get(resource, id));
    }

    /** 创建资源；生产调用必须携带幂等键。 */
    @PostMapping("/{resource}")
    public ApiResponse<Map<String, Object>> create(@PathVariable String resource,
                                                   @RequestBody Map<String, Object> values,
                                                   @RequestHeader(ServiceHeaders.IDEMPOTENCY_KEY) String key) {
        requireManager();
        requireIdempotencyKey(key);
        return ApiResponse.ok(idempotency.execute("resource-create:" + resource, key, values,
                () -> resources.create(resource, values)));
    }

    /** 更新资源；主键和租户字段由服务端保护。 */
    @PutMapping("/{resource}/{id}")
    public ApiResponse<Map<String, Object>> update(@PathVariable String resource, @PathVariable long id,
                                                   @RequestBody Map<String, Object> values,
                                                   @RequestHeader(ServiceHeaders.IDEMPOTENCY_KEY) String key) {
        requireManager();
        requireIdempotencyKey(key);
        return ApiResponse.ok(idempotency.execute("resource-update:" + resource + ":" + id, key, values,
                () -> resources.update(resource, id, values)));
    }

    /** 软删除资源。 */
    @DeleteMapping("/{resource}/{id}")
    public ApiResponse<Void> delete(@PathVariable String resource, @PathVariable long id,
                                    @RequestHeader(ServiceHeaders.IDEMPOTENCY_KEY) String key) {
        requireManager();
        requireIdempotencyKey(key);
        idempotency.execute("resource-delete:" + resource + ":" + id, key, id,
                () -> {
                    resources.delete(resource, id);
                    return Map.of("deleted", true);
                });
        return ApiResponse.ok("Deleted", null);
    }

    /** 仅平台超级管理员可跨资源目录操作。 */
    private void requireManager() {
        if (!CallContextHolder.current().hasPermission("*:*:*")) {
            throw new com.railway.agent.contract.ApiException(403, "Platform manager permission required",
                    "PERMISSION_DENIED", "PERMISSION_DENIED");
        }
    }

    /** 阻止空幂等键；数据库唯一约束和领域事务继续提供第二层保护。 */
    private void requireIdempotencyKey(String key) {
        if (key == null || key.isBlank()) {
            throw new com.railway.agent.contract.ApiException(400, "Idempotency-Key is required",
                    "BAD_REQUEST", "IDEMPOTENCY_KEY_REQUIRED");
        }
    }
}
