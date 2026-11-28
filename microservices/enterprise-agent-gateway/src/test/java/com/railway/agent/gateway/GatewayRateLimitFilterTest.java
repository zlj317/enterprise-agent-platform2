package com.railway.agent.gateway;

import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.ServiceHeaders;
import com.railway.agent.contract.ServiceTokenCodec;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 网关限流过滤器测试，覆盖放行、IP 超限、多维计数和 Redis 故障策略。 */
class GatewayRateLimitFilterTest {
    /** JSON 序列化器。 */
    private final ObjectMapper mapper = new ObjectMapper();
    /** 测试用内部签名密钥。 */
    private final ServiceTokenCodec codec = new ServiceTokenCodec(mapper,
            "gateway-rate-limit-test-secret-123456", 60);
    /** Redis 模板由 Mockito 替代，不依赖外部中间件。 */
    private final ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
    /** 下游过滤器链。 */
    private final GatewayFilterChain chain = mock(GatewayFilterChain.class);

    /** 正常请求应依次检查 IP、租户和用户，并调用下游。 */
    @Test
    void allowsAuthenticatedRequestWithinAllDimensions() {
        GatewayRateLimitProperties properties = properties(false);
        doReturn(Flux.just(1L)).when(redis).execute(any(RedisScript.class), anyList(), any(Object[].class));
        when(chain.filter(any())).thenReturn(Mono.empty());
        MockServerWebExchange exchange = exchange(1001, 1);

        GatewayRateLimitFilter filter = new GatewayRateLimitFilter(redis, properties, codec, mapper);
        filter.filter(exchange, chain).block();

        verify(chain).filter(exchange);
        verify(redis, times(3)).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    /** IP 超过阈值时应短路返回 429，且不调用下游。 */
    @Test
    void rejectsWhenIpWindowExceeded() {
        GatewayRateLimitProperties properties = properties(false);
        properties.setIpLimit(2);
        doReturn(Flux.just(3L)).when(redis).execute(any(RedisScript.class), anyList(), any(Object[].class));
        MockServerWebExchange exchange = exchange(1001, 1);

        GatewayRateLimitFilter filter = new GatewayRateLimitFilter(redis, properties, codec, mapper);
        filter.filter(exchange, chain).block();

        verify(chain, never()).filter(any());
        verify(redis, times(1)).execute(any(RedisScript.class), anyList(), any(Object[].class));
        org.assertj.core.api.Assertions.assertThat(exchange.getResponse().getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        org.assertj.core.api.Assertions.assertThat(exchange.getResponse().getHeaders().getFirst("Retry-After"))
                .isNotBlank();
    }

    /** fail-closed 模式下 Redis 故障必须返回 503。 */
    @Test
    void failsClosedWhenRedisUnavailable() {
        GatewayRateLimitProperties properties = properties(true);
        doReturn(Flux.error(new IllegalStateException("redis unavailable")))
                .when(redis).execute(any(RedisScript.class), anyList(), any(Object[].class));
        MockServerWebExchange exchange = exchange(1001, 1);

        GatewayRateLimitFilter filter = new GatewayRateLimitFilter(redis, properties, codec, mapper);
        filter.filter(exchange, chain).block();

        verify(chain, never()).filter(any());
        org.assertj.core.api.Assertions.assertThat(exchange.getResponse().getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    /** 关闭限流时不应访问 Redis。 */
    @Test
    void skipsRedisWhenDisabled() {
        GatewayRateLimitProperties properties = properties(false);
        properties.setEnabled(false);
        when(chain.filter(any())).thenReturn(Mono.empty());
        MockServerWebExchange exchange = exchange(1001, 1);

        GatewayRateLimitFilter filter = new GatewayRateLimitFilter(redis, properties, codec, mapper);
        filter.filter(exchange, chain).block();

        verify(chain).filter(exchange);
        verify(redis, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    /** 创建带真实签名上下文的请求，确保过滤器不依赖客户端自报身份。 */
    private MockServerWebExchange exchange(long tenantId, long userId) {
        CallContext context = new CallContext(userId, tenantId, "admin", "Admin", List.of("ADMIN"),
                List.of("*:*:*"), "trace-rate-limit", "zh-CN", null);
        String token = codec.issue("enterprise-agent-gateway", context);
        return MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/agent/runs")
                .remoteAddress(new InetSocketAddress("203.0.113.10", 12345))
                .header(ServiceHeaders.SERVICE_NAME, "enterprise-agent-gateway")
                .header(ServiceHeaders.SERVICE_TOKEN, token)
                .header(ServiceHeaders.TRACE_ID, "trace-rate-limit")
                .build());
    }

    /** 创建可重复的限流配置。 */
    private GatewayRateLimitProperties properties(boolean failClosed) {
        GatewayRateLimitProperties properties = new GatewayRateLimitProperties();
        properties.setFailClosed(failClosed);
        return properties;
    }
}
