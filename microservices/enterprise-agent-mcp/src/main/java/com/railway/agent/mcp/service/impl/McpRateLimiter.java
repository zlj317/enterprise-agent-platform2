package com.railway.agent.mcp.service.impl;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** 工具级令牌桶近似实现；生产使用 Redis 秒窗口，演示使用进程内回退。 */
@Component
public class McpRateLimiter {
    /** Redis 模板；演示模式不会发起网络连接。 */
    private final StringRedisTemplate redis;
    /** 是否启用真实 MCP 模式；demo 始终使用本地窗口。 */
    private final boolean liveMode;
    /** 本地回退窗口，键包含租户、工具和秒。 */
    private final Map<String, AtomicInteger> localWindows = new ConcurrentHashMap<>();

    /** 注入 Redis 和运行模式。 */
    public McpRateLimiter(StringRedisTemplate redis, @Value("${app.mcp.mode:demo}") String mode) {
        this.redis = redis;
        this.liveMode = "live".equalsIgnoreCase(mode);
    }

    /** 判断当前秒窗口是否仍允许一次调用。 */
    public boolean tryAcquire(long tenantId, String toolCode, int limit) {
        // 限制最低每秒一次，避免配置零值导致所有工具永久不可用。
        int safeLimit = Math.max(1, limit);
        // 演示环境不依赖外部 Redis，直接使用本地计数。
        if (!liveMode) {
            return local(toolKey(tenantId, toolCode)).incrementAndGet() <= safeLimit;
        }
        String key = toolKey(tenantId, toolCode);
        try {
            // Redis INCR 保证多实例共享同一秒窗口计数。
            Long count = redis.opsForValue().increment(key);
            // 只有首次创建窗口的请求设置 TTL，后续请求不延长窗口。
            if (count != null && count == 1L) {
                redis.expire(key, java.time.Duration.ofSeconds(2));
            }
            return count != null && count <= safeLimit;
        } catch (org.springframework.dao.DataAccessException ex) {
            // Redis 短暂故障时回退本地限流，优先保证治理不缺失；生产告警由健康检查承担。
            return local(key).incrementAndGet() <= safeLimit;
        }
    }

    /** 生成稳定且不会包含用户输入的二段式窗口键。 */
    private String toolKey(long tenantId, String toolCode) {
        return "mcp:rate:" + tenantId + ":" + toolCode + ":" + Instant.now().getEpochSecond();
    }

    /** 获取本地原子窗口，并在窗口表过大时清理旧计数。 */
    private AtomicInteger local(String key) {
        // 本地表只用于演示或 Redis 回退，限制规模避免长期运行内存增长。
        if (localWindows.size() > 10000) {
            localWindows.clear();
        }
        return localWindows.computeIfAbsent(key, ignored -> new AtomicInteger());
    }
}
