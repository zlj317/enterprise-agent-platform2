package com.railway.agent.contract;

/** 线程级上下文容器；异步任务必须显式捕获并在 finally 中清理。 */
public final class CallContextHolder {
    /** ThreadLocal 避免不同请求线程之间的身份串用。 */
    private static final ThreadLocal<CallContext> CURRENT = new ThreadLocal<>();

    /** 禁止实例化静态容器。 */
    private CallContextHolder() {
    }

    /** 读取当前线程身份；未认证内部请求会由过滤器提前拒绝。 */
    public static CallContext current() {
        CallContext context = CURRENT.get();
        return context == null ? CallContext.system(0, null) : context;
    }

    /** 设置当前线程身份。 */
    public static void set(CallContext context) {
        if (context == null) {
            clear();
        } else {
            CURRENT.set(context);
        }
    }

    /** 线程池复用前清除身份，防止跨租户数据泄漏。 */
    public static void clear() {
        CURRENT.remove();
    }
}
