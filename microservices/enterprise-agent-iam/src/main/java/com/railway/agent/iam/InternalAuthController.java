package com.railway.agent.iam;

import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.ServiceHeaders;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 仅限内部服务签名访问的认证上下文接口，不暴露在网关公网路由。 */
@RestController
@RequestMapping("/internal")
public class InternalAuthController {
    /** 认证领域服务。 */
    private final AuthService auth;

    /** 注入认证服务。 */
    public InternalAuthController(AuthService auth) {
        this.auth = auth;
    }

    /** 网关使用不透明 Bearer Token 换取可签名传递的 CallContext。 */
    @PostMapping("/auth/introspect")
    public ApiResponse<CallContext> introspect(@Valid @RequestBody IntrospectRequest request,
                                                @RequestHeader(value = ServiceHeaders.TRACE_ID, required = false) String traceId,
                                                @RequestHeader(value = ServiceHeaders.ACCEPT_LANGUAGE, required = false) String locale) {
        return ApiResponse.ok(auth.introspect(request.token(), traceId, locale));
    }

    /** 下游服务读取同租户用户最新权限，避免直接查询 IAM 表。 */
    @GetMapping("/users/{userId}/context")
    public ApiResponse<CallContext> userContext(@PathVariable long userId,
                                                @RequestHeader(value = ServiceHeaders.TRACE_ID, required = false) String traceId,
                                                @RequestHeader(value = ServiceHeaders.ACCEPT_LANGUAGE, required = false) String locale) {
        CallContext caller = CallContextHolder.current();
        return ApiResponse.ok(auth.contextForUser(userId, caller.tenantId(), traceId, locale));
    }

    /** Token 内省请求体。 */
    public record IntrospectRequest(@NotBlank String token) {
    }
}
