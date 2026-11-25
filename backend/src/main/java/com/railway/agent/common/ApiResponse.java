package com.railway.agent.common;

import java.time.Instant;

/**
 * 所有 HTTP 控制器统一使用的 API 响应封装。
 * @param code 成功为 0，非 0 表示应用层失败。
 * @param message 面向调用方的本地化结果说明。
 * @param data 响应数据，失败时通常为 null。
 * @param traceId 用于日志关联和问题排查的追踪标识。
 * @param timestamp 服务端生成响应的时间。
 * @param messageKey 供前端跨语言稳定映射的消息键，成功响应可为空。
 * @param errorCode 供日志和程序分支使用的稳定错误码，成功响应可为空。
 */
public record ApiResponse<T>(int code, String message, T data, String traceId, Instant timestamp,
                             String messageKey, String errorCode) {
    /** 保留旧五字段构造签名，避免既有调用方在升级时发生源码不兼容。 */
    public ApiResponse(int code, String message, T data, String traceId, Instant timestamp) {
        this(code, message, data, traceId, timestamp, null, null);
    }

    /** 使用当前请求或工作线程的 traceId 创建成功响应。 */
    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(0, "success", data, TraceContext.current(), Instant.now(), "SUCCESS", null);
    }

    /** 创建带自定义说明信息的成功响应。 */
    public static <T> ApiResponse<T> ok(String message, T data) {
        return new ApiResponse<>(0, message, data, TraceContext.current(), Instant.now(), "SUCCESS", null);
    }

    /** 创建失败响应；异常处理器会同时设置对应的 HTTP 状态码。 */
    public static ApiResponse<Void> fail(int code, String message) {
        return fail(code, message, "HTTP_" + code, "HTTP_" + code);
    }

    /** 创建带稳定错误标识的失败响应，前端无需依赖英文原文。 */
    public static ApiResponse<Void> fail(int code, String message, String messageKey, String errorCode) {
        return new ApiResponse<>(code, message, null, TraceContext.current(), Instant.now(), messageKey, errorCode);
    }
}
