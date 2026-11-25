package com.railway.agent.common.event;

import com.railway.agent.contract.DomainEvent;

/** 事件传输抽象；演示 Profile 使用进程内总线，生产 Profile 使用 RocketMQ。 */
public interface EventBus {
    /** 发布一个已经写入 Outbox 的事件。 */
    void publish(DomainEvent event);
}
