package com.railway.agent.common;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Snowflake 风格分布式 ID：时间戳 + 10 位 worker + 12 位序列号。
 * 集群部署时每个应用实例的 INSTANCE_ID 必须唯一。
 */
public final class SnowflakeId {
    /** 自定义纪元（2024-01-01 UTC），使时间戳落在更小的正数区间。 */
    private static final long EPOCH = 1704067200000L;
    /** 预留给 worker/实例标识的位数。 */
    private static final long WORKER_BITS = 10L;
    /** 预留给单毫秒内序列号的位数。 */
    private static final long SEQUENCE_BITS = 12L;
    /** 单毫秒最多可生成 4096 个 ID。 */
    private static final long MAX_SEQUENCE = (1L << SEQUENCE_BITS) - 1;
    /** 原子序列计数器；next() 同时通过 synchronized 协调时间戳变化。 */
    private static final AtomicLong SEQUENCE = new AtomicLong(0);
    /** 上次生成 ID 的毫秒时间，用于防止轻微时钟回拨造成重复。 */
    private static volatile long lastTimestamp = -1L;
    /** worker ID 限制为 10 位，避免异常环境值破坏位布局。 */
    private static final long WORKER_ID = Long.parseLong(System.getenv().getOrDefault("INSTANCE_ID", "1")) & ((1L << WORKER_BITS) - 1);

    /** 工具类不允许实例化。 */
    private SnowflakeId() {
    }

    /** 生成进程内下一个唯一 ID，并容忍毫秒级时钟回拨。 */
    public static synchronized long next() {
        long timestamp = Instant.now().toEpochMilli();
        if (timestamp < lastTimestamp) {
            // 时钟回拨时沿用上一时间戳，避免生成比上次更旧的 ID。
            timestamp = lastTimestamp;
        }
        if (timestamp == lastTimestamp) {
            long seq = SEQUENCE.incrementAndGet();
            if (seq > MAX_SEQUENCE) {
                // 序列号耗尽后等待真实时间进入下一毫秒。
                timestamp = nextMillis();
                SEQUENCE.set(0);
            }
        } else {
            SEQUENCE.set(0);
        }
        lastTimestamp = timestamp;
        // 位布局：[相对时间戳][worker ID][序列号]。
        return ((timestamp - EPOCH) << (WORKER_BITS + SEQUENCE_BITS)) | (WORKER_ID << SEQUENCE_BITS) | SEQUENCE.get();
    }

    /** 自旋等待系统时钟超过上次生成 ID 的时间戳。 */
    private static long nextMillis() {
        long timestamp = Instant.now().toEpochMilli();
        while (timestamp <= lastTimestamp) {
            timestamp = Instant.now().toEpochMilli();
        }
        return timestamp;
    }
}
