package com.railway.agent.scheduler.event;

import com.railway.agent.common.JsonNumbers;
import com.railway.agent.common.event.DomainEventHandler;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.scheduler.repository.SchedulerRepository;
import org.springframework.stereotype.Component;

import java.util.Map;

/** 接收资源所属域的生命周期完成回执，更新策略影响条数和聚合指标。 */
@Component
public class LifecycleCompletionHandler implements DomainEventHandler {
    /** 调度仓库。 */
    private final SchedulerRepository repository;

    /** 注入调度仓库。 */
    public LifecycleCompletionHandler(SchedulerRepository repository) {
        this.repository = repository;
    }

    /** 仅消费生命周期完成事件。 */
    @Override
    public String eventType() {
        return "lifecycle.action.completed.v1";
    }

    /** 累加真实影响条数；0 条也表示领域已经安全完成本次请求。 */
    @Override
    public void handle(DomainEvent event) {
        Map<String, Object> payload = event.payload() == null ? Map.of() : event.payload();
        repository.recordLifecycleCompletion(event.tenantId(), number(payload.get("policyId")),
                text(payload.get("resourceType")), number(payload.get("affectedCount")),
                java.time.LocalDateTime.now());
    }

    /** 空值安全地读取整数，并兼容安全 Long 序列化产生的字符串。 */
    private long number(Object value) {
        return JsonNumbers.longValue(value);
    }

    /** 空值安全地读取文本。 */
    private String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
