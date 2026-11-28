package com.railway.agent.iam;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.iam.event.ApprovalTimeoutHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** IAM 审批集成测试；验证超时事件幂等和审批决定的 Outbox 契约。 */
@SpringBootTest(classes = IamServiceApplication.class, webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.application.name=enterprise-agent-iam-test",
                "spring.profiles.active=demo",
                "app.service.peer-urls="
        })
class ApprovalServiceTest {
    /** 审批领域服务。 */
    @Autowired
    private ApprovalService approvalService;
    /** 审批超时事件处理器。 */
    @Autowired
    private ApprovalTimeoutHandler timeoutHandler;
    /** 用于构造审批事实和核对 Outbox 的 JDBC 模板。 */
    @Autowired
    private JdbcTemplate jdbc;
    /** 用于读取 Outbox 中完整领域事件载荷。 */
    @Autowired
    private ObjectMapper mapper;

    /** 每个用例前清理专用审批、节点和事件，避免测试之间相互污染。 */
    @BeforeEach
    void resetApprovals() {
        jdbc.update("DELETE FROM sys_approval_node WHERE approval_id BETWEEN 990001 AND 990099 OR approval_id=5811349164979012829");
        jdbc.update("DELETE FROM sys_approval WHERE approval_id BETWEEN 990001 AND 990099 OR approval_id=5811349164979012829");
        jdbc.update("DELETE FROM ms_outbox_event WHERE aggregate_id BETWEEN '990001' AND '990099' OR aggregate_id='5811349164979012829'");
        CallContextHolder.clear();
    }

    /** 每个用例后清除线程上下文，避免同一测试线程上的其他服务读到管理员身份。 */
    @AfterEach
    void clearContext() {
        CallContextHolder.clear();
    }

    /** 只有已过期审批会转换一次，并发布包含申请人和业务类型的完成事件。 */
    @Test
    void expiresOnlyDueApprovalExactlyOnce() {
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO sys_approval(approval_id,tenant_id,biz_type,biz_ref,applicant_id,target_id,reason,
                    state,priority,expire_time,create_time,update_time,create_by,del_flag)
                VALUES(990001,1001,'TOOL_GRANT','grant-1',4002,'rail.fault.query','测试过期','PENDING','NORMAL',?,
                    CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4002,0)
                """, now.minusMinutes(1));
        jdbc.update("""
                INSERT INTO sys_approval(approval_id,tenant_id,biz_type,biz_ref,applicant_id,target_id,reason,
                    state,priority,expire_time,create_time,update_time,create_by,del_flag)
                VALUES(990002,1001,'TOOL_GRANT','grant-2',4002,'rail.manual.search','尚未到期','PENDING','NORMAL',?,
                    CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4002,0)
                """, now.plusHours(1));
        DomainEvent request = new DomainEvent("approval-timeout-1", "approval.timeout.requested.v1", "990001",
                1001, "iam-test", Instant.now(), Map.of("approvalId", 990001L, "reason", "APPROVAL_EXIRED"));

        timeoutHandler.handle(request);
        timeoutHandler.handle(request);
        assertEquals("EXPIRED", jdbc.queryForObject(
                "SELECT state FROM sys_approval WHERE approval_id=990001", String.class));
        assertNotNull(jdbc.queryForObject(
                "SELECT finish_time FROM sys_approval WHERE approval_id=990001", LocalDateTime.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM ms_outbox_event
                WHERE event_type='approval.expired.v1' AND aggregate_id='990001' AND tenant_id=1001
                """, Long.class));

        // 未来到期时间和跨租户事件都不能改变当前审批状态。
        timeoutHandler.handle(new DomainEvent("approval-timeout-2", "approval.timeout.requested.v1", "990002",
                1001, "iam-test", Instant.now(), Map.of("approvalId", 990002L)));
        timeoutHandler.handle(new DomainEvent("approval-timeout-3", "approval.timeout.requested.v1", "990001",
                1002, "iam-test", Instant.now(), Map.of("approvalId", 990001L)));
        assertEquals("PENDING", jdbc.queryForObject(
                "SELECT state FROM sys_approval WHERE approval_id=990002", String.class));
    }

    /** unsafe 审批 ID 经 Outbox JSON 往返后仍能过期一次，并发布精确 ID 的完成事件。 */
    @Test
    void expiresUnsafeApprovalFromSerializedTimeoutEvent() throws Exception {
        long approvalId = 5_811_349_164_979_012_829L;
        jdbc.update("""
                INSERT INTO sys_approval(approval_id,tenant_id,biz_type,biz_ref,applicant_id,target_id,reason,
                    state,priority,expire_time,create_time,update_time,create_by,del_flag)
                VALUES(?,1001,'TOOL_GRANT','grant-unsafe',4002,'rail.fault.query','安全 Long 超时','PENDING','NORMAL',?,
                    CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4002,0)
                """, approvalId, LocalDateTime.now().minusMinutes(1));
        DomainEvent request = new DomainEvent("approval-timeout-unsafe", "approval.timeout.requested.v1",
                Long.toString(approvalId), 1001, "iam-test", Instant.now(),
                Map.of("approvalId", approvalId, "reason", "APPROVAL_EXIRED"));

        // 生产序列化器会将 unsafe Long 转成字符串，处理器必须按十进制精确恢复。
        DomainEvent restored = mapper.readValue(mapper.writeValueAsString(request), DomainEvent.class);
        assertTrue(restored.payload().get("approvalId") instanceof String);
        timeoutHandler.handle(restored);
        timeoutHandler.handle(restored);

        assertEquals("EXPIRED", jdbc.queryForObject(
                "SELECT state FROM sys_approval WHERE approval_id=?", String.class, approvalId));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM ms_outbox_event
                WHERE event_type='approval.expired.v1' AND aggregate_id=? AND tenant_id=1001
                """, Long.class, Long.toString(approvalId)));
        JsonNode event = mapper.readTree(jdbc.queryForObject("""
                SELECT payload FROM ms_outbox_event
                WHERE event_type='approval.expired.v1' AND aggregate_id=?
                """, String.class, Long.toString(approvalId)));
        assertEquals(Long.toString(approvalId), event.path("payload").path("approvalId").asString());
    }

    /** 审批通过在本地事务中更新节点并发布决定事件，重复决定返回冲突。 */
    @Test
    void publishesApprovalDecisionWithTargetAndApplicant() throws Exception {
        jdbc.update("""
                INSERT INTO sys_approval(approval_id,tenant_id,biz_type,biz_ref,applicant_id,target_id,reason,
                    state,priority,create_time,update_time,create_by,del_flag)
                VALUES(990003,1001,'TOOL_GRANT','grant-3',4002,'rail.fault.query','申请临时权限','PENDING','HIGH',
                    CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4002,0)
                """);
        jdbc.update("""
                INSERT INTO sys_approval_node(node_id,tenant_id,approval_id,seq,approver_id,
                    create_time,update_time,create_by,del_flag)
                VALUES(990003,1001,990003,1,4001,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4001,0)
                """);
        CallContextHolder.set(new CallContext(4001, 1001, "admin", "Admin", List.of("TENANT_ADMIN"),
                List.of("sys:approval:handle"), "iam-decide-test", "zh-CN", null));

        Map<String, Object> decided = approvalService.decide(990003L, "APPROVE", "同意临时授权");
        assertEquals("APPROVED", decided.get("state"));
        assertEquals("APPROVE", jdbc.queryForObject(
                "SELECT action FROM sys_approval_node WHERE approval_id=990003", String.class));
        String payload = jdbc.queryForObject("""
                SELECT payload FROM ms_outbox_event
                WHERE event_type='approval.decided.v1' AND aggregate_id='990003'
                """, String.class);
        JsonNode event = mapper.readTree(payload);
        JsonNode body = event.path("payload");
        assertEquals("TOOL_GRANT", body.path("bizType").asString());
        assertEquals("APPROVED", body.path("state").asString());
        assertEquals("rail.fault.query", body.path("targetId").asString());
        assertEquals(4002L, body.path("applicantId").asLong());
        assertEquals(4001L, body.path("approverId").asLong());
        assertThrows(ApiException.class, () -> approvalService.decide(990003L, "APPROVE", "重复审批"));
    }
}
