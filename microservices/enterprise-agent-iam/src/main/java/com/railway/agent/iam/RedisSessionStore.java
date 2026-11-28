package com.railway.agent.iam;

import com.railway.agent.contract.CallContext;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;

/** 生产 Profile 的 Redis 会话；TTL 与会话过期时间保持一致。 */
@Component
@Profile("prod")
public class RedisSessionStore implements SessionStore {
    /** Redis 键前缀，避免与配额和幂等键冲突。 */
    private static final String PREFIX = "iam:session:";
    /** Redis 操作模板。 */
    private final StringRedisTemplate redis;
    /** 上下文 JSON 序列化器。 */
    private final ObjectMapper mapper;

    /** 注入 Redis 和 JSON 依赖。 */
    public RedisSessionStore(StringRedisTemplate redis, ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
    }

    /** 读取并反序列化上下文；损坏值按未认证处理。 */
    @Override
    public CallContext load(String token) {
        try {
            String value = redis.opsForValue().get(PREFIX + token);
            return value == null ? null : mapper.readValue(value, CallContext.class);
        } catch (Exception ex) {
            return null;
        }
    }

    /** 使用会话剩余有效期写入 Redis，至少保留一秒避免边界立即过期。 */
    @Override
    public void save(String token, CallContext context) {
        long seconds = Math.max(1, Duration.between(Instant.now(), context.expiresAt()).getSeconds());
        try {
            redis.opsForValue().set(PREFIX + token, mapper.writeValueAsString(context), Duration.ofSeconds(seconds));
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to persist IAM session", ex);
        }
    }

    /** 删除 Redis 会话，实现服务端注销。 */
    @Override
    public void delete(String token) {
        redis.delete(PREFIX + token);
    }
}
