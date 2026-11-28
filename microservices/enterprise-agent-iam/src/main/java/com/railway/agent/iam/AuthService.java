package com.railway.agent.iam;

import com.railway.agent.common.event.OutboxRepository;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.DomainEvent;
import jakarta.validation.constraints.NotBlank;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** 密码、演示 SSO、OAuth 客户端凭据和 Bearer 会话生命周期的唯一认证入口。 */
@Service
public class AuthService {
    /** 登录入参；未指定租户时沿用单体版的默认启用租户行为。 */
    public record LoginRequest(@NotBlank String username, @NotBlank String password,
                               Long tenantId, String tenantCode) {
    }

    /** 演示 SSO 入参；code 仅映射本地演示身份，不是生产 OIDC 断言。 */
    public record SsoRequest(Long tenantId, @NotBlank String code, String name) {
    }

    /** 前端认证仓库需要的用户视图，保留 roleCodes 兼容字段。 */
    public record AuthUserView(long userId, long tenantId, String username, String displayName,
                               String roleCodes, List<String> roles, List<String> permissions,
                               Instant expiresAt) {
    }

    /** 登录结果与单体 API 保持同形，便于两套前端复用认证仓库。 */
    public record LoginResult(String token, AuthUserView user, List<Map<String, Object>> tenants) {
    }

    /** OAuth 客户端凭据响应。 */
    public record OAuthTokenResponse(String accessToken, String tokenType, long expiresIn, AuthUserView user) {
    }

    /** 关系型身份、角色、权限和客户端数据源。 */
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    /** 密码哈希校验器。 */
    private final PasswordEncoder passwordEncoder;
    /** 跨实例会话存储。 */
    private final SessionStore sessions;
    /** 与认证业务变更原子提交的 Outbox。 */
    private final OutboxRepository outbox;
    /** 会话有效期，单位小时。 */
    private final int tokenTtlHours;
    /** 锁定前允许的失败次数。 */
    private final int maxAttempts;
    /** 锁定时长，单位分钟。 */
    private final int lockMinutes;

    /** 注入认证依赖和策略参数。 */
    public AuthService(org.springframework.jdbc.core.JdbcTemplate jdbc, PasswordEncoder passwordEncoder,
                       SessionStore sessions, OutboxRepository outbox,
                       @org.springframework.beans.factory.annotation.Value("${app.auth.token-ttl-hours:12}") int tokenTtlHours,
                       @org.springframework.beans.factory.annotation.Value("${app.auth.max-login-attempts:5}") int maxAttempts,
                       @org.springframework.beans.factory.annotation.Value("${app.auth.lock-minutes:15}") int lockMinutes) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.sessions = sessions;
        this.outbox = outbox;
        this.tokenTtlHours = tokenTtlHours;
        this.maxAttempts = maxAttempts;
        this.lockMinutes = lockMinutes;
    }

    /** 返回登录页可见的未删除租户，不暴露密钥或内部配额字段。 */
    public List<Map<String, Object>> tenants() {
        return jdbc.queryForList("""
                SELECT tenant_id,tenant_code,tenant_name,status,plan_level
                FROM sys_tenant WHERE del_flag=0 ORDER BY tenant_id
                """);
    }

    /** 校验本地账号、执行失败锁定策略并签发不透明 Token。 */
    @Transactional
    public LoginResult login(LoginRequest request, String locale) {
        Long tenantId = resolveTenant(request.tenantId(), request.tenantCode());
        if (tenantId == null) {
            throw unauthorized("NO_ACTIVE_TENANT");
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT * FROM sys_user WHERE username=? AND tenant_id=? AND del_flag=0
                """, request.username(), tenantId);
        if (rows.isEmpty()) {
            outbox.append(authEvent("auth.login_failed.v1", "USER", request.username(), tenantId,
                    Map.of("reason", "ACCOUNT_NOT_FOUND")));
            throw unauthorized("INVALID_CREDENTIALS");
        }
        Map<String, Object> row = rows.get(0);
        LocalDateTime now = LocalDateTime.now();
        if (row.get("locked_until") instanceof LocalDateTime locked && locked.isAfter(now)) {
            throw new ApiException(403, "Account is temporarily locked", "PERMISSION_DENIED", "ACCOUNT_LOCKED");
        }
        if (((Number) row.getOrDefault("status", 0)).intValue() != 1) {
            throw new ApiException(403, "Account is disabled", "PERMISSION_DENIED", "ACCOUNT_DISABLED");
        }
        if (!passwordEncoder.matches(request.password(), String.valueOf(row.get("password")))) {
            int attempts = ((Number) row.getOrDefault("login_fail_count", 0)).intValue() + 1;
            LocalDateTime lockedUntil = attempts >= maxAttempts ? now.plusMinutes(lockMinutes) : null;
            jdbc.update("UPDATE sys_user SET login_fail_count=?,locked_until=? WHERE user_id=?",
                    attempts, lockedUntil, row.get("user_id"));
            outbox.append(authEvent("auth.login_failed.v1", "USER", request.username(), tenantId,
                    Map.of("reason", "INVALID_PASSWORD", "attempts", attempts)));
            throw unauthorized(attempts >= maxAttempts ? "ACCOUNT_LOCKED" : "INVALID_CREDENTIALS");
        }
        jdbc.update("UPDATE sys_user SET login_fail_count=0,locked_until=NULL,last_login_time=? WHERE user_id=?",
                now, row.get("user_id"));
        Identity identity = loadIdentity(row, Instant.now().plusSeconds(tokenTtlHours * 3600L), locale);
        String token = randomToken();
        sessions.save(token, identity.context());
        outbox.append(authEvent("auth.login.v1", "USER", String.valueOf(identity.user().userId()),
                identity.user().tenantId(), Map.of("source", "PASSWORD")));
        return new LoginResult(token, identity.user(), tenants());
    }

    /** 使用固定演示 code 映射本地用户；生产 OIDC 必须替换此方法。 */
    @Transactional
    public LoginResult sso(SsoRequest request, String locale) {
        if (request.tenantId() == null) {
            throw new ApiException(400, "tenantId is required", "BAD_REQUEST", "TENANT_REQUIRED");
        }
        String username = switch (request.code()) {
            case "railway-admin", "oidc-demo" -> "admin";
            case "railway-teacher" -> "teacher";
            case "railway-student" -> "student";
            default -> "teacher";
        };
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT * FROM sys_user WHERE username=? AND tenant_id=? AND del_flag=0 AND status=1
                """, username, request.tenantId());
        if (rows.isEmpty()) {
            throw unauthorized("INVALID_SSO_IDENTITY");
        }
        Identity identity = loadIdentity(rows.get(0), Instant.now().plusSeconds(tokenTtlHours * 3600L), locale);
        String token = randomToken();
        sessions.save(token, identity.context());
        outbox.append(authEvent("auth.login.v1", "USER", String.valueOf(identity.user().userId()),
                identity.user().tenantId(), Map.of("source", "DEMO_SSO")));
        return new LoginResult(token, identity.user(), tenants());
    }

    /** 校验启用客户端和密钥，签发仅包含规范化 scope 的机器身份。 */
    @Transactional
    public OAuthTokenResponse clientToken(Long tenantId, String clientCode, String clientSecret, String locale) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT * FROM sys_oauth_client
                WHERE client_code=? AND (? IS NULL OR tenant_id=?) AND del_flag=0
                """, clientCode, tenantId, tenantId);
        if (rows.isEmpty()) {
            throw unauthorized("INVALID_CLIENT_CREDENTIALS");
        }
        Map<String, Object> client = rows.get(0);
        if (((Number) client.getOrDefault("status", 0)).intValue() != 1
                || !passwordEncoder.matches(clientSecret, String.valueOf(client.get("client_secret")))) {
            throw unauthorized("INVALID_CLIENT_CREDENTIALS");
        }
        Instant expiresAt = Instant.now().plusSeconds(tokenTtlHours * 3600L);
        List<String> scopes = normalizeScopes(client);
        CallContext context = new CallContext(0, ((Number) client.get("tenant_id")).longValue(), clientCode,
                String.valueOf(client.get("client_name")), List.of("OAUTH_CLIENT"), scopes,
                UUID.randomUUID().toString().replace("-", ""), normalizeLocale(locale), expiresAt);
        AuthUserView user = userView(context);
        String token = randomToken();
        sessions.save(token, context);
        jdbc.update("UPDATE sys_oauth_client SET last_used_time=? WHERE client_id=?", LocalDateTime.now(), client.get("client_id"));
        outbox.append(authEvent("auth.oauth_token.v1", "OAUTH_CLIENT", clientCode, context.tenantId(),
                Map.of("scopes", scopes)));
        return new OAuthTokenResponse(token, "Bearer", tokenTtlHours * 3600L, user);
    }

    /** 内省 Token，并重新加载用户/客户端状态以即时反映禁用和权限撤销。 */
    public CallContext introspect(String token, String traceId, String locale) {
        if (token == null || token.isBlank()) {
            throw unauthorized("INVALID_TOKEN");
        }
        CallContext stored = sessions.load(token);
        if (stored == null || stored.expiresAt() == null || stored.expiresAt().isBefore(Instant.now())) {
            sessions.delete(token);
            throw unauthorized("INVALID_TOKEN");
        }
        if (stored.userId() > 0) {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT * FROM sys_user WHERE user_id=? AND tenant_id=? AND del_flag=0 AND status=1
                    """, stored.userId(), stored.tenantId());
            if (rows.isEmpty()) {
                sessions.delete(token);
                throw unauthorized("ACCOUNT_DISABLED");
            }
            return loadIdentity(rows.get(0), stored.expiresAt(), locale).context().withTrace(traceId);
        }
        List<Map<String, Object>> clients = jdbc.queryForList("""
                SELECT * FROM sys_oauth_client WHERE tenant_id=? AND client_code=? AND del_flag=0 AND status=1
                """, stored.tenantId(), stored.username());
        if (clients.isEmpty()) {
            sessions.delete(token);
            throw unauthorized("CLIENT_DISABLED");
        }
        return new CallContext(0, stored.tenantId(), stored.username(), stored.displayName(),
                stored.roles(), normalizeScopes(clients.get(0)), traceId, normalizeLocale(locale), stored.expiresAt());
    }

    /** 返回当前用户的功能权限元数据；客户端 scope 转换为只读权限描述。 */
    public List<Map<String, Object>> permissions(CallContext context) {
        if (context.userId() == 0) {
            return context.permissions().stream().map(code -> Map.<String, Object>of(
                    "perm_code", code, "perm_name", code, "module", "oauth", "type", "SCOPE")).toList();
        }
        return jdbc.queryForList("""
                SELECT DISTINCT p.perm_code,p.perm_name,p.module,p.type
                FROM sys_user_role ur JOIN sys_role_perm rp ON ur.role_id=rp.role_id
                JOIN sys_perm p ON rp.perm_id=p.perm_id
                WHERE ur.user_id=? AND ur.del_flag=0 AND p.del_flag=0
                AND (ur.expire_time IS NULL OR ur.expire_time>CURRENT_TIMESTAMP)
                ORDER BY p.module,p.perm_code
                """, context.userId());
    }

    /** 注销 Token；即使重复调用也保持幂等。 */
    public void logout(String token) {
        if (token != null && !token.isBlank()) {
            CallContext context = sessions.load(token);
            sessions.delete(token);
            if (context != null) {
                outbox.append(authEvent("auth.logout.v1", context.userId() == 0 ? "OAUTH_CLIENT" : "USER",
                        String.valueOf(context.userId() == 0 ? context.username() : context.userId()),
                        context.tenantId(), Map.of()));
            }
        }
    }

    /** 将当前内部上下文转换为前端用户视图。 */
    public AuthUserView currentUser(CallContext context) {
        return userView(context);
    }

    /** 为下游领域服务读取同租户用户的有效权限上下文。 */
    public CallContext contextForUser(long userId, long tenantId, String traceId, String locale) {
        if (tenantId <= 0) {
            throw new ApiException(403, "Tenant context is required", "PERMISSION_DENIED", "TENANT_REQUIRED");
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT * FROM sys_user WHERE user_id=? AND tenant_id=? AND del_flag=0 AND status=1
                """, userId, tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("User not found");
        }
        return loadIdentity(rows.get(0), Instant.now().plusSeconds(tokenTtlHours * 3600L), locale)
                .context().withTrace(traceId);
    }

    /** 从用户行加载当前有效角色和权限，超级管理员追加通配权限。 */
    private Identity loadIdentity(Map<String, Object> row, Instant expiresAt, String locale) {
        long userId = ((Number) row.get("user_id")).longValue();
        long tenantId = ((Number) row.get("tenant_id")).longValue();
        List<String> roles = jdbc.queryForList("""
                SELECT r.role_code FROM sys_user_role ur JOIN sys_role r ON ur.role_id=r.role_id
                WHERE ur.user_id=? AND ur.tenant_id=? AND ur.del_flag=0 AND r.del_flag=0 AND r.status=1
                AND (ur.expire_time IS NULL OR ur.expire_time>CURRENT_TIMESTAMP)
                ORDER BY r.role_code
                """, String.class, userId, tenantId);
        List<String> permissions = new ArrayList<>(jdbc.queryForList("""
                SELECT DISTINCT p.perm_code FROM sys_user_role ur
                JOIN sys_role_perm rp ON ur.role_id=rp.role_id JOIN sys_perm p ON rp.perm_id=p.perm_id
                WHERE ur.user_id=? AND ur.tenant_id=? AND ur.del_flag=0 AND rp.del_flag=0
                AND p.del_flag=0 AND (ur.expire_time IS NULL OR ur.expire_time>CURRENT_TIMESTAMP)
                """, String.class, userId, tenantId));
        if (roles.contains("SUPER_ADMIN")) {
            permissions.add("*:*:*");
        }
        String traceId = UUID.randomUUID().toString().replace("-", "");
        CallContext context = new CallContext(userId, tenantId, String.valueOf(row.get("username")),
                String.valueOf(row.get("display_name")), roles, permissions, traceId,
                normalizeLocale(locale), expiresAt);
        return new Identity(context, userView(context));
    }

    /** 将内部上下文转换为前端用户视图。 */
    private AuthUserView userView(CallContext context) {
        return new AuthUserView(context.userId(), context.tenantId(), context.username(), context.displayName(),
                String.join(",", context.roles()), context.roles(), context.permissions(), context.expiresAt());
    }

    /** 解析显式租户、租户编码或第一个启用租户。 */
    private Long resolveTenant(Long tenantId, String tenantCode) {
        if (tenantId != null) {
            return tenantId;
        }
        if (tenantCode != null && !tenantCode.isBlank()) {
            List<Long> ids = jdbc.queryForList("SELECT tenant_id FROM sys_tenant WHERE tenant_code=? AND del_flag=0 AND status=1",
                    Long.class, tenantCode);
            return ids.isEmpty() ? null : ids.get(0);
        }
        List<Long> ids = jdbc.queryForList("SELECT tenant_id FROM sys_tenant WHERE del_flag=0 AND status=1 ORDER BY tenant_id LIMIT 1",
                Long.class);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /** 将 OAuth scope 映射为内部控制台权限码。 */
    private List<String> normalizeScopes(Map<String, Object> client) {
        return java.util.Arrays.stream(String.valueOf(client.getOrDefault("scopes", "")).split(","))
                .map(String::trim).filter(value -> !value.isEmpty()).map(value -> switch (value) {
                    case "agent:chat" -> "chat:use";
                    case "runs:read" -> "monitor:run:view";
                    case "usage:read" -> "usage:view";
                    case "reports:read" -> "report:view";
                    default -> value;
                }).distinct().collect(Collectors.toList());
    }

    /** 语言只保留简体中文和英文两种受支持取值。 */
    private String normalizeLocale(String locale) {
        return locale != null && locale.toLowerCase(Locale.ROOT).startsWith("zh") ? "zh-CN" : "en";
    }

    /** 认证事件只包含非敏感字段，由 enterprise-agent-audit 异步消费。 */
    private DomainEvent authEvent(String type, String resourceType, String resourceId,
                                  long tenantId, Map<String, Object> details) {
        Map<String, Object> payload = new LinkedHashMap<>(details);
        payload.put("action", type.toUpperCase(Locale.ROOT).replace('.', '_'));
        payload.put("resourceType", resourceType);
        payload.put("resourceId", resourceId);
        return new DomainEvent(UUID.randomUUID().toString().replace("-", ""), type, resourceId,
                tenantId, UUID.randomUUID().toString().replace("-", ""), Instant.now(), payload);
    }

    /** 生成 256 位 URL 安全不透明 Token。 */
    private String randomToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 构造稳定未认证异常。 */
    private ApiException unauthorized(String errorCode) {
        return new ApiException(401, "Authentication failed", "AUTHENTICATION_REQUIRED", errorCode);
    }

    /** 身份上下文与对外用户视图成对返回，避免重复查询。 */
    private record Identity(CallContext context, AuthUserView user) {
    }
}
