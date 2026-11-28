package com.railway.agent.common;

import com.railway.agent.contract.ServiceTokenCodec;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import tools.jackson.databind.ObjectMapper;

/** 业务服务公共运行时配置；网关使用独立的响应式配置。 */
@Configuration
@EnableConfigurationProperties({ServiceProperties.class, ServiceCatalogProperties.class})
@EnableScheduling
public class ServiceRuntimeConfiguration {
    /** 使用统一 JSON 和密钥创建服务身份编码器。 */
    @Bean
    public ServiceTokenCodec serviceTokenCodec(ObjectMapper mapper, ServiceProperties properties) {
        return new ServiceTokenCodec(mapper, properties.getSigningSecret(), properties.getTokenTtlSeconds());
    }

    /** 为线程池和消息监听器提供统一的上下文传播任务装饰器。 */
    @Bean
    public ContextTaskDecorator contextTaskDecorator() {
        return new ContextTaskDecorator();
    }
}
