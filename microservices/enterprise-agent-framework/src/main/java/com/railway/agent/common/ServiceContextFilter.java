package com.railway.agent.common;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.ServiceHeaders;
import com.railway.agent.contract.ServiceTokenCodec;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Locale;
import java.util.Set;

/** 校验网关或下游服务签名，并在进入控制器前恢复完整调用上下文。 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ServiceContextFilter extends OncePerRequestFilter {
    /** IAM 的公开认证端点不需要用户身份，但仍由网关隔离外部访问。 */
    private static final Set<String> PUBLIC_AUTH_PATHS = Set.of(
            "/api/v1/auth/login", "/api/v1/auth/sso", "/api/v1/auth/oauth/token", "/api/v1/auth/tenants");
    /** 服务身份编码器。 */
    private final ServiceTokenCodec codec;
    /** 当前服务配置。 */
    private final ServiceProperties properties;
    /** JSON 错误序列化器。 */
    private final ObjectMapper mapper;
    /** 本地化错误消息。 */
    private final LocalizedMessages messages;

    /** 注入签名、序列化和本地化依赖。 */
    public ServiceContextFilter(ServiceTokenCodec codec, ServiceProperties properties, ObjectMapper mapper,
                                LocalizedMessages messages) {
        this.codec = codec;
        this.properties = properties;
        this.mapper = mapper;
        this.messages = messages;
    }

    /** 验证服务令牌、来源头和租户头的一致性。 */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI();
        if (path.startsWith("/actuator/") || path.equals("/error") || isPublicAuth(path) || isPublicPreview(path)) {
            chain.doFilter(request, response);
            return;
        }
        try {
            ServiceTokenCodec.Verified verified = codec.verify(request.getHeader(ServiceHeaders.SERVICE_TOKEN));
            String source = request.getHeader(ServiceHeaders.SERVICE_NAME);
            if (source == null || !source.equals(verified.service())) {
                throw ApiException.unauthorized("AUTHENTICATION_REQUIRED", "SERVICE_SOURCE_MISMATCH");
            }
            CallContext context = verified.context();
            String tenant = request.getHeader(ServiceHeaders.TENANT_ID);
            if (tenant != null && !tenant.isBlank() && Long.parseLong(tenant) != context.tenantId()) {
                throw ApiException.unauthorized("AUTHENTICATION_REQUIRED", "TENANT_CONTEXT_MISMATCH");
            }
            CallContextHolder.set(context);
            request.setAttribute("callContext", context);
            response.setHeader(ServiceHeaders.TRACE_ID, context.traceId() == null ? "" : context.traceId());
            chain.doFilter(request, response);
        } catch (ApiException ex) {
            writeError(request, response, ex);
        } finally {
            CallContextHolder.clear();
        }
    }

    /** 仅 RAG 的签名内容入口允许匿名进入，控制器会验证 HMAC、租户和过期时间。 */
    private boolean isPublicPreview(String path) {
        return "enterprise-agent-rag".equals(properties.getName())
                && path.matches("/api/v1/kb/documents/\\d+/content");
    }

    /** 仅 IAM 的四个认证入口允许匿名进入。 */
    private boolean isPublicAuth(String path) {
        return "enterprise-agent-iam".equals(properties.getName()) && PUBLIC_AUTH_PATHS.contains(path);
    }

    /** 输出与其他服务一致的本地化稳定错误。 */
    private void writeError(HttpServletRequest request, HttpServletResponse response, ApiException ex)
            throws IOException {
        Locale locale = Locale.forLanguageTag(request.getHeader(ServiceHeaders.ACCEPT_LANGUAGE));
        response.setStatus(ex.getCode());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Content-Language", locale.getLanguage());
        mapper.writeValue(response.getWriter(), ApiResponse.fail(ex.getCode(),
                messages.resolve(request, ex.getMessageKey(), ex.getMessage()),
                ex.getMessageKey(), ex.getErrorCode()));
    }
}
