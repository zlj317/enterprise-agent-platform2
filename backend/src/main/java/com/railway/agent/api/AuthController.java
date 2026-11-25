package com.railway.agent.api;

import com.railway.agent.common.ApiResponse;
import com.railway.agent.security.AuthService;
import com.railway.agent.security.AuthUser;
import com.railway.agent.security.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

import java.util.List;
import java.util.Map;

/** 公开登录/Token 端点，以及已认证身份和权限发现接口。 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    /** 执行密码、演示 SSO 和 OAuth 客户端凭据认证。 */
    private final AuthService authService;
    /** 预留审计依赖；当前认证事件由 AuthService 内部记录。 */
    private final AuditService auditService;

    /** 注入认证和审计协作者。 */
    public AuthController(AuthService authService, AuditService auditService) {
        this.authService = authService;
        this.auditService = auditService;
    }

    /** 返回启用租户，供登录页生成租户选择器。 */
    @GetMapping("/tenants")
    public ApiResponse<List<Map<String, Object>>> tenants() {
        return ApiResponse.ok(authService.tenants());
    }

    /** 校验凭据并返回不透明 Bearer 会话 Token。 */
    @PostMapping("/login")
    public ApiResponse<AuthService.LoginResult> login(@Valid @RequestBody AuthService.LoginRequest request) {
        return ApiResponse.ok("Login successful", authService.login(request));
    }

    /** 用演示 SSO code 换取会话；不是生产 OIDC 跳转流程。 */
    @PostMapping("/sso")
    public ApiResponse<AuthService.LoginResult> sso(@Valid @RequestBody AuthService.SsoRequest request) {
        return ApiResponse.ok("SSO login successful", authService.sso(request));
    }

    /** 为机器对机器 API 访问签发客户端凭据 Token。 */
    @PostMapping("/oauth/token")
    public ApiResponse<AuthService.OAuthTokenResponse> oauthToken(@Valid @RequestBody OAuthTokenRequest request) {
        return ApiResponse.ok(authService.clientToken(request.tenantId(), request.clientCode(), request.clientSecret()));
    }

    /** 返回 AuthFilter 为当前 Bearer Token 填充的认证主体。 */
    @GetMapping("/me")
    public ApiResponse<AuthUser> me(@AuthenticationPrincipal AuthUser user) {
        return ApiResponse.ok(user);
    }

    /** 返回前端路由和按钮守卫使用的菜单/动作权限码。 */
    @GetMapping("/permissions")
    public ApiResponse<List<Map<String, Object>>> permissions(@AuthenticationPrincipal AuthUser user) {
        return ApiResponse.ok(authService.permissions(user));
    }

    /** 注销当前 Bearer Token；之后使用该 Token 的请求将变为未认证。 */
    @PostMapping("/logout")
    public ApiResponse<Void> logout(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization != null && authorization.startsWith("Bearer ")) {
            // 去掉认证方案和分隔空格后再查询会话 Token。
            authService.logout(authorization.substring(7));
        }
        return ApiResponse.ok("Logged out", null);
    }

    /** 为兼容演示 SSO 客户端而保留的旧请求结构。 */
    public record SsoCodeRequest(@NotBlank String code, @NotBlank String name) {}
    /** 机器客户端凭据；校验会在服务执行前拒绝空标识或空密钥。 */
    public record OAuthTokenRequest(Long tenantId, @NotBlank String clientCode, @NotBlank String clientSecret) {}
}
