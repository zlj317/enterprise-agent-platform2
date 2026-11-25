package com.railway.agent.security;

import com.railway.agent.common.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

/**
 * 模块化单体 API 的 HTTP 安全边界。
 * 认证由 {@link AuthFilter} 校验无状态 Bearer Token；不采用浏览器会话和 Cookie CSRF。
 */
@Configuration
public class SecurityConfig {
    /** 环境配置提供的逗号分隔前端 Origin 白名单。 */
    private final String allowedOrigins;

    /** 注入 CORS 白名单，不在代码中硬编码开发或生产主机。 */
    public SecurityConfig(@Value("${app.cors.allowed-origins}") String allowedOrigins) {
        this.allowedOrigins = allowedOrigins;
    }

    /** 向认证服务暴露支持算法前缀的密码编码器。 */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new PlatformPasswordEncoder();
    }

    /**
     * 构建有序 Spring Security 过滤器链和公开端点白名单。
     * 未明确列出的所有路由仍要求已认证主体。
     */
    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http, org.springframework.beans.factory.ObjectProvider<AuthFilter> authFilterProvider) throws Exception {
        http.csrf(csrf -> csrf.disable()) // Bearer Token 不是浏览器自动携带的凭据，因此无需 CSRF Cookie。
                .cors(cors -> cors.configurationSource(corsConfigurationSource(allowedOrigins)))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // 预检请求不携带 Bearer Token，必须放行以进入 CORS 处理。
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        // 登录页在认证前需要获取租户列表。
                        .requestMatchers(HttpMethod.GET, "/api/v1/auth/tenants").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/login", "/api/v1/auth/sso", "/api/v1/auth/oauth/token").permitAll()
                        // 下载使用签名 URL；健康检查和接口文档对探针/集成方公开。
                        .requestMatchers("/api/v1/files/**", "/actuator/health", "/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                        .anyRequest().authenticated())
                // 在默认用户名密码过滤器之前解析 Bearer 身份。
                .addFilterBefore(authFilterProvider.getObject(), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    /** 创建所有 API 路径共享的浏览器 CORS 策略。 */
    @Bean
    public CorsConfigurationSource corsConfigurationSource(String origins) {
        CorsConfiguration config = new CorsConfiguration();
        // 按部署环境拆分 Origin，并去除配置值中的空格。
        config.setAllowedOrigins(Arrays.stream(origins.split(",")).map(String::trim).toList());
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        // 允许浏览器读取 Bearer 响应和建议的附件文件名。
        config.setExposedHeaders(List.of("Authorization", "Content-Disposition"));
        config.setAllowCredentials(true);
        // 缓存成功的预检结果一小时，降低跨域请求开销。
        config.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }
}
