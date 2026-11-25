package com.railway.agent.iam;

import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.ServiceHeaders;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 对外认证 API；登录入口匿名访问，其余端点由网关注入用户上下文。 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    /** 认证领域服务。 */
    private final AuthService auth;

    /** 注入认证服务。 */
    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    /** 登录页租户列表。 */
    @GetMapping("/tenants")
    public ApiResponse<List<Map<String, Object>>> tenants() {
        return ApiResponse.ok(auth.tenants());
    }

    /** 用户名密码登录。 */
    @PostMapping("/login")
    public ApiResponse<AuthService.LoginResult> login(@Valid @RequestBody AuthService.LoginRequest request,
                                                       @RequestHeader(value = ServiceHeaders.ACCEPT_LANGUAGE,
                                                               required = false) String locale) {
        return ApiResponse.ok(auth.login(request, locale));
    }

    /** 演示 SSO code 登录。 */
    @PostMapping("/sso")
    public ApiResponse<AuthService.LoginResult> sso(@Valid @RequestBody AuthService.SsoRequest request,
                                                     @RequestHeader(value = ServiceHeaders.ACCEPT_LANGUAGE,
                                                             required = false) String locale) {
        return ApiResponse.ok(auth.sso(request, locale));
    }

    /** OAuth 客户端凭据换 Token。 */
    @PostMapping("/oauth/token")
    public ApiResponse<AuthService.OAuthTokenResponse> oauth(@Valid @RequestBody OAuthRequest request,
                                                              @RequestHeader(value = ServiceHeaders.ACCEPT_LANGUAGE,
                                                                      required = false) String locale) {
        return ApiResponse.ok(auth.clientToken(request.tenantId(), request.clientCode(),
                request.clientSecret(), locale));
    }

    /** 返回当前认证用户。 */
    @GetMapping("/me")
    public ApiResponse<AuthService.AuthUserView> me() {
        return ApiResponse.ok(auth.currentUser(CallContextHolder.current()));
    }

    /** 返回菜单和按钮权限元数据。 */
    @GetMapping("/permissions")
    public ApiResponse<List<Map<String, Object>>> permissions() {
        return ApiResponse.ok(auth.permissions(CallContextHolder.current()));
    }

    /** 服务端注销当前 Bearer Token。 */
    @PostMapping("/logout")
    public ApiResponse<Void> logout(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization != null && authorization.startsWith("Bearer ")) {
            auth.logout(authorization.substring(7));
        }
        return ApiResponse.ok("Logged out", null);
    }

    /** OAuth 请求只接受客户端标识、密钥和可选租户。 */
    public record OAuthRequest(Long tenantId, @NotBlank String clientCode, @NotBlank String clientSecret) {
    }
}
