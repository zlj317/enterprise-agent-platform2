package com.railway.agent.gateway;

import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.UUID;

/** 面向运维身份的拓扑查询入口；独立执行 Bearer 认证和运行监控权限校验。 */
@RestController
@RequestMapping("/api/v1/system")
public class TopologyController {
    /** 统一会话内省服务，本地控制器不能依赖代理路由过滤器。 */
    private final GatewayIntrospectionService introspection;
    /** 实时拓扑聚合服务。 */
    private final TopologyService topologyService;

    /** 注入内省服务和拓扑服务。 */
    public TopologyController(GatewayIntrospectionService introspection, TopologyService topologyService) {
        this.introspection = introspection;
        this.topologyService = topologyService;
    }

    /** 只有具备运行监控权限的身份可以查看内部服务与中间件地址。 */
    @GetMapping("/topology")
    public Mono<ResponseEntity<ApiResponse<TopologyService.TopologySnapshot>>> topology(ServerWebExchange exchange) {
        // 本地控制器不经过代理路由过滤器，必须直接执行与代理路由相同的 Bearer 内省。
        String authorization = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        String requestTrace = exchange.getRequest().getHeaders().getFirst("X-Trace-Id");
        String traceId = requestTrace == null || requestTrace.isBlank()
                ? UUID.randomUUID().toString().replace("-", "") : requestTrace;
        // 内省失败统一转换为空流；拓扑聚合自身的异常仍交给全局错误处理器记录 500。
        Mono<CallContext> authenticated = introspection.introspect(authorization, traceId)
                .onErrorResume(error -> Mono.empty());
        return authenticated.flatMap(context -> {
            // 拓扑包含内部地址，只有明确具备运行监控权限的用户才能读取。
            if (!context.hasPermission("monitor:run:view")) {
                return Mono.just(forbidden(context));
            }
            return topologyService.snapshot().map(snapshot -> {
                // 显式保留用户追踪标识，便于把拓扑刷新与网关日志关联。
                ApiResponse<TopologyService.TopologySnapshot> body = new ApiResponse<>(0, "success", snapshot,
                        context.traceId(), Instant.now(), "SUCCESS", null);
                return ResponseEntity.ok(body);
            });
        }).switchIfEmpty(Mono.fromSupplier(() -> unauthorized(traceId)));
    }

    /** 构造未认证响应，不暴露 IAM 网络或令牌解析细节。 */
    private ResponseEntity<ApiResponse<TopologyService.TopologySnapshot>> unauthorized(String traceId) {
        ApiResponse<TopologyService.TopologySnapshot> body = new ApiResponse<>(401,
                "Authentication is required", null, traceId, Instant.now(),
                "AUTHENTICATION_REQUIRED", "AUTHENTICATION_REQUIRED");
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(body);
    }

    /** 构造权限不足响应，保留已认证用户的追踪标识。 */
    private ResponseEntity<ApiResponse<TopologyService.TopologySnapshot>> forbidden(CallContext context) {
        ApiResponse<TopologyService.TopologySnapshot> body = new ApiResponse<>(403,
                "Operation is not permitted", null, context.traceId(), Instant.now(),
                "FORBIDDEN", "PERMISSION_DENIED");
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(body);
    }
}
