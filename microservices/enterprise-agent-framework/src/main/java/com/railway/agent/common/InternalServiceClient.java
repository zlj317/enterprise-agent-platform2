package com.railway.agent.common;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.ServiceHeaders;
import com.railway.agent.contract.ServiceTokenCodec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

/** 领域服务间的签名 HTTP 客户端；演示直连地址和生产容器地址都通过环境变量覆盖。 */
@Component
public class InternalServiceClient {
    /** 服务名到内部基础地址的映射。 */
    private final Map<String, String> serviceUrls;
    /** 当前服务身份签名器。 */
    private final ServiceTokenCodec codec;
    /** 当前服务配置。 */
    private final ServiceProperties properties;
    /** 带连接和读取超时的 HTTP 客户端。 */
    private final RestClient restClient;
    /** 将统一响应包装动态转换为调用方期望的领域类型。 */
    private final ObjectMapper mapper;

    /** 注入结构化服务目录、签名器、JSON 转换器和超时参数。 */
    public InternalServiceClient(ServiceCatalogProperties catalog,
                                 ServiceTokenCodec codec, ServiceProperties properties, ObjectMapper mapper,
                                 @Value("${app.model.connect-timeout-ms:10000}") int connectTimeout,
                                 @Value("${app.model.read-timeout-ms:60000}") int readTimeout) {
        this.serviceUrls = catalog.getServices();
        this.codec = codec;
        this.properties = properties;
        this.mapper = mapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeout);
        factory.setReadTimeout(readTimeout);
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    /** 调用下游内部 GET 接口，并自动传播当前调用上下文。 */
    public <T> T get(String serviceName, String path, Class<T> responseType) {
        return get(serviceName, path, null, responseType);
    }

    /** 调用下游内部 GET 接口，可额外声明只属于本次调用的幂等键。 */
    public <T> T get(String serviceName, String path, String idempotencyKey, Class<T> responseType) {
        try {
            // 先按动态 JSON 读取，统一在本地完成错误转换和响应解包。
            Object body = restClient.get().uri(baseUrl(serviceName) + path)
                    .headers(headers -> contextHeaders(headers, idempotencyKey)).retrieve().body(Object.class);
            return unwrap(body, responseType);
        } catch (RestClientResponseException ex) {
            throw translate(ex);
        } catch (org.springframework.web.client.ResourceAccessException ex) {
            // 连接拒绝和读取超时属于依赖不可用，不能暴露为本地 500。
            throw new ApiException(503, "Dependency service is unavailable", "INTERNAL_ERROR", "DEPENDENCY_UNAVAILABLE");
        }
    }

    /** 调用下游内部 POST 接口，并自动传播当前调用上下文。 */
    public <T> T post(String serviceName, String path, Object body, Class<T> responseType) {
        return post(serviceName, path, body, null, responseType);
    }

    /** 调用下游内部 POST 接口，可额外声明只属于本次调用的幂等键。 */
    public <T> T post(String serviceName, String path, Object body, String idempotencyKey, Class<T> responseType) {
        try {
            // POST 与 GET 共享同一错误契约，防止某一调用方丢失稳定 messageKey。
            Object response = restClient.post().uri(baseUrl(serviceName) + path)
                    .headers(headers -> contextHeaders(headers, idempotencyKey)).body(body).retrieve().body(Object.class);
            return unwrap(response, responseType);
        } catch (RestClientResponseException ex) {
            throw translate(ex);
        } catch (org.springframework.web.client.ResourceAccessException ex) {
            // POST 调用与 GET 使用相同的依赖不可用错误类别。
            throw new ApiException(503, "Dependency service is unavailable", "INTERNAL_ERROR", "DEPENDENCY_UNAVAILABLE");
        }
    }

    /** 兼容直接领域响应与 ApiResponse 包装；平台成功码固定为 0。 */
    private <T> T unwrap(Object body, Class<T> responseType) {
        if (!(body instanceof Map<?, ?> map) || !map.containsKey("code") || !map.containsKey("data")
                || !map.containsKey("message") || !map.containsKey("timestamp")) {
            return mapper.convertValue(body, responseType);
        }
        int code = ((Number) map.get("code")).intValue();
        if (code != 0) {
            throw new ApiException(code, envelopeText(map, "message", "Dependency request failed"),
                    envelopeText(map, "messageKey", ApiException.defaultKey(code)),
                    envelopeText(map, "errorCode", "DEPENDENCY_ERROR"));
        }
        return mapper.convertValue(map.get("data"), responseType);
    }

    /** 从通配符 Map 中安全读取文本，避免 Java 捕获类型导致泛型编译失败。 */
    private String envelopeText(Map<?, ?> map, String key, String fallback) {
        Object value = map.get(key);
        return value == null ? fallback : String.valueOf(value);
    }

    /** 将下游 HTTP 错误体转换为共享 ApiException；无错误体时使用 HTTP 状态兜底。 */
    private ApiException translate(RestClientResponseException ex) {
        try {
            ApiResponse<?> response = mapper.readValue(ex.getResponseBodyAsString(), ApiResponse.class);
            return new ApiException(response.code(), response.message(), response.messageKey(), response.errorCode());
        } catch (Exception ignored) {
            HttpStatus status = HttpStatus.resolve(ex.getStatusCode().value());
            int code = status == null ? 502 : status.value();
            return new ApiException(code, "Dependency service request failed", ApiException.defaultKey(code),
                    code == 502 ? "DEPENDENCY_ERROR" : "DEPENDENCY_HTTP_" + code);
        }
    }

    /** 解析服务地址，未配置时返回受控 503，避免回退到任意主机。 */
    private String baseUrl(String serviceName) {
        String url = serviceUrls.get(serviceName);
        if (url == null || url.isBlank()) {
            throw new ApiException(503, "Dependency service is not configured",
                    "INTERNAL_ERROR", "DEPENDENCY_NOT_CONFIGURED");
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /** 每次调用重新签发短期令牌，禁止客户端伪造租户、用户和追踪头。 */
    private void contextHeaders(org.springframework.http.HttpHeaders headers) {
        contextHeaders(headers, null);
    }

    /** 组装服务签名和调用上下文，只在调用方显式要求时附加幂等键。 */
    private void contextHeaders(org.springframework.http.HttpHeaders headers, String idempotencyKey) {
        var context = CallContextHolder.current();
        headers.set(ServiceHeaders.SERVICE_TOKEN, codec.issue(properties.getName(), context));
        headers.set(ServiceHeaders.SERVICE_NAME, properties.getName());
        headers.set(ServiceHeaders.TENANT_ID, String.valueOf(context.tenantId()));
        headers.set(ServiceHeaders.USER_ID, String.valueOf(context.userId()));
        headers.set(ServiceHeaders.TRACE_ID, context.traceId() == null ? "" : context.traceId());
        headers.set(ServiceHeaders.ACCEPT_LANGUAGE, context.locale() == null ? "en" : context.locale());
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            headers.set(ServiceHeaders.IDEMPOTENCY_KEY, idempotencyKey);
        }
    }
}
