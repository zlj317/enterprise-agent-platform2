package com.railway.agent.common;

/**
 * 可预期的接口层业务异常。
 * GlobalExceptionHandler 会将数字状态码同时映射到 HTTP 状态和 {code,message,data} 响应结构。
 */
public class ApiException extends RuntimeException {
    /** 与 HTTP 状态码一致的应用错误码。 */
    private final int code;

    /** 与英文原文解耦的稳定消息键。 */
    private final String messageKey;

    /** 供程序和日志使用的稳定错误码。 */
    private final String errorCode;

    /** 创建异常；message 必须对调用方安全，不得包含密钥或堆栈信息。 */
    public ApiException(int code, String message) {
        this(code, message, defaultMessageKey(code), "HTTP_" + code);
    }

    /** 创建携带稳定错误标识的异常，便于前端按当前语言重新映射。 */
    public ApiException(int code, String message, String messageKey, String errorCode) {
        super(message);
        this.code = code;
        this.messageKey = messageKey;
        this.errorCode = errorCode;
    }

    /** 为未显式指定业务键的历史异常生成可预测的 HTTP 类别键。 */
    private static String defaultMessageKey(int code) {
        return switch (code) {
            case 400 -> "BAD_REQUEST";
            case 401 -> "AUTHENTICATION_REQUIRED";
            case 403 -> "PERMISSION_DENIED";
            case 404 -> "RESOURCE_NOT_FOUND";
            case 409 -> "REQUEST_CONFLICT";
            case 429 -> "QUOTA_EXCEEDED";
            default -> "INTERNAL_ERROR";
        };
    }

    /** 400：请求格式错误、状态参数非法或校验失败。 */
    public static ApiException badRequest(String message) {
        return new ApiException(400, message);
    }

    /** 使用明确错误键描述请求错误，避免依赖英文句子识别业务语义。 */
    public static ApiException badRequest(String messageKey, String errorCode) {
        return new ApiException(400, messageKey, messageKey, errorCode);
    }

    /** 401：认证信息缺失、无效或已过期。 */
    public static ApiException unauthorized(String message) {
        return new ApiException(401, message);
    }

    /** 使用明确错误键描述认证失败。 */
    public static ApiException unauthorized(String messageKey, String errorCode) {
        return new ApiException(401, messageKey, messageKey, errorCode);
    }

    /** 403：调用方已认证，但缺少功能权限或资源访问权限。 */
    public static ApiException forbidden(String message) {
        return new ApiException(403, message);
    }

    /** 使用明确错误键描述授权失败。 */
    public static ApiException forbidden(String messageKey, String errorCode) {
        return new ApiException(403, messageKey, messageKey, errorCode);
    }

    /** 404：租户资源不存在或已被软删除。 */
    public static ApiException notFound(String message) {
        return new ApiException(404, message);
    }

    /** 使用明确错误键描述资源缺失。 */
    public static ApiException notFound(String messageKey, String errorCode) {
        return new ApiException(404, messageKey, messageKey, errorCode);
    }

    /** 409：请求与资源当前生命周期状态冲突。 */
    public static ApiException conflict(String message) {
        return new ApiException(409, message);
    }

    /** 429：超出配额、并发、QPS 或限流阈值。 */
    public static ApiException tooMany(String message) {
        return new ApiException(429, message);
    }

    /** 返回供异常处理器和重试决策使用的错误码。 */
    public int getCode() {
        return code;
    }

    /** 返回供前端翻译的稳定消息键。 */
    public String getMessageKey() {
        return messageKey;
    }

    /** 返回供程序识别的稳定错误码。 */
    public String getErrorCode() {
        return errorCode;
    }
}
