package com.railway.agent.common.event;

import com.railway.agent.contract.DomainEvent;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.MessageExt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/** RocketMQ 5.5 的 4.x 协议客户端配置，仅在完整生产中间件 Profile 启动。 */
@Configuration
@Profile("prod")
public class RocketMQConfiguration {
    /** 创建每个服务独立的生产者组。 */
    @Bean(initMethod = "start", destroyMethod = "shutdown")
    public DefaultMQProducer domainEventProducer(@Value("${app.rocketmq.namesrv}") String namesrv,
                                                 ServicePropertiesLocator locator) {
        DefaultMQProducer producer = new DefaultMQProducer("agent-producer-" + locator.name());
        producer.setNamesrvAddr(namesrv);
        producer.setRetryTimesWhenSendFailed(3);
        producer.setSendMsgTimeout(3000);
        return producer;
    }

    /** 每个服务使用独立消费组，并通过 Inbox 对至少一次投递去重。 */
    @Bean(initMethod = "start", destroyMethod = "shutdown")
    public DefaultMQPushConsumer domainEventConsumer(@Value("${app.rocketmq.namesrv}") String namesrv,
                                                     ServicePropertiesLocator locator,
                                                     IdempotentEventProcessor processor,
                                                     ObjectMapper mapper) throws Exception {
        DefaultMQPushConsumer consumer = new DefaultMQPushConsumer("agent-consumer-" + locator.name());
        consumer.setNamesrvAddr(namesrv);
        consumer.setInstanceName(locator.name());
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_LAST_OFFSET);
        consumer.setConsumeThreadMin(2);
        consumer.setConsumeThreadMax(8);
        consumer.subscribe(RocketMQEventBus.TOPIC, "*");
        consumer.registerMessageListener((MessageListenerConcurrently) (messages, context) -> {
            for (MessageExt message : messages) {
                try {
                    DomainEvent event = mapper.readValue(message.getBody(), DomainEvent.class);
                    processor.process(event);
                } catch (Exception ex) {
                    // 任意事件失败都延迟重试，Inbox 保证已处理事件不会重复生效。
                    return ConsumeConcurrentlyStatus.RECONSUME_LATER;
                }
            }
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        });
        return consumer;
    }
}
