package com.railway.agent.common;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.MessageSource;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.LocaleResolver;

import java.util.Locale;

/** 在认证过滤器和 MVC 异常处理器之间复用同一套语言解析规则。 */
@Component
public class LocalizedMessageService {
    /** Spring 资源包消息源。 */
    private final MessageSource messageSource;

    /** Accept-Language 协商器，确保过滤器阶段与控制器阶段结果一致。 */
    private final LocaleResolver localeResolver;

    /** 注入语言解析依赖。 */
    public LocalizedMessageService(MessageSource messageSource, LocaleResolver localeResolver) {
        this.messageSource = messageSource;
        this.localeResolver = localeResolver;
    }

    /** 解析稳定错误键；资源缺失时返回不含内部细节的调用方兜底文本。 */
    public String resolve(HttpServletRequest request, String messageKey, String fallback) {
        Locale locale = localeResolver.resolveLocale(request);
        return messageSource.getMessage("error." + messageKey, null, fallback, locale);
    }
}
