package com.railway.agent.gateway;

import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.ServiceHeaders;
import com.railway.agent.contract.ServiceTokenCodec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Instant;

/** 网关统一会话内省；代理路由和网关本地控制器共享同一套 Bearer 校验语义。 */
@Service
public class GatewayIntrospectionService {
    /** IAM 内省客户端。 */
    private final WebClient iam;
    /** 服务身份签名器。 */
    private final ServiceTokenCodec codec;

    /** 注入 IAM 地址和签名器，创建可复用的响应式客户端。 */
    public GatewayIntrospectionService(@Value("${app.services.enterprise-agent-iam}") String iamUrl,
                                       ServiceTokenCodec codec) {
        this.iam = WebClient.builder().baseUrl(iamUrl).build();
        this.codec = codec;
    }

    /** 校验 Bearer 会话并返回 IAM 确认的上下文；缺失、过期或非法身份返回空流。 */
    public Mono<CallContext> introspect(String authorization, String traceId) {
        // 只接受标准 Bearer 头，避免把原始 Token 或其他认证方案误交给 IAM。
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return Mono.empty();
        }
        // 去除令牌首尾空白，空令牌无需发起内部网络调用。
        String token = authorization.substring(7).trim();
        if (token.isEmpty()) {
            return Mono.empty();
        }
        // 内省调用本身使用网关签发的短时系统身份，不携带终端用户权限。
        String serviceToken = codec.issue("enterprise-agent-gateway", CallContext.system(0, traceId));
        return iam.post()
                .uri("/internal/auth/introspect")
                .header(ServiceHeaders.SERVICE_NAME, "enterprise-agent-gateway")
                .header(ServiceHeaders.SERVICE_TOKEN, serviceToken)
                .header(ServiceHeaders.TENANT_ID, "0")
                .header(ServiceHeaders.TRACE_ID, traceId)
                .bodyValue(new TokenRequest(token))
                .retrieve()
                .bodyToMono(IntrospectionResponse.class)
                // IAM 业务失败或空响应都不能视为已认证。
                .filter(result -> result != null && result.code() == 0 && result.data() != null)
                .map(IntrospectionResponse::data)
                // 过期时间由 IAM 签发，网关再次校验以避免时钟或缓存边界放行。
                .filter(context -> context.expiresAt() == null
                        || !context.expiresAt().isBefore(Instant.now()));
    }

    /** IAM 内省接口的最小 Token 请求体。 */
    private record TokenRequest(String token) {
    }

    /** IAM 统一响应包装，只读取网关认证所需的业务码和调用上下文。 */
    private record IntrospectionResponse(int code, CallContext data) {
    }
}
