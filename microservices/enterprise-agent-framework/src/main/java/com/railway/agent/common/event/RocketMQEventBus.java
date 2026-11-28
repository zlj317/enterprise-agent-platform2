package com.railway.agent.common.event;

import com.railway.agent.contract.DomainEvent;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.message.Message;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** 生产 Profile 的 RocketMQ 事件传输实现。 */
@Component
@Profile("prod")
public class RocketMQEventBus implements EventBus {
    /** 所有领域服务共享的事件主题。 */
    public static final String TOPIC = "enterprise-agent-events";
    /** RocketMQ 生产者。 */
    private final DefaultMQProducer producer;
    /** JSON 序列化器。 */
    private final ObjectMapper mapper;

    /** 注入生产者和序列化器。 */
    public RocketMQEventBus(DefaultMQProducer producer, ObjectMapper mapper) {
        this.producer = producer;
        this.mapper = mapper;
    }

    /** 以聚合 ID 为消息键发送事件，便于按业务对象追踪。 */
    @Override
    public void publish(DomainEvent event) {
        try {
            Message message = new Message(TOPIC, event.eventType(),
                    mapper.writeValueAsBytes(event));
            message.setKeys(event.aggregateId());
            producer.send(message, 3000);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to publish domain event", ex);
        }
    }
}
