package com.railway.agent.iam;

import com.railway.agent.contract.CallContext;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 演示 Profile 的进程内会话；仅用于单实例本地开发，不能用于生产。 */
@Component
@Profile("demo")
public class InMemorySessionStore implements SessionStore {
    /** Token 到上下文的映射；并发注销和登录由 ConcurrentHashMap 保证可见性。 */
    private final Map<String, CallContext> sessions = new ConcurrentHashMap<>();

    /** 读取时主动清理过期会话，避免 Map 无限增长。 */
    @Override
    public CallContext load(String token) {
        CallContext context = sessions.get(token);
        if (context != null && (context.expiresAt() == null || context.expiresAt().isBefore(Instant.now()))) {
            sessions.remove(token, context);
            return null;
        }
        return context;
    }

    /** 保存登录或 SSO 签发的上下文。 */
    @Override
    public void save(String token, CallContext context) {
        sessions.put(token, context);
    }

    /** 删除指定 Token，重复注销保持幂等。 */
    @Override
    public void delete(String token) {
        sessions.remove(token);
    }
}
