package com.railway.agent.common.event;

import com.railway.agent.contract.DomainEvent;

/** 领域事件处理器；处理逻辑必须可重入，并由 Inbox 提供持久化幂等。 */
public interface DomainEventHandler {
    /** 返回处理器能够消费的事件类型。 */
    String eventType();

    /** 判断处理器是否消费指定事件；默认仅消费 eventType 的精确匹配。 */
    default boolean supports(String type) {
        return eventType().equals(type);
    }

    /** 在调用方事务中处理事件；失败会触发消息重试。 */
    void handle(DomainEvent event);
}
