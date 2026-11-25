package com.railway.agent.security;

import com.railway.agent.common.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 权限码授权，包含五分钟进程内缓存和审计员只读策略。
 * 数据范围辅助方法返回部门限制，但调用方仍须在资源查询中实际应用这些条件。
 */
@Service
public class PermissionService {
    /** 单个用户/权限对的缓存键。 */
    private record CacheKey(long userId, String code) {}
    /** 缓存判定结果和绝对过期时间。 */
    private record CacheValue(boolean allowed, long expiresAt) {}
    /** 查询角色权限和数据范围映射。 */
    private final JdbcTemplate jdbc;
    /** 进程内权限缓存；角色变更后必须调用 invalidate(userId)。 */
    private final Map<CacheKey, CacheValue> cache = new ConcurrentHashMap<>();

    /** 注入持久化组件。 */
    public PermissionService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 依次通过 Token 权限、超管通配、缓存和 SQL 检查权限码。
     * 该底层判定不执行审计员只读限制；写操作应调用 require()。
     */
    public boolean has(AuthUser user, String code) {
        if (user == null) {
            return false;
        }
        if (user.isSuperAdmin() || user.permissions().contains(code)) {
            // 常见路径直接使用签发 Token 时的权限，避免数据库往返。
            return true;
        }
        CacheKey key = new CacheKey(user.userId(), code);
        CacheValue cached = cache.get(key);
        long now = System.currentTimeMillis();
        if (cached != null && cached.expiresAt() > now) {
            return cached.allowed();
        }
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_user_role ur JOIN sys_role_perm rp ON ur.role_id=rp.role_id
                JOIN sys_perm p ON rp.perm_id=p.perm_id WHERE ur.user_id=? AND p.perm_code=?
                """, Long.class, user.userId(), code);
        boolean allowed = count != null && count > 0;
        cache.put(key, new CacheValue(allowed, now + Duration.ofMinutes(5).toMillis()));
        return allowed;
    }

    /** 强制校验认证、审计员只读策略和请求的权限码。 */
    public void require(AuthUser user, String code) {
        if (user == null) {
            throw ApiException.unauthorized("Authentication required");
        }
        if (user.isAuditor() && !code.startsWith("audit:") && !code.startsWith("risk:") && !code.equals("usage:view")) {
            // 审计员可查看审计、风控和用量，但不能执行任何变更操作。
            throw ApiException.forbidden("Auditor accounts are read-only");
        }
        if (!has(user, code)) {
            throw ApiException.forbidden("Missing permission: " + code);
        }
    }

    /** 返回用户通过角色获得的去重数据范围类型。 */
    public List<String> dataScopes(AuthUser user) {
        return jdbc.queryForList("""
                SELECT ds.scope_type FROM sys_user_role ur JOIN sys_data_scope ds ON ur.role_id=ds.role_id
                WHERE ur.user_id=? GROUP BY ds.scope_type
                """, String.class, user.userId());
    }

    /** 返回限制 DEPT_AND_CHILD 访问的部门路径前缀。 */
    public List<String> departmentPaths(AuthUser user) {
        return jdbc.queryForList("""
                SELECT ds.scope_value FROM sys_user_role ur JOIN sys_data_scope ds ON ur.role_id=ds.role_id
                WHERE ur.user_id=? AND ds.scope_type='DEPT_AND_CHILD'
                """, String.class, user.userId());
    }

    /** 角色或权限变更后清除某用户的全部缓存判定。 */
    public void invalidate(long userId) {
        cache.keySet().removeIf(key -> key.userId() == userId);
    }
}
