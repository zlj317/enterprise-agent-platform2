package com.railway.agent.common;

import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.ServiceHeaders;
import com.railway.agent.contract.ServiceTokenCodec;
import feign.RequestInterceptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Feign 每次调用都重新签发短时令牌，避免缓存过期身份。 */
@Configuration
public class FeignContextConfiguration {
    /** 将当前用户上下文和追踪标识传递给下游服务。 */
    @Bean
    public RequestInterceptor serviceContextInterceptor(ServiceProperties properties,
                                                         ServiceTokenCodec codec) {
        return template -> {
            var context = CallContextHolder.current();
            template.header(ServiceHeaders.SERVICE_NAME, properties.getName());
            template.header(ServiceHeaders.SERVICE_TOKEN, codec.issue(properties.getName(), context));
            template.header(ServiceHeaders.TENANT_ID, String.valueOf(context.tenantId()));
            template.header(ServiceHeaders.USER_ID, String.valueOf(context.userId()));
            template.header(ServiceHeaders.TRACE_ID, context.traceId() == null ? "" : context.traceId());
            template.header(ServiceHeaders.ACCEPT_LANGUAGE, context.locale() == null ? "en" : context.locale());
        };
    }
}
