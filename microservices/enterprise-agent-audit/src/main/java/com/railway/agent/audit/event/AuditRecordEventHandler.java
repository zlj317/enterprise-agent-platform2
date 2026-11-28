package com.railway.agent.audit.event;

import com.railway.agent.audit.service.AuditSecurityService;
import com.railway.agent.audit.vo.AuditRecordVO;
import com.railway.agent.common.JsonNumbers;
import com.railway.agent.common.event.DomainEventHandler;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.DomainEvent;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** 消费其他域通过 Outbox 提交的审计事件，并写入本租户不可变哈希链。 */
@Component
public class AuditRecordEventHandler implements DomainEventHandler {
    /** 审计与安全领域服务。 */
    private final AuditSecurityService security;

    /** 注入审计服务。 */
    public AuditRecordEventHandler(AuditSecurityService security) {
        this.security = security;
    }

    /** 声明统一审计请求事件类型。 */
    @Override
    public String eventType() {
        return "audit.record.requested.v1";
    }

    /** 校验事件必需字段后恢复调用者身份并追加审计。 */
    @Override
    @SuppressWarnings("unchecked")
    public void handle(DomainEvent event) {
        Map<String, Object> payload = event.payload() == null ? Map.of() : event.payload();
        Object action = payload.get("action");
        Object resourceType = payload.get("resourceType");
        if (action == null || resourceType == null) {
            return;
        }
        long userId = number(payload.get("userId"));
        CallContext context = new CallContext(userId, event.tenantId(), "outbox", "Domain Outbox",
                List.of("SYSTEM"), List.of(), event.traceId(), "zh-CN", null);
        Map<String, Object> detail = payload.get("detail") instanceof Map<?, ?> map
                ? (Map<String, Object>) map : Map.of();
        security.record(context, new AuditRecordVO(String.valueOf(action), String.valueOf(resourceType),
                text(payload.get("resourceId")), detail, text(payload.get("source"))));
    }

    /** 空值安全文本转换。 */
    private String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /** 将事件中的用户 ID 安全转换为 long，并兼容 JSON 十进制字符串。 */
    private long number(Object value) {
        return JsonNumbers.longValue(value);
    }
}
