package com.railway.agent.contract;

/** 跨服务稳定错误契约；客户端应优先使用 messageKey/errorCode，而非本地化 message。 */
public class ApiException extends RuntimeException {
    /** HTTP 兼容状态码。 */
    private final int code;
    /** 稳定消息键，供前端语言包映射。 */
    private final String messageKey;
    /** 稳定机器错误码，供日志和自动化测试使用。 */
    private final String errorCode;

    /** 创建默认 HTTP 类别错误。 */
    public ApiException(int code, String message) {
        this(code, message, defaultKey(code), "HTTP_" + code);
    }

    /** 创建同时携带稳定消息键和机器码的领域错误。 */
    public ApiException(int code, String message, String messageKey, String errorCode) {
        super(message);
        this.code = code;
        this.messageKey = messageKey;
        this.errorCode = errorCode;
    }

    /** 返回兼容前端的数值状态码。 */
    public int getCode() {
        return code;
    }

    /** 返回稳定消息键。 */
    public String getMessageKey() {
        return messageKey;
    }

    /** 返回稳定机器错误码。 */
    public String getErrorCode() {
        return errorCode;
    }

    /** 将 HTTP 状态映射为共享错误类别。 */
    public static String defaultKey(int code) {
        return switch (code) {
            case 400 -> "BAD_REQUEST";
            case 401 -> "AUTHENTICATION_REQUIRED";
            case 403 -> "PERMISSION_DENIED";
            case 404 -> "RESOURCE_NOT_FOUND";
            case 409 -> "REQUEST_CONFLICT";
            case 422 -> "VALIDATION_FAILED";
            case 429 -> "QUOTA_EXCEEDED";
            default -> "INTERNAL_ERROR";
        };
    }

    /** 构造请求参数错误。 */
    public static ApiException badRequest(String message) {
        return new ApiException(400, message);
    }

    /** 构造未认证错误。 */
    public static ApiException unauthorized(String key, String errorCode) {
        return new ApiException(401, key, key, errorCode);
    }

    /** 构造权限不足错误。 */
    public static ApiException forbidden(String message) {
        return new ApiException(403, message);
    }

    /** 构造资源不存在错误。 */
    public static ApiException notFound(String message) {
        return new ApiException(404, message);
    }

    /** 构造幂等或状态冲突错误。 */
    public static ApiException conflict(String message) {
        return new ApiException(409, message);
    }

    /** 构造配额或限流错误。 */
    public static ApiException quota(String message) {
        return new ApiException(429, message);
    }
}
