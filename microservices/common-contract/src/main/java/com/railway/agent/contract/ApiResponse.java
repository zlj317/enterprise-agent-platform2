package com.railway.agent.contract;

import java.time.Instant;

/** 与单体版保持兼容的统一 API 响应，并新增稳定消息键和机器错误码。 */
public record ApiResponse<T>(int code, String message, T data, String traceId, Instant timestamp,
                             String messageKey, String errorCode) {
    /** 成功响应固定使用 SUCCESS 消息键。 */
    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(0, "success", data, CallContextHolder.current().traceId(),
                Instant.now(), "SUCCESS", null);
    }

    /** 成功响应允许调用方提供简短操作说明。 */
    public static <T> ApiResponse<T> ok(String message, T data) {
        return new ApiResponse<>(0, message, data, CallContextHolder.current().traceId(),
                Instant.now(), "SUCCESS", null);
    }

    /** 失败响应保留 HTTP 状态并携带稳定错误契约。 */
    public static ApiResponse<Void> fail(int code, String message, String messageKey, String errorCode) {
        return new ApiResponse<>(code, message, null, CallContextHolder.current().traceId(),
                Instant.now(), messageKey, errorCode);
    }
}
