package com.railway.agent.contract;

import java.time.Instant;
import java.util.List;

/**
 * 贯穿 HTTP、Feign、线程池、SSE 和消息队列的不可变调用上下文。
 * tenantId 为 0 只允许平台级公开接口或显式系统任务使用。
 */
public record CallContext(long userId, long tenantId, String username, String displayName,
                          List<String> roles, List<String> permissions, String traceId,
                          String locale, Instant expiresAt) {
    /** 复制权限集合，避免调用方在异步传递后修改原始身份。 */
    public CallContext {
        roles = roles == null ? List.of() : List.copyOf(roles);
        permissions = permissions == null ? List.of() : List.copyOf(permissions);
    }

    /** 判断当前身份是否拥有指定权限；超级管理员使用通配权限。 */
    public boolean hasPermission(String permission) {
        return permissions.contains(permission) || permissions.contains("*:*:*");
    }

    /** 为后台任务创建受系统身份约束的上下文，不伪造租户管理员权限。 */
    public static CallContext system(long tenantId, String traceId) {
        return new CallContext(0, tenantId, "system", "System", List.of("SYSTEM"),
                List.of(), traceId, "en", null);
    }

    /** 为一次新请求替换追踪标识，同时保持身份、权限和过期时间不变。 */
    public CallContext withTrace(String traceId) {
        return new CallContext(userId, tenantId, username, displayName, roles, permissions,
                traceId, locale, expiresAt);
    }
}
