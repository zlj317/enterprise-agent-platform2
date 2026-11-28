package com.railway.agent.gateway;

import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.ServiceHeaders;
import com.railway.agent.contract.ServiceTokenCodec;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 网关认证过滤器测试，覆盖正常路由、空身份、内省故障和下游异常传播。 */
class GatewayAuthenticationFilterTest {
    /** 测试 JSON 序列化器，与网关运行时使用相同的 Jackson 3 API。 */
    private final ObjectMapper mapper = new ObjectMapper();
    /** 测试用内部签名密钥，长度满足 ServiceTokenCodec 的最小要求。 */
    private final ServiceTokenCodec codec = new ServiceTokenCodec(mapper,
            "gateway-authentication-test-secret-123456", 60);
    /** IAM 内省由 Mockito 替代，测试不依赖正在运行的 IAM 服务。 */
    private final GatewayIntrospectionService introspection = mock(GatewayIntrospectionService.class);
    /** 下游过滤器链由 Mockito 替代，便于精确控制空流与异常。 */
    private final GatewayFilterChain chain = mock(GatewayFilterChain.class);
    /** 被测过滤器组合真实签名器与模拟内省、下游链路。 */
    private final GatewayAuthenticationFilter filter = new GatewayAuthenticationFilter(
            introspection, codec, mapper);

    /** 路由成功完成空流时仍必须放行，不能被误判为未认证。 */
    @Test
    void allowsAuthenticatedRequestWhenDownstreamCompletesEmpty() {
        // 构造已通过 IAM 校验的普通租户用户身份。
        CallContext context = context();
        // 内省服务返回有效身份。
        when(introspection.introspect("Bearer valid-token", "trace-auth")).thenReturn(Mono.just(context));
        // GatewayFilterChain 成功时只发出完成信号，不产生任何数据项。
        when(chain.filter(any())).thenReturn(Mono.empty());
        // 创建携带 Bearer 和固定追踪标识的请求。
        MockServerWebExchange exchange = exchange("Bearer valid-token");

        // 执行完整过滤器链并等待响应式结果完成。
        filter.filter(exchange, chain).block();

        // 捕获实际传给下游的交换对象，原请求已被网关安全地重新封装。
        ArgumentCaptor<ServerWebExchange> routed = ArgumentCaptor.forClass(ServerWebExchange.class);
        // 确认请求确实进入下游路由。
        verify(chain).filter(routed.capture());
        // 正常路由不得被过滤器提前改写成 401。
        assertThat(exchange.getResponse().getStatusCode()).isNull();
        // 网关必须签发自己的服务身份，而不是信任客户端伪造头。
        String serviceToken = routed.getValue().getRequest().getHeaders()
                .getFirst(ServiceHeaders.SERVICE_TOKEN);
        // 验证签名令牌中的上下文与 IAM 返回身份一致。
        assertThat(codec.verify(serviceToken).context()).isEqualTo(context);
    }

    /** IAM 返回空身份时必须返回 401，且不得进入下游业务服务。 */
    @Test
    void rejectsEmptyIntrospectionResult() {
        // 模拟令牌无效或会话过期。
        when(introspection.introspect("Bearer invalid-token", "trace-auth")).thenReturn(Mono.empty());
        // 创建需要认证的请求。
        MockServerWebExchange exchange = exchange("Bearer invalid-token");

        // 执行过滤器并完成 401 响应写入。
        filter.filter(exchange, chain).block();

        // HTTP 状态必须明确为未认证。
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        // 未通过认证的请求不能到达任何业务服务。
        verify(chain, never()).filter(any());
    }

    /** IAM 网络或解析故障必须收敛为 401，不向客户端泄露内部异常。 */
    @Test
    void convertsIntrospectionFailureToUnauthorized() {
        // 模拟 IAM 暂时不可用。
        when(introspection.introspect("Bearer valid-token", "trace-auth"))
                .thenReturn(Mono.error(new IllegalStateException("iam unavailable")));
        // 创建需要认证的请求。
        MockServerWebExchange exchange = exchange("Bearer valid-token");

        // 执行过滤器并完成统一错误响应。
        filter.filter(exchange, chain).block();

        // 内省故障采用 fail-closed 策略。
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        // 认证失败时仍然阻止下游调用。
        verify(chain, never()).filter(any());
    }

    /** 下游业务异常必须原样传播，不得在响应提交后再次写入 401。 */
    @Test
    void propagatesDownstreamFailureWithoutRewritingResponse() {
        // 已认证身份可以进入下游。
        when(introspection.introspect("Bearer valid-token", "trace-auth")).thenReturn(Mono.just(context()));
        // 下游返回真实业务异常。
        when(chain.filter(any())).thenReturn(Mono.error(new IllegalStateException("downstream failed")));
        // 创建需要认证的请求。
        MockServerWebExchange exchange = exchange("Bearer valid-token");

        // block 必须把下游异常重新抛出，供网关统一错误处理器生成 500。
        assertThatThrownBy(() -> filter.filter(exchange, chain).block())
                .hasMessageContaining("downstream failed");
        // 认证过滤器不得提前修改下游响应状态。
        assertThat(exchange.getResponse().getStatusCode()).isNull();
        // 确认异常确实来自已经执行的下游链路。
        verify(chain).filter(any());
    }

    /** 构造固定的已认证用户上下文。 */
    private CallContext context() {
        // 权限和角色保持不可变，便于签名验证时进行记录等值比较。
        return new CallContext(1, 1001, "admin", "Administrator", List.of("ADMIN"),
                List.of("*:*:*"), "trace-auth", "zh-CN", null);
    }

    /** 创建带认证头和追踪标识的模拟请求。 */
    private MockServerWebExchange exchange(String authorization) {
        // 使用 GET 模拟受保护的当前用户接口。
        return MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/auth/me")
                .header(HttpHeaders.AUTHORIZATION, authorization)
                .header(ServiceHeaders.TRACE_ID, "trace-auth")
                .build());
    }
}
