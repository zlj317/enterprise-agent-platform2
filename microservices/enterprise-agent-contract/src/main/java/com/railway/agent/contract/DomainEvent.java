package com.railway.agent.contract;

import java.time.Instant;
import java.util.Map;

/** 跨服务最终一致事件；eventId 同时作为消费者 Inbox 幂等键。 */
public record DomainEvent(String eventId, String eventType, String aggregateId, long tenantId,
                          String traceId, Instant occurredAt, Map<String, Object> payload) {
    /** 创建带全局事件 ID 和当前追踪标识的事件。 */
    public static DomainEvent of(String type, String aggregateId, long tenantId, Map<String, Object> payload) {
        return new DomainEvent(IdGenerator.nextHex(), type, aggregateId, tenantId,
                CallContextHolder.current().traceId(), Instant.now(), payload);
    }
}
