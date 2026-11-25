package com.railway.agent.iam;

import com.railway.agent.common.AccessControl;
import com.railway.agent.common.event.OutboxRepository;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.contract.IdGenerator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** 审批聚合服务；审批状态由 IAM 独占，工具授权通过事件交由 MCP 物化。 */
@Service
public class ApprovalService {
    /** 审批及节点数据源。 */
    private final JdbcTemplate jdbc;
    /** 与审批决定原子写入的 Outbox。 */
    private final OutboxRepository outbox;

    /** 注入数据库和事件仓库。 */
    public ApprovalService(JdbcTemplate jdbc, OutboxRepository outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    /** 创建审批和首个顺序节点，申请人始终取自认证上下文。 */
    @Transactional
    public Map<String, Object> create(String bizType, String bizRef, String targetId,
                                      String reason, String priority, LocalDateTime expireTime) {
        CallContext context = CallContextHolder.current();
        AccessControl.requireTenant(context);
        AccessControl.require(context, "approval:view");
        if (bizType == null || bizType.isBlank() || targetId == null || targetId.isBlank()) {
            throw new ApiException(400, "bizType and targetId are required", "BAD_REQUEST", "VALIDATION_FAILED");
        }
        long approvalId = IdGenerator.next();
        long approverId = defaultApprover(context);
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO sys_approval(approval_id,tenant_id,biz_type,biz_ref,applicant_id,target_id,reason,
                state,priority,expire_time,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?,?,?,?,'PENDING',?,?,?,?,?,0)
                """, approvalId, context.tenantId(), bizType, bizRef, context.userId(), targetId, reason,
                priority == null ? "NORMAL" : priority, expireTime, now, now, context.userId());
        jdbc.update("""
                INSERT INTO sys_approval_node(node_id,tenant_id,approval_id,seq,approver_id,
                create_time,update_time,create_by,del_flag) VALUES(?,?,?,1,?,?,?,?,0)
                """, IdGenerator.next(), context.tenantId(), approvalId, approverId, now, now, context.userId());
        return jdbc.queryForMap("SELECT * FROM sys_approval WHERE approval_id=? AND tenant_id=?",
                approvalId, context.tenantId());
    }

    /** 处理审批决定；通过工具授权申请时只发布事件，不跨域写 sys_tool_grant。 */
    @Transactional
    public Map<String, Object> decide(long approvalId, String action, String comment) {
        CallContext context = CallContextHolder.current();
        AccessControl.requireTenant(context);
        AccessControl.require(context, "sys:approval:handle");
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT * FROM sys_approval WHERE approval_id=? AND tenant_id=? AND del_flag=0
                """, approvalId, context.tenantId());
        if (rows.isEmpty()) {
            throw ApiException.notFound("Approval not found");
        }
        Map<String, Object> approval = rows.get(0);
        if (!"PENDING".equals(approval.get("state"))) {
            throw ApiException.conflict("Approval has already been processed");
        }
        if (!"APPROVE".equalsIgnoreCase(action) && !"REJECT".equalsIgnoreCase(action)) {
            throw new ApiException(400, "Action must be APPROVE or REJECT", "BAD_REQUEST", "VALIDATION_FAILED");
        }
        String normalizedAction = action.toUpperCase(Locale.ROOT);
        String state = "APPROVE".equals(normalizedAction) ? "APPROVED" : "REJECTED";
        LocalDateTime now = LocalDateTime.now();
        int updated = jdbc.update("""
                UPDATE sys_approval SET state=?,finish_time=?,update_time=?
                WHERE approval_id=? AND tenant_id=? AND state='PENDING'
                """, state, now, now, approvalId, context.tenantId());
        if (updated != 1) {
            throw ApiException.conflict("Approval has already been processed");
        }
        jdbc.update("""
                UPDATE sys_approval_node SET action=?,comment=?,action_time=?,update_time=?
                WHERE approval_id=? AND tenant_id=? AND action IS NULL
                """, normalizedAction, comment, now, now, approvalId, context.tenantId());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("approvalId", approvalId);
        payload.put("action", normalizedAction);
        payload.put("state", state);
        payload.put("comment", comment == null ? "" : comment);
        payload.put("bizType", approval.get("biz_type"));
        payload.put("bizRef", approval.get("biz_ref"));
        payload.put("applicantId", ((Number) approval.get("applicant_id")).longValue());
        payload.put("targetId", approval.get("target_id"));
        payload.put("approverId", context.userId());
        outbox.append(new DomainEvent(UUID.randomUUID().toString().replace("-", ""),
                "approval.decided.v1", String.valueOf(approvalId), context.tenantId(),
                context.traceId(), now.toInstant(java.time.ZoneOffset.UTC), payload));
        return jdbc.queryForMap("SELECT * FROM sys_approval WHERE approval_id=? AND tenant_id=?",
                approvalId, context.tenantId());
    }

    /** 优先选择租户管理员作为审批人；没有管理员时回退申请人，仅用于演示数据。 */
    private long defaultApprover(CallContext context) {
        List<Long> approvers = jdbc.queryForList("""
                SELECT u.user_id FROM sys_user u JOIN sys_user_role ur ON u.user_id=ur.user_id
                JOIN sys_role r ON ur.role_id=r.role_id
                WHERE u.tenant_id=? AND u.del_flag=0 AND u.status=1 AND ur.del_flag=0
                AND r.role_code IN ('TENANT_ADMIN','SUPER_ADMIN')
                ORDER BY CASE WHEN r.role_code='SUPER_ADMIN' THEN 0 ELSE 1 END,u.user_id LIMIT 1
                """, Long.class, context.tenantId());
        return approvers.isEmpty() ? context.userId() : approvers.get(0);
    }
}
