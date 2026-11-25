package com.railway.agent.common;

import com.railway.agent.security.AuthUser;

/**
 * 为无法直接接收 AuthUser 的代码提供线程级安全上下文，例如异步文档解析和审计工具。
 * 工作线程使用完毕后必须调用 clear()，避免线程池复用导致身份串号。
 */
public final class CurrentUserContext {
    /** 认证信息只属于当前线程，绝不能在请求之间共享。 */
    private static final ThreadLocal<AuthUser> USER = new ThreadLocal<>();

    /** 工具类不允许实例化。 */
    private CurrentUserContext() {
    }

    /** 将已认证用户绑定到当前线程。 */
    public static void set(AuthUser user) {
        USER.set(user);
    }

    /** 返回当前绑定用户；未认证或非后台上下文时返回 null。 */
    public static AuthUser get() {
        return USER.get();
    }

    /** 返回当前用户 ID；未绑定时返回 0，表示系统操作。 */
    public static long userId() {
        AuthUser user = USER.get();
        return user == null ? 0 : user.userId();
    }

    /** 返回当前租户 ID；未绑定时返回 0，表示系统操作。 */
    public static long tenantId() {
        AuthUser user = USER.get();
        return user == null ? 0 : user.tenantId();
    }

    /** 清理线程级状态，防止线程池复用造成身份泄漏。 */
    public static void clear() {
        USER.remove();
    }
}
