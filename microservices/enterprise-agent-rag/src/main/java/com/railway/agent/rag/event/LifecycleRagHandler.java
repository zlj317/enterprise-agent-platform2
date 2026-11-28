package com.railway.agent.rag.event;

import com.railway.agent.common.JsonNumbers;
import com.railway.agent.common.event.DomainEventHandler;
import com.railway.agent.common.event.OutboxRepository;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.rag.repository.RagRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Map;

/** RAG 消费文档生命周期请求，只修改知识库域拥有的文档和切片。 */
@Component
public class LifecycleRagHandler implements DomainEventHandler {
    /** RAG 仓库。 */
    private final RagRepository repository;
    /** 完成事件 Outbox。 */
    private final OutboxRepository outbox;

    /** 注入仓库和事件仓库。 */
    public LifecycleRagHandler(RagRepository repository, OutboxRepository outbox) {
        this.repository = repository;
        this.outbox = outbox;
    }

    /** 仅消费生命周期动作请求。 */
    @Override
    public String eventType() {
        return "lifecycle.action.requested.v1";
    }

    /** 仅处理 DOCUMENT；归档采用软删除并更新归档状态。 */
    @Override
    public void handle(DomainEvent event) {
        Map<String, Object> payload = event.payload() == null ? Map.of() : event.payload();
        if (!"DOCUMENT".equals(text(payload.get("resourceType")))) {
            return;
        }
        long archiveDays = number(payload.get("archiveAfterDays"));
        long retentionDays = number(payload.get("retentionDays"));
        long days = archiveDays > 0 ? archiveDays : retentionDays;
        if (days <= 0) {
            days = 1;
        }
        int affected = repository.archiveDocuments(event.tenantId(), LocalDateTime.now().minusDays(days));
        outbox.append(DomainEvent.of("lifecycle.action.completed.v1", text(payload.get("policyId")),
                event.tenantId(), Map.of("policyId", number(payload.get("policyId")),
                        "resourceType", "DOCUMENT", "affectedCount", affected,
                        "action", text(payload.get("action")), "mode", "SOFT_DELETE")));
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
