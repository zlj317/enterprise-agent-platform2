package com.railway.agent.iam.event;

import com.railway.agent.common.JsonNumbers;
import com.railway.agent.common.event.DomainEventHandler;
import com.railway.agent.common.event.OutboxRepository;
import com.railway.agent.contract.DomainEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** IAM 消费调度域的审批超时请求；审批表只由 IAM 独占写入。 */
@Component
public class ApprovalTimeoutHandler implements DomainEventHandler {
    /** 审批数据源。 */
    private final JdbcTemplate jdbc;
    /** 审批状态变更的 Outbox。 */
    private final OutboxRepository outbox;

    /** 注入数据库和事件仓库。 */
    public ApprovalTimeoutHandler(JdbcTemplate jdbc, OutboxRepository outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    /** 仅消费审批超时请求。 */
    @Override
    public String eventType() {
        return "approval.timeout.requested.v1";
    }

    /** 条件更新 PENDING 审批，重复或并发事件不会再次发布完成事件。 */
    @Override
    public void handle(DomainEvent event) {
        Map<String, Object> payload = event.payload() == null ? Map.of() : event.payload();
        long approvalId = number(payload.get("approvalId"));
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT * FROM sys_approval WHERE tenant_id=? AND approval_id=? AND del_flag=0
                """, event.tenantId(), approvalId);
        if (rows.isEmpty()) {
            return;
        }
        Map<String, Object> approval = rows.get(0);
        LocalDateTime now = LocalDateTime.now();
        int updated = jdbc.update("""
                UPDATE sys_approval SET state='EXPIRED',finish_time=?,update_time=?
                WHERE tenant_id=? AND approval_id=? AND state='PENDING' AND del_flag=0
                  AND expire_time IS NOT NULL AND expire_time<=?
                """, now, now, event.tenantId(), approvalId, now);
        if (updated != 1) {
            return;
        }
        outbox.append(DomainEvent.of("approval.expired.v1", String.valueOf(approvalId), event.tenantId(),
                Map.of("approvalId", approvalId, "state", "EXPIRED",
                        "bizType", text(approval.get("biz_type")),
                        "applicantId", number(approval.get("applicant_id")))));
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
