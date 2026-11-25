package com.railway.agent.common;

import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 对携带 Idempotency-Key 的写操作提供进程内、有效期 24 小时的响应缓存。
 *
 * <p>该实现只适用于单实例演示环境。get/execute/put 整体并非原子操作，并发首次请求可能
 * 同时执行；生产环境应改用 Redis SETNX/分布式锁，或基于数据库唯一约束的预占机制。</p>
 */
@Service
public class IdempotencyService {
    /** 缓存项同时保存响应值和绝对过期时间。 */
    private record Entry(Object value, long expiresAt) {}
    /** Map 的单个操作线程安全，但完整的执行流程不是原子操作。 */
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    /** 命中有效缓存时直接返回，否则执行操作并保存结果。 */
    public <T> T execute(String key, Supplier<T> operation) {
        if (key == null || key.isBlank()) {
            // 仅允许显式选择退出幂等保护的内部调用方省略 key。
            return operation.get();
        }
        long now = System.currentTimeMillis();
        Entry existing = entries.get(key);
        if (existing != null && existing.expiresAt() > now) {
            @SuppressWarnings("unchecked")
            T value = (T) existing.value();
            return value;
        }
        T value = operation.get();
        // 只缓存成功完成的操作；异常会继续抛出且不留下结果。
        entries.put(key, new Entry(value, now + Duration.ofHours(24).toMillis()));
        entries.keySet().removeIf(k -> {
            // 机会式清理过期项，避免单实例基线版本额外引入定时任务。
            Entry entry = entries.get(k);
            return entry != null && entry.expiresAt() <= now;
        });
        return value;
    }
}
