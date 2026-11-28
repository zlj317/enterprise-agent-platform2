package com.railway.agent.scheduler.event;

import com.railway.agent.common.JsonNumbers;
import com.railway.agent.common.event.DomainEventHandler;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.scheduler.repository.SchedulerRepository;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.Set;

/** 将运行、配额和审批事件幂等投影为调度域看板指标。 */
@Component
public class DashboardProjectionHandler implements DomainEventHandler {
    /** 处理器支持的全部事件类型。 */
    private static final Set<String> TYPES = Set.of(
            "agent.run.completed.v1", "agent.run.failed.v1", "agent.run.cancelled.v1", "agent.run.blocked.v1",
            "quota.settled.v1", "quota.released.v1", "approval.decided.v1", "approval.expired.v1",
            "model.usage.v1");
    /** 聚合读模型仓库。 */
    private final SchedulerRepository repository;

    /** 注入聚合仓库。 */
    public DashboardProjectionHandler(SchedulerRepository repository) {
        this.repository = repository;
    }

    /** 主事件类型仅用于日志标识，实际匹配由 supports 完成。 */
    @Override
    public String eventType() {
        return "agent.run.completed.v1";
    }

    /** 精确匹配支持集合，避免消费未知事件。 */
    @Override
    public boolean supports(String type) {
        return TYPES.contains(type);
    }

    /** 根据事件类别更新对应指标；Inbox 保证同一事件不会重复累加。 */
    @Override
    public void handle(DomainEvent event) {
        LocalDate date = eventDate(event);
        Map<String, Object> payload = event.payload() == null ? Map.of() : event.payload();
        if (event.eventType().startsWith("agent.run.")) {
            boolean success = "agent.run.completed.v1".equals(event.eventType())
                    && "SUCCESS".equals(text(payload.get("state")));
            repository.upsertMetric(event.tenantId(), date, "AGENT_RUN", text(payload.get("appId")),
                    1, success ? 1 : 0, success ? 0 : 1, 0, 0, 0, LocalDateTime.now());
            return;
        }
        if ("quota.settled.v1".equals(event.eventType()) || "model.usage.v1".equals(event.eventType())) {
            repository.upsertMetric(event.tenantId(), date, "TOKEN_USAGE", text(payload.get("appId")),
                    0, 0, 0, 0, number(payload.get("totalTokens")), decimal(payload.get("costAmount")),
                    LocalDateTime.now());
            return;
        }
        if (event.eventType().startsWith("approval.")) {
            repository.upsertMetric(event.tenantId(), date, "APPROVAL", text(payload.get("state")),
                    1, 0, 0, 1, 0, 0, LocalDateTime.now());
        }
    }

    /** 优先使用事件发生时间，缺失时回退当前日期。 */
    private LocalDate eventDate(DomainEvent event) {
        Instant occurredAt = event.occurredAt() == null ? Instant.now() : event.occurredAt();
        return occurredAt.atZone(ZoneId.systemDefault()).toLocalDate();
    }

    /** 空值安全地读取整数，并兼容安全 Long 序列化产生的字符串。 */
    private long number(Object value) {
        return JsonNumbers.longValue(value);
    }

    /** 空值安全地读取成本，并兼容外部事件中的十进制文本。 */
    private double decimal(Object value) {
        return JsonNumbers.doubleValue(value);
    }

    /** 空值安全地读取文本。 */
    private String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
