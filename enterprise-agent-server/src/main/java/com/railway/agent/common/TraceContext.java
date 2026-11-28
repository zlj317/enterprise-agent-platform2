package com.railway.agent.common;

import java.util.UUID;

/** 线程级追踪 ID，用于串联 API 响应、审计记录和工具调用日志。 */
public final class TraceContext {
    /** 每个线程首次访问时懒生成一个去掉连字符的 UUID。 */
    private static final ThreadLocal<String> TRACE = ThreadLocal.withInitial(() -> UUID.randomUUID().toString().replace("-", ""));

    /** 工具类不允许实例化。 */
    private TraceContext() {
    }

    /** 返回当前 traceId，首次访问时自动创建。 */
    public static String current() {
        return TRACE.get();
    }

    /** 替换 traceId；传入空值时生成新的追踪标识。 */
    public static void set(String traceId) {
        TRACE.set(traceId == null || traceId.isBlank() ? UUID.randomUUID().toString().replace("-", "") : traceId);
    }

    /** 请求或工作线程结束时清理 ID，确保线程池复用时从干净状态开始。 */
    public static void clear() {
        TRACE.remove();
    }
}
