package com.railway.agent.common.event;

import com.railway.agent.contract.DomainEvent;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 轮询 Outbox 并投递事件；生产与演示模式共用可靠重试语义。 */
@Component
public class OutboxRelay {
    /** Outbox 仓库。 */
    private final OutboxRepository outbox;
    /** 当前 Profile 的事件总线。 */
    private final EventBus bus;

    /** 注入仓库和传输实现。 */
    public OutboxRelay(OutboxRepository outbox, EventBus bus) {
        this.outbox = outbox;
        this.bus = bus;
    }

    /** 每秒处理一小批事件，失败后由下一轮继续重试。 */
    @Scheduled(fixedDelay = 1000)
    public void relay() {
        for (DomainEvent event : outbox.pending()) {
            try {
                bus.publish(event);
                outbox.markPublished(event.eventId());
            } catch (Exception ex) {
                outbox.markFailed(event.eventId(), ex.getMessage());
            }
        }
    }
}
