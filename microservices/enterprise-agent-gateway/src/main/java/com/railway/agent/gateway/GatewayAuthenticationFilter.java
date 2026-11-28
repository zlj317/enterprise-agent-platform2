package com.railway.agent.gateway;

import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.ServiceHeaders;
import com.railway.agent.contract.ServiceTokenCodec;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/** 在路由前完成 Bearer 会话校验，并向下游签发不可伪造的服务身份。 */
@Component
public class GatewayAuthenticationFilter implements GlobalFilter, Ordered {
    /** 公开认证端点只允许匿名访问，由 IAM 校验登录凭据。 */
    private static final Set<String> PUBLIC_PATHS = Set.of(
            "/api/v1/auth/login", "/api/v1/auth/sso", "/api/v1/auth/oauth/token", "/api/v1/auth/tenants");
    /** 统一会话内省服务。 */
    private final GatewayIntrospectionService introspection;
    /** 服务身份编码器。 */
    private final ServiceTokenCodec codec;
    /** JSON 序列化器。 */
    private final ObjectMapper mapper;

    /** 注入内省服务、签名器和序列化器。 */
    public GatewayAuthenticationFilter(GatewayIntrospectionService introspection,
                                       ServiceTokenCodec codec, ObjectMapper mapper) {
        this.introspection = introspection;
        this.codec = codec;
        this.mapper = mapper;
    }

    /** 认证必须先于限流和路由执行。 */
    @Override
    public int getOrder() {
        return -100;
    }

    /** 公开路径使用系统上下文，其他 API 必须通过 IAM 内省。 */
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getURI().getPath();
        if (!path.startsWith("/api/") || PUBLIC_PATHS.contains(path)
                || path.matches("/api/v1/kb/documents/\\d+/content")) {
            return chain.filter(withSystemContext(exchange));
        }
        String authorization = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return unauthorized(exchange);
        }
        String traceId = trace(exchange);
        // 仅内省失败转换为未认证；下游业务异常必须继续交给网关错误处理器。
        Mono<CallContext> authenticated = introspection.introspect(authorization, traceId)
                .onErrorResume(error -> Mono.empty());
        // 必须先判断身份是否为空，再执行路由；路由成功完成的 Mono<Void> 本身也是空流。
        return authenticated
                .switchIfEmpty(Mono.defer(() -> unauthorized(exchange).then(Mono.empty())))
                .flatMap(context -> chain.filter(withUserContext(exchange, context)));
    }

    /** 清除客户端伪造头并写入网关签发的系统上下文。 */
    private ServerWebExchange withSystemContext(ServerWebExchange exchange) {
        String traceId = trace(exchange);
        CallContext context = CallContext.system(0, traceId);
        return decorate(exchange, context);
    }

    /** 清除客户端伪造头并写入 IAM 验证后的用户上下文。 */
    private ServerWebExchange withUserContext(ServerWebExchange exchange, CallContext context) {
        return decorate(exchange, context);
    }

    /** 统一覆盖身份协议头，防止上游直接指定租户或用户。 */
    private ServerWebExchange decorate(ServerWebExchange exchange, CallContext context) {
        String token = codec.issue("enterprise-agent-gateway", context);
        return exchange.mutate().request(request -> request.headers(headers -> {
            headers.remove(ServiceHeaders.SERVICE_TOKEN);
            headers.remove(ServiceHeaders.SERVICE_NAME);
            headers.remove(ServiceHeaders.TENANT_ID);
            headers.remove(ServiceHeaders.USER_ID);
            headers.set(ServiceHeaders.SERVICE_TOKEN, token);
            headers.set(ServiceHeaders.SERVICE_NAME, "enterprise-agent-gateway");
            headers.set(ServiceHeaders.TENANT_ID, String.valueOf(context.tenantId()));
            headers.set(ServiceHeaders.USER_ID, String.valueOf(context.userId()));
            headers.set(ServiceHeaders.TRACE_ID, context.traceId() == null ? "" : context.traceId());
        })).build();
    }

    /** 复用客户端追踪标识，缺失时生成新的 UUID。 */
    private String trace(ServerWebExchange exchange) {
        String trace = exchange.getRequest().getHeaders().getFirst(ServiceHeaders.TRACE_ID);
        return trace == null || trace.isBlank() ? UUID.randomUUID().toString().replace("-", "") : trace;
    }

    /** 返回稳定 401 JSON，不暴露 IAM 网络或解析异常。 */
    private Mono<Void> unauthorized(ServerWebExchange exchange) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        ApiResponse<Void> body = new ApiResponse<>(401, "Authentication is required", null,
                trace(exchange), Instant.now(), "AUTHENTICATION_REQUIRED", "AUTHENTICATION_REQUIRED");
        byte[] bytes = mapper.writeValueAsBytes(body);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)));
    }

}
