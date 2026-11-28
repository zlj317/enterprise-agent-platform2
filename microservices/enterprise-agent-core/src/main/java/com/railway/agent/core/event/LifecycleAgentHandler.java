package com.railway.agent.core.event;

import com.railway.agent.common.JsonNumbers;
import com.railway.agent.common.event.DomainEventHandler;
import com.railway.agent.common.event.OutboxRepository;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.core.repository.LifecycleRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Set;

/** Agent Core 消费生命周期请求，只处理会话、步骤和记忆三种本域资源。 */
@Component
public class LifecycleAgentHandler implements DomainEventHandler {
    /** Agent 域生命周期仓库。 */
    private static final Set<String> RESOURCE_TYPES = Set.of("SESSION", "STEP", "MEMORY");
    /** 本域数据访问。 */
    private final LifecycleRepository repository;
    /** 完成事件 Outbox。 */
    private final OutboxRepository outbox;

    /** 注入仓库和事件仓库。 */
    public LifecycleAgentHandler(LifecycleRepository repository, OutboxRepository outbox) {
        this.repository = repository;
        this.outbox = outbox;
    }

    /** 仅消费生命周期动作请求。 */
    @Override
    public String eventType() {
        return "lifecycle.action.requested.v1";
    }

    /** 非本域资源直接忽略，避免多个领域重复回传完成计数。 */
    @Override
    public void handle(DomainEvent event) {
        Map<String, Object> payload = event.payload() == null ? Map.of() : event.payload();
        String resourceType = text(payload.get("resourceType"));
        if (!RESOURCE_TYPES.contains(resourceType)) {
            return;
        }
        String action = text(payload.get("action"));
        long archiveDays = number(payload.get("archiveAfterDays"));
        long retentionDays = number(payload.get("retentionDays"));
        long days = "ARCHIVE".equals(action) && archiveDays > 0 ? archiveDays : retentionDays;
        if (days <= 0) {
            days = 1;
        }
        LocalDateTime cutoff = LocalDateTime.now().minusDays(days);
        int affected = switch (resourceType) {
            case "SESSION" -> repository.archiveSessions(event.tenantId(), cutoff);
            case "STEP" -> repository.archiveSteps(event.tenantId(), cutoff);
            case "MEMORY" -> repository.purgeMemories(event.tenantId(), cutoff);
            default -> 0;
        };
        outbox.append(DomainEvent.of("lifecycle.action.completed.v1", text(payload.get("policyId")),
                event.tenantId(), Map.of("policyId", number(payload.get("policyId")),
                        "resourceType", resourceType, "affectedCount", affected,
                        "action", action, "mode", "SOFT_DELETE")));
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
