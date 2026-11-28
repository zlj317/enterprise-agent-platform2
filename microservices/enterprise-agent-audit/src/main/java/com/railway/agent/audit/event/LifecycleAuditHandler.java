package com.railway.agent.audit.event;

import com.railway.agent.common.JsonNumbers;
import com.railway.agent.common.event.DomainEventHandler;
import com.railway.agent.common.event.OutboxRepository;
import com.railway.agent.contract.DomainEvent;
import org.springframework.stereotype.Component;

import java.util.Map;

/** 审计域生命周期处理器；审计哈希链不可篡改，因此只回传安全完成结果。 */
@Component
public class LifecycleAuditHandler implements DomainEventHandler {
    /** 完成事件 Outbox。 */
    private final OutboxRepository outbox;

    /** 注入事件仓库。 */
    public LifecycleAuditHandler(OutboxRepository outbox) {
        this.outbox = outbox;
    }

    /** 仅消费生命周期动作请求。 */
    @Override
    public String eventType() {
        return "lifecycle.action.requested.v1";
    }

    /** AUDIT 不执行软删除或物理清除，0 条影响并明确返回不可篡改原因。 */
    @Override
    public void handle(DomainEvent event) {
        Map<String, Object> payload = event.payload() == null ? Map.of() : event.payload();
        if (!"AUDIT".equals(text(payload.get("resourceType")))) {
            return;
        }
        outbox.append(DomainEvent.of("lifecycle.action.completed.v1", text(payload.get("policyId")),
                event.tenantId(), Map.of("policyId", number(payload.get("policyId")),
                        "resourceType", "AUDIT", "affectedCount", 0,
                        "action", text(payload.get("action")), "mode", "IMMUTABLE")));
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
