package com.railway.agent.scheduler.event;

import com.railway.agent.common.JsonNumbers;
import com.railway.agent.common.event.DomainEventHandler;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.scheduler.repository.SchedulerRepository;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** 将订阅事件写入 Webhook 投递事实；网络发送由独立调度器完成。 */
@Component
public class WebhookEventHandler implements DomainEventHandler {
    /** 允许外发的事件类型白名单。 */
    private static final Set<String> TYPES = Set.of(
            "agent.run.completed.v1", "agent.run.failed.v1", "agent.run.cancelled.v1", "agent.run.blocked.v1",
            "quota.settled.v1", "quota.released.v1", "approval.decided.v1", "approval.expired.v1",
            "workflow.retry.requested.v1", "workflow.compensated.v1",
            "lifecycle.action.requested.v1", "lifecycle.action.completed.v1", "model.usage.v1");
    /** Webhook 与投递事实仓库。 */
    private final SchedulerRepository repository;

    /** 注入调度仓库。 */
    public WebhookEventHandler(SchedulerRepository repository) {
        this.repository = repository;
    }

    /** 主事件类型仅用于日志标识。 */
    @Override
    public String eventType() {
        return "agent.run.completed.v1";
    }

    /** 只外发白名单事件，阻断投递结果递归触发新 Webhook。 */
    @Override
    public boolean supports(String type) {
        return TYPES.contains(type);
    }

    /** 为每个订阅 Webhook 入队；唯一键保证事件重投不会重复通知。 */
    @Override
    public void handle(DomainEvent event) {
        List<Map<String, Object>> webhooks = repository.matchingWebhooks(event.tenantId(), event.eventType());
        for (Map<String, Object> webhook : webhooks) {
            Object retries = webhook.get("retry_count");
            int maxAttempts = Math.max(1, JsonNumbers.intValue(retries, 3));
            repository.enqueueDelivery(number(webhook.get("webhook_id")), event, maxAttempts);
        }
    }

    /** 空值安全地读取 Webhook 主键，并兼容 JSON 十进制字符串。 */
    private long number(Object value) {
        return JsonNumbers.longValue(value);
    }
}
