package com.railway.agent.gateway;

import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.ServiceHeaders;
import com.railway.agent.contract.ServiceTokenCodec;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** 在认证之后按 IP、租户和用户执行 Redis 原子限流，避免单实例内存计数在多副本下失效。 */
@Component
public class GatewayRateLimitFilter implements GlobalFilter, Ordered {
    /** Lua 在同一个 Redis 操作中递增计数并设置首次窗口过期时间。 */
    private static final RedisScript<Long> INCREMENT = new DefaultRedisScript<>("""
            -- 固定窗口只由第一次请求设置 TTL，后续请求不能无限延长窗口。
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then
              redis.call('EXPIRE', KEYS[1], ARGV[1])
            end
            return count
            """, Long.class);
    /** Redis 调用必须有界，避免限流组件自身把网关请求拖住。 */
    private static final Duration REDIS_TIMEOUT = Duration.ofMillis(750);
    /** 响应中标识触发限制的维度。 */
    private static final String HEADER_DIMENSION = "X-RateLimit-Dimension";

    /** Redis 响应式模板。 */
    private final ReactiveStringRedisTemplate redis;
    /** 配置阈值和故障策略。 */
    private final GatewayRateLimitProperties properties;
    /** 用于读取认证过滤器签发的用户上下文。 */
    private final ServiceTokenCodec codec;
    /** 统一错误响应序列化器。 */
    private final ObjectMapper mapper;

    /** 注入限流依赖。 */
    public GatewayRateLimitFilter(ReactiveStringRedisTemplate redis, GatewayRateLimitProperties properties,
                                  ServiceTokenCodec codec, ObjectMapper mapper) {
        this.redis = redis;
        this.properties = properties;
        this.codec = codec;
        this.mapper = mapper;
    }

    /** 认证过滤器顺序为 -100，本过滤器紧随其后执行。 */
    @Override
    public int getOrder() {
        return -90;
    }

    /** 非 API 流量直接放行；API 流量在认证上下文中逐维度检查。 */
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getURI().getPath();
        if (!properties.isEnabled() || !path.startsWith("/api/")) {
            return chain.filter(exchange);
        }
        String token = exchange.getRequest().getHeaders().getFirst(ServiceHeaders.SERVICE_TOKEN);
        final CallContext context;
        try {
            // 只接受认证过滤器签发的网关身份，不使用客户端自报租户或用户头。
            ServiceTokenCodec.Verified verified = codec.verify(token);
            if (!"enterprise-agent-gateway".equals(verified.service())) {
                return writeError(exchange, HttpStatus.UNAUTHORIZED, "AUTHENTICATION_REQUIRED");
            }
            context = verified.context();
        } catch (RuntimeException ex) {
            return writeError(exchange, HttpStatus.UNAUTHORIZED, "AUTHENTICATION_REQUIRED");
        }
        List<Dimension> dimensions = dimensions(exchange, context);
        Mono<Decision> decision = Flux.fromIterable(dimensions)
                .concatMap(dimension -> increment(dimension).map(count ->
                        new Decision(dimension, count, count > safeLimit(dimension.limit()), false)))
                .filter(Decision::exceeded)
                .next()
                // Redis 故障转换为显式决策，后续只处理响应，不捕获下游业务异常。
                .onErrorResume(error -> Mono.just(new Decision(null, 0, false, true)));
        // 先补全“未触发限制”的决策，再选择下游或错误响应；响应写入本身是空 Mono，不能使用 switchIfEmpty 推断业务结果。
        return decision.defaultIfEmpty(new Decision(null, 0, false, false)).flatMap(result -> {
            if (result.unavailable()) {
                return properties.isFailClosed()
                        ? writeError(exchange, HttpStatus.SERVICE_UNAVAILABLE, "RATE_LIMIT_UNAVAILABLE")
                        : chain.filter(exchange);
            }
            if (result.exceeded()) {
                return tooMany(exchange, result);
            }
            return chain.filter(exchange);
        });
    }

    /** 构造检查维度；公开登录只有 IP 限制，认证请求额外限制租户和用户。 */
    private List<Dimension> dimensions(ServerWebExchange exchange, CallContext context) {
        String ip = clientIp(exchange);
        if (context.tenantId() <= 0) {
            return List.of(new Dimension("ip", ip, properties.getIpLimit()));
        }
        return List.of(
                new Dimension("ip", ip, properties.getIpLimit()),
                new Dimension("tenant", Long.toString(context.tenantId()), properties.getTenantLimit()),
                new Dimension("user", Long.toString(context.userId()), properties.getUserLimit()));
    }

    /** 使用 Lua 原子递增当前窗口，并在键中写入窗口序号避免边界歧义。 */
    private Mono<Long> increment(Dimension dimension) {
        int window = Math.max(1, properties.getWindowSeconds());
        long bucket = Instant.now().getEpochSecond() / window;
        String key = "gateway:rate:" + bucket + ":" + dimension.name() + ":" + dimension.identifier();
        return redis.execute(INCREMENT, List.of(key), window * 2L)
                .next()
                .timeout(REDIS_TIMEOUT);
    }

    /** 阈值最低按一次请求处理，防止零值或负值配置造成永久拒绝。 */
    private int safeLimit(int configured) {
        return Math.max(1, configured);
    }

    /** 读取真实客户端 IP；只有显式信任代理时才采纳转发头。 */
    private String clientIp(ServerWebExchange exchange) {
        if (properties.isTrustForwardedHeaders()) {
            String forwarded = exchange.getRequest().getHeaders().getFirst("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                String first = forwarded.split(",", 2)[0].trim();
                if (validIp(first)) {
                    return first.toLowerCase(Locale.ROOT);
                }
            }
            String realIp = exchange.getRequest().getHeaders().getFirst("X-Real-IP");
            if (realIp != null && validIp(realIp.trim())) {
                return realIp.trim().toLowerCase(Locale.ROOT);
            }
        }
        InetSocketAddress address = exchange.getRequest().getRemoteAddress();
        if (address != null && address.getAddress() != null) {
            return address.getAddress().getHostAddress();
        }
        return "unknown";
    }

    /** 仅接受 IPv4/IPv6 常见字符，避免把任意伪造文本写入 Redis 键。 */
    private boolean validIp(String value) {
        return value != null && !value.isEmpty() && value.length() <= 128
                && value.matches("[0-9a-fA-F:.%]+");
    }

    /** 返回 429，并携带标准重试头和当前窗口剩余额度。 */
    private Mono<Void> tooMany(ServerWebExchange exchange, Decision decision) {
        int window = Math.max(1, properties.getWindowSeconds());
        long reset = window - (Instant.now().getEpochSecond() % window);
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        response.getHeaders().set(HttpHeaders.RETRY_AFTER, Long.toString(reset));
        response.getHeaders().set(HEADER_DIMENSION, decision.dimension().name());
        response.getHeaders().set("X-RateLimit-Limit", Integer.toString(safeLimit(decision.dimension().limit())));
        response.getHeaders().set("X-RateLimit-Remaining", "0");
        response.getHeaders().set("X-RateLimit-Reset", Long.toString(reset));
        return writeJson(exchange, HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED");
    }

    /** Redis 故障且策略为拒绝时返回 503，前端可据此区分限流与基础设施不可用。 */
    private Mono<Void> writeError(ServerWebExchange exchange, HttpStatus status, String key) {
        exchange.getResponse().setStatusCode(status);
        return writeJson(exchange, status, key);
    }

    /** 输出与平台一致的稳定错误码，不暴露 Redis 或认证内部异常。 */
    private Mono<Void> writeJson(ServerWebExchange exchange, HttpStatus status, String key) {
        ServerHttpResponse response = exchange.getResponse();
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String trace = exchange.getRequest().getHeaders().getFirst(ServiceHeaders.TRACE_ID);
        String safeTrace = trace == null || trace.isBlank() ? UUID.randomUUID().toString().replace("-", "") : trace;
        ApiResponse<Void> body = new ApiResponse<>(status.value(), status.getReasonPhrase(), null,
                safeTrace, Instant.now(), key, key);
        byte[] bytes = mapper.writeValueAsBytes(body);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)));
    }

    /** 单个限流维度及阈值。 */
    private record Dimension(String name, String identifier, int limit) {
    }

    /** 单次检查结果；unavailable 与 exceeded 互斥。 */
    private record Decision(Dimension dimension, long count, boolean exceeded, boolean unavailable) {
    }
}
