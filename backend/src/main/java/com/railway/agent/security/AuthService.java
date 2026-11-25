package com.railway.agent.security;

import com.railway.agent.common.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 密码登录、演示 SSO、OAuth 客户端凭据和不透明 Bearer 会话生命周期管理。
 *
 * <p>会话保存在内存中，重启后丢失且无法跨实例共享。SSO 目前把演示 code 映射到本地用户；
 * 修订架构要求的生产 OIDC 和 Redis 会话尚未实现。</p>
 */
@Service
public class AuthService {
    /** 用户名密码登录入参，可选租户 ID 或租户编码。 */
    public record LoginRequest(String username, String password, Long tenantId, String tenantCode) {}
    /** 演示 SSO 入参；code 不是生产身份提供方的断言。 */
    public record SsoRequest(Long tenantId, String code, String name) {}
    /** 不透明 Token、已认证身份和可见租户列表。 */
    public record LoginResult(String token, AuthUser user, List<Map<String, Object>> tenants) {}
    /** OAuth 客户端凭据换取的 Token 响应。 */
    public record OAuthTokenResponse(String accessToken, String tokenType, long expiresIn, AuthUser user) {}

    /** 查询用户、租户、角色、权限和 OAuth 客户端。 */
    private final JdbcTemplate jdbc;
    /** 校验 BCrypt 密码并兼容演示数据的 {noop}。 */
    private final PasswordEncoder passwordEncoder;
    /** 记录认证成功和失败事件。 */
    private final AuditService audit;
    /** 进程内不透明 Token 会话存储。 */
    private final Map<String, AuthUser> sessions = new ConcurrentHashMap<>();
    /** 会话有效期，单位小时。 */
    private final int tokenTtlHours;
    /** 触发临时锁定前允许的密码失败次数。 */
    private final int maxAttempts;
    /** 临时账号锁定时长，单位分钟。 */
    private final int lockMinutes;

    /** 注入持久化、密码校验、审计和认证策略参数。 */
    public AuthService(JdbcTemplate jdbc, PasswordEncoder passwordEncoder, AuditService audit,
                       @Value("${app.auth.token-ttl-hours:12}") int tokenTtlHours,
                       @Value("${app.auth.max-login-attempts:5}") int maxAttempts,
                       @Value("${app.auth.lock-minutes:15}") int lockMinutes) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.audit = audit;
        this.tokenTtlHours = tokenTtlHours;
        this.maxAttempts = maxAttempts;
        this.lockMinutes = lockMinutes;
    }

    /** 返回登录页所需的未删除租户列表。 */
    public List<Map<String, Object>> tenants() {
        return jdbc.queryForList("SELECT tenant_id, tenant_code, tenant_name, status, plan_level FROM sys_tenant WHERE del_flag=0 ORDER BY tenant_id");
    }

    /** 认证本地账号，执行锁定策略并签发不透明 Token。 */
    public LoginResult login(LoginRequest request) {
        Long tenantId = request.tenantId();
        if (tenantId == null && request.tenantCode() != null && !request.tenantCode().isBlank()) {
            tenantId = jdbc.queryForObject("SELECT tenant_id FROM sys_tenant WHERE tenant_code=? AND del_flag=0", Long.class, request.tenantCode());
        }
        if (tenantId == null) {
            // 演示便利：客户端未选租户时默认使用第一个启用租户。
            tenantId = jdbc.queryForObject("SELECT MIN(tenant_id) FROM sys_tenant WHERE del_flag=0 AND status=1", Long.class);
        }
        if (tenantId == null) {
            throw ApiException.unauthorized("No active tenant is available");
        }
        List<Map<String, Object>> users = jdbc.queryForList("SELECT * FROM sys_user WHERE username=? AND tenant_id=? AND del_flag=0", request.username(), tenantId);
        if (users.isEmpty()) {
            audit.recordSystem(tenantId, "LOGIN_FAILED", "USER", request.username(), Map.of("reason", "account not found"));
            throw ApiException.unauthorized("Invalid username or password");
        }
        Map<String, Object> row = users.get(0);
        if (row.get("locked_until") instanceof LocalDateTime locked && locked.isAfter(LocalDateTime.now())) {
            throw ApiException.forbidden("Account is temporarily locked. Try again later.");
        }
        if (!"1".equals(String.valueOf(row.get("status")))) {
            throw ApiException.forbidden("Account is disabled");
        }
        if (!passwordEncoder.matches(request.password(), String.valueOf(row.get("password")))) {
            int attempts = ((Number) row.getOrDefault("login_fail_count", 0)).intValue() + 1;
            LocalDateTime lockedUntil = attempts >= maxAttempts ? LocalDateTime.now().plusMinutes(lockMinutes) : null;
            jdbc.update("UPDATE sys_user SET login_fail_count=?, locked_until=? WHERE user_id=?", attempts, lockedUntil, row.get("user_id"));
            audit.recordSystem(tenantId, "LOGIN_FAILED", "USER", request.username(), Map.of("attempts", attempts));
            throw ApiException.unauthorized(attempts >= maxAttempts ? "Too many failed attempts. Account locked for " + lockMinutes + " minutes." : "Invalid username or password");
        }
        jdbc.update("UPDATE sys_user SET login_fail_count=0, locked_until=NULL, last_login_time=? WHERE user_id=?", LocalDateTime.now(), row.get("user_id"));
        AuthUser user = buildUser(row, Instant.now().plusSeconds(tokenTtlHours * 3600L));
        String token = randomToken();
        sessions.put(token, user);
        audit.record(user, "LOGIN", "USER", String.valueOf(user.userId()), Map.of("ip", "web"));
        return new LoginResult(token, user, tenants());
    }

    /** 为固定的演示 SSO 身份映射签发会话。 */
    public LoginResult sso(SsoRequest request) {
        String username = switch (request.code()) {
            case "railway-admin", "oidc-demo" -> "admin";
            case "railway-teacher" -> "teacher";
            case "railway-student" -> "student";
            default -> "teacher";
        };
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM sys_user WHERE username=? AND tenant_id=? AND del_flag=0 AND status=1", username, request.tenantId());
        AuthUser user = buildUser(row, Instant.now().plusSeconds(tokenTtlHours * 3600L));
        String token = randomToken();
        sessions.put(token, user);
        audit.record(user, "SSO_LOGIN", "USER", String.valueOf(user.userId()), Map.of("provider", "demo-oidc"));
        return new LoginResult(token, user, tenants());
    }

    /** 使用启用 OAuth 客户端的密钥换取受限 scope 的 Bearer 会话。 */
    public OAuthTokenResponse clientToken(Long tenantId, String clientCode, String clientSecret) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM sys_oauth_client WHERE client_code=? AND (? IS NULL OR tenant_id=?) AND del_flag=0",
                clientCode, tenantId, tenantId);
        if (rows.isEmpty()) {
            throw ApiException.unauthorized("Invalid OAuth client credentials");
        }
        Map<String, Object> client = rows.get(0);
        if (((Number) client.getOrDefault("status", 0)).intValue() != 1
                || !passwordEncoder.matches(clientSecret, String.valueOf(client.get("client_secret")))) {
            throw ApiException.unauthorized("Invalid OAuth client credentials");
        }
        List<String> scopes = Arrays.stream(String.valueOf(client.getOrDefault("scopes", "")).split(","))
                .map(String::trim).filter(scope -> !scope.isEmpty()).map(this::normalizeScope).toList();
        Instant expiresAt = Instant.now().plusSeconds(tokenTtlHours * 3600L);
        AuthUser user = new AuthUser(0L, ((Number) client.get("tenant_id")).longValue(), clientCode,
                String.valueOf(client.get("client_name")), "OAUTH_CLIENT", scopes, expiresAt);
        String token = randomToken();
        sessions.put(token, user);
        jdbc.update("UPDATE sys_oauth_client SET last_used_time=? WHERE client_id=?", LocalDateTime.now(), client.get("client_id"));
        audit.record(user, "OAUTH_TOKEN", "OAUTH_CLIENT", clientCode, Map.of("scopes", scopes));
        return new OAuthTokenResponse(token, "Bearer", tokenTtlHours * 3600L, user);
    }

    /** 解析 Token，清理过期会话，并重新检查本地用户启用状态。 */
    public AuthUser resolve(String token) {
        AuthUser user = sessions.get(token);
        if (user == null || user.expiresAt().isBefore(Instant.now())) {
            sessions.remove(token);
            return null;
        }
        if (user.userId() == 0L) {
            // OAuth 客户端没有 sys_user 记录，其 scope 在签发时已经固定。
            return user;
        }
        Long status = jdbc.queryForObject("SELECT status FROM sys_user WHERE user_id=? AND del_flag=0", Long.class, user.userId());
        if (status == null || status != 1) {
            sessions.remove(token);
            return null;
        }
        return user;
    }

    /** 注销一个不透明会话；Token 存在时记录审计。 */
    public void logout(String token) {
        AuthUser user = sessions.remove(token);
        if (user != null) {
            audit.record(user, "LOGOUT", "USER", String.valueOf(user.userId()), Map.of());
        }
    }

    /** 返回控制台权限元数据；OAuth 客户端暴露规范化后的 scope。 */
    public List<Map<String, Object>> permissions(AuthUser user) {
        if (user.userId() == 0L) {
            return user.permissions().stream()
                    .map(code -> Map.<String, Object>of("perm_code", code, "perm_name", code, "module", "oauth", "type", "SCOPE"))
                    .toList();
        }
        return jdbc.queryForList("""
                SELECT p.perm_code, p.perm_name, p.module, p.type
                FROM sys_user_role ur JOIN sys_role_perm rp ON ur.role_id=rp.role_id
                JOIN sys_perm p ON rp.perm_id=p.perm_id
                WHERE ur.user_id=? ORDER BY p.module, p.perm_code
                """, user.userId());
    }

    /** 根据用户行、角色、权限和过期时间构建认证身份。 */
    public AuthUser buildUser(Map<String, Object> row, Instant expiresAt) {
        long userId = ((Number) row.get("user_id")).longValue();
        long tenantId = ((Number) row.get("tenant_id")).longValue();
        List<String> roles = jdbc.queryForList("SELECT r.role_code FROM sys_user_role ur JOIN sys_role r ON ur.role_id=r.role_id WHERE ur.user_id=?", String.class, userId);
        List<String> perms = jdbc.queryForList("""
                SELECT p.perm_code FROM sys_user_role ur JOIN sys_role_perm rp ON ur.role_id=rp.role_id
                JOIN sys_perm p ON rp.perm_id=p.perm_id WHERE ur.user_id=?
                """, String.class, userId);
        if (roles.contains("SUPER_ADMIN")) {
            perms = new ArrayList<>(perms);
            // 通配权限由 PermissionService 统一识别。
            perms.add("*:*:*");
        }
        return new AuthUser(userId, tenantId, String.valueOf(row.get("username")), String.valueOf(row.get("display_name")),
                String.join(",", roles), perms, expiresAt);
    }

    /** 将公开 OAuth scope 映射为内部控制台权限码。 */
    private String normalizeScope(String scope) {
        return switch (scope) {
            case "agent:chat" -> "chat:use";
            case "runs:read" -> "monitor:run:view";
            case "usage:read" -> "usage:view";
            case "reports:read" -> "report:view";
            default -> scope;
        };
    }

    /** 生成 256 位 URL 安全不透明 Token，不编码任何身份信息。 */
    private String randomToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
