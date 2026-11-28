package com.railway.agent.gateway;

import com.railway.agent.contract.ApiResponse;
import org.springframework.web.server.WebExceptionHandler;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;

/** 将网关路由和认证异常转换为统一 JSON 错误。 */
@Component
@Order(-2)
public class GatewayErrorHandler implements WebExceptionHandler {
    /** 网关异常日志器，用于保留堆栈和请求路径而不向客户端泄露内部细节。 */
    private static final Logger log = LoggerFactory.getLogger(GatewayErrorHandler.class);
    /** JSON 序列化器。 */
    private final ObjectMapper mapper;

    /** 注入序列化器。 */
    public GatewayErrorHandler(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** 根据 HTTP 状态选择稳定消息键。 */
    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
        int statusCode = exchange.getResponse().getStatusCode() == null
                ? 500 : exchange.getResponse().getStatusCode().value();
        HttpStatus status = HttpStatus.resolve(statusCode) == null ? HttpStatus.INTERNAL_SERVER_ERROR
                : HttpStatus.resolve(statusCode);
        String key = switch (statusCode) {
            case 400 -> "BAD_REQUEST";
            case 401 -> "AUTHENTICATION_REQUIRED";
            case 403 -> "PERMISSION_DENIED";
            case 404 -> "RESOURCE_NOT_FOUND";
            case 409 -> "REQUEST_CONFLICT";
            case 429 -> "RATE_LIMITED";
            default -> "INTERNAL_ERROR";
        };
        // 序列化异常可能发生在 200 状态写入之后，因此内部错误键同样需要保留完整堆栈。
        if (statusCode >= 500 || "INTERNAL_ERROR".equals(key)) {
            log.error("Gateway request failed: {} {}", exchange.getRequest().getMethod(),
                    exchange.getRequest().getURI().getPath(), ex);
        }
        exchange.getResponse().setStatusCode(status);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String trace = exchange.getRequest().getHeaders().getFirst("X-Trace-Id");
        ApiResponse<Void> body = new ApiResponse<>(statusCode, status.getReasonPhrase(), null,
                trace, Instant.now(), key, key);
        byte[] bytes = mapper.writeValueAsBytes(body);
        return exchange.getResponse().writeWith(Mono.just(exchange.getResponse().bufferFactory().wrap(bytes)));
    }
}
