package com.railway.agent.gateway;

import com.railway.agent.contract.ServiceTokenCodec;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsWebFilter;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/** 网关响应式基础配置。 */
@Configuration
public class GatewayConfiguration {
    /** 创建与业务服务一致的服务身份编码器。 */
    @Bean
    public ServiceTokenCodec serviceTokenCodec(ObjectMapper mapper,
                                               @org.springframework.beans.factory.annotation.Value("${app.service.signing-secret}")
                                               String secret) {
        return new ServiceTokenCodec(mapper, secret, 60);
    }

    /** 开发环境允许跨域，生产环境通过 GATEWAY_ALLOWED_ORIGINS 收紧。 */
    @Bean
    public CorsWebFilter corsWebFilter(
            @org.springframework.beans.factory.annotation.Value("${app.gateway.allowed-origins:*}") String origins) {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(List.of(origins.split(",")));
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setAllowCredentials(false);
        config.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return new CorsWebFilter(source);
    }
}
