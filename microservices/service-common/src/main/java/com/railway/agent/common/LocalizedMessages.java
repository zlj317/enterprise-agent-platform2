package com.railway.agent.common;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Map;

/** 按 Accept-Language 返回稳定消息键的中英文文案。 */
@Component
public class LocalizedMessages {
    /** 英文默认错误文案。 */
    private static final Map<String, String> EN = Map.ofEntries(
            Map.entry("BAD_REQUEST", "Invalid request. Check your input and try again."),
            Map.entry("AUTHENTICATION_REQUIRED", "Authentication is required."),
            Map.entry("PERMISSION_DENIED", "You do not have permission to perform this operation."),
            Map.entry("RESOURCE_NOT_FOUND", "The resource does not exist or has been deleted."),
            Map.entry("REQUEST_CONFLICT", "The request conflicts with the current resource state."),
            Map.entry("QUOTA_EXCEEDED", "The rate limit or quota has been exceeded."),
            Map.entry("VALIDATION_FAILED", "One or more fields are invalid."),
            Map.entry("UPLOAD_TOO_LARGE", "The uploaded file exceeds the allowed size."),
            Map.entry("INTERNAL_ERROR", "The platform encountered an internal error."));
    /** 简体中文错误文案。 */
    private static final Map<String, String> ZH = Map.ofEntries(
            Map.entry("BAD_REQUEST", "请求无效，请检查输入后重试。"),
            Map.entry("AUTHENTICATION_REQUIRED", "需要先登录或提供有效认证信息。"),
            Map.entry("PERMISSION_DENIED", "当前账号无权执行此操作。"),
            Map.entry("RESOURCE_NOT_FOUND", "资源不存在或已被删除。"),
            Map.entry("REQUEST_CONFLICT", "请求与当前资源状态冲突。"),
            Map.entry("QUOTA_EXCEEDED", "请求频率或资源配额已超限。"),
            Map.entry("VALIDATION_FAILED", "一个或多个字段校验失败。"),
            Map.entry("UPLOAD_TOO_LARGE", "上传文件超过允许大小。"),
            Map.entry("INTERNAL_ERROR", "平台内部错误，请稍后重试。"));

    /** 仅中文请求使用中文文案，其余语言统一回退英文。 */
    public String resolve(HttpServletRequest request, String key, String fallback) {
        String header = request.getHeader("Accept-Language");
        Locale locale = header == null ? Locale.ENGLISH : Locale.forLanguageTag(header);
        Map<String, String> bundle = locale.getLanguage().equals("zh") ? ZH : EN;
        return bundle.getOrDefault(key, fallback);
    }
}
