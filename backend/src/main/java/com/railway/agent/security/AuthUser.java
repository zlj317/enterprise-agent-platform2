package com.railway.agent.security;

import java.time.Instant;
import java.util.List;

/**
 * 控制器、服务和后台线程共享的不可变认证主体。
 * @param userId 本地用户 ID；OAuth 客户端身份使用 0。
 * @param tenantId 该主体访问资源所属的租户。
 * @param username 登录名或 OAuth 客户端编码。
 * @param displayName 便于阅读的身份名称。
 * @param roleCodes 签发 Token 时捕获的逗号分隔角色编码。
 * @param permissions 签发 Token 时捕获的权限码或 scope。
 * @param expiresAt 会话绝对过期时间。
 */
public record AuthUser(long userId, long tenantId, String username, String displayName,
                       String roleCodes, List<String> permissions, Instant expiresAt) {
    /** 是否拥有平台级 SUPER_ADMIN 角色。 */
    public boolean isSuperAdmin() {
        return roleCodes != null && roleCodes.contains("SUPER_ADMIN");
    }

    /** 是否为只读 AUDITOR 账号，超级管理员除外。 */
    public boolean isAuditor() {
        return roleCodes != null && roleCodes.contains("AUDITOR") && !isSuperAdmin();
    }
}
