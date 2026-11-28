package com.railway.agent.audit;

import com.railway.agent.audit.service.AuditSecurityService;
import com.railway.agent.audit.vo.AuditRecordVO;
import com.railway.agent.audit.vo.RiskRuleTestVO;
import com.railway.agent.common.event.IdempotentEventProcessor;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.contract.PageResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 统一审计 Outbox 事件测试；验证 Inbox 幂等和租户审计哈希链。 */
@SpringBootTest(classes = AuditSecurityApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.application.name=enterprise-agent-audit-event-test",
                "spring.profiles.active=demo",
                "app.service.peer-urls="
        })
class AuditRecordEventHandlerTest {
    /** 事件处理器，负责 Inbox 去重。 */
    @Autowired
    private IdempotentEventProcessor processor;
    /** 审计领域服务，用于复核哈希链。 */
    @Autowired
    private AuditSecurityService security;
    /** 测试数据库。 */
    @Autowired
    private JdbcTemplate jdbc;
    /** 具备审计查询权限的测试用户。 */
    private final CallContext context = new CallContext(4001, 1001, "audit-tester", "Audit Tester",
            List.of("USER"), List.of("audit:log:query"), "audit-event-test", "zh-CN", null);

    /** 清理测试审计、灾备计划和 Inbox 事实，避免用例间共享幂等状态。 */
    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM agt_audit_log WHERE resource_id IN " +
                "('compat-audit-resource','compat-page-1','compat-page-2','990001')");
        jdbc.update("DELETE FROM sys_dr_plan WHERE plan_id=990001");
        jdbc.update("DELETE FROM ms_request_dedup WHERE request_key LIKE '4001:governance-%'");
        jdbc.update("DELETE FROM ms_inbox_event WHERE event_id IN " +
                "('audit-compat-valid','audit-compat-invalid')");
        CallContextHolder.set(context);
    }

    /** 每个用例后清除线程上下文，避免幂等服务继承其他测试身份。 */
    @AfterEach
    void clearContext() {
        CallContextHolder.clear();
    }

    /** 合法 Outbox 事件只追加一次审计，并保持整条哈希链可验证。 */
    @Test
    void recordsOutboxAuditExactlyOnce() {
        DomainEvent event = new DomainEvent("audit-compat-valid", "audit.record.requested.v1",
                "compat-audit-resource", 1001, "audit-event-test", Instant.now(),
                Map.of("action", "APP_PUBLISH", "resourceType", "APP", "resourceId", "compat-audit-resource",
                        "detail", Map.of("version", 1), "source", "enterprise-agent-core", "userId", "5811349164979012829"));
        assertTrue(processor.process(event));
        assertFalse(processor.process(event));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agt_audit_log " +
                "WHERE tenant_id=1001 AND resource_id='compat-audit-resource'", Long.class));
        assertEquals("APP_PUBLISH", jdbc.queryForObject("SELECT action FROM agt_audit_LOG " +
                "WHERE resource_id='compat-audit-resource'", String.class));
        // 字符串形式的 Snowflake 用户 ID 必须原样写入审计链，不能退化为零。
        assertEquals(5_811_349_164_979_012_829L, jdbc.queryForObject("SELECT user_id FROM agt_audit_LOG " +
                "WHERE resource_id='compat-audit-resource'", Long.class));
        Map<String, Object> verification = security.verify(context);
        assertEquals(true, verification.get("valid"));
        assertTrue(((Number) verification.get("checked")).intValue() >= 1);
    }

    /** 缺少动作或资源类型的事件被忽略，不产生无意义审计记录。 */
    @Test
    void ignoresIncompleteAuditRequests() {
        DomainEvent event = new DomainEvent("audit-compat-invalid", "audit.record.requested.v1",
                "compat-audit-resource", 1001, "audit-event-test", Instant.now(), Map.of("source", "enterprise-agent-core"));
        assertTrue(processor.process(event));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agt_audit_LOG " +
                "WHERE tenant_id=1001 AND resource_id='compat-audit-resource'", Long.class));
    }

    /** 治理审计分页保持 snake_case 字段，并按租户和过滤条件隔离。 */
    @Test
    void returnsCompatibleAuditProjectionWithTenantScope() {
        CallContext auditor = authorized("audit:log:query");
        security.record(auditor, new AuditRecordVO("GOVERNANCE_TEST", "GOVERNANCE_TEST",
                "compat-page-1", Map.of("version", 1), "web"));
        security.record(auditor, new AuditRecordVO("GOVERNANCE_TEST", "GOVERNANCE_TEST",
                "compat-page-2", Map.of("version", 2), "web"));

        PageResult<Map<String, Object>> page = security.compatibleAuditPage(auditor,
                "GOVERNANCE_TEST", 4001L, "GOVERNANCE_TEST", 1, 10);

        assertEquals(2, page.total());
        assertEquals(1, page.page());
        assertEquals(10, page.size());
        assertEquals(Set.of("log_id", "create_time", "user_id", "action", "resource_type",
                "resource_id", "detail", "source", "ip", "prev_hash", "cur_hash"),
                page.records().get(0).keySet());
        assertEquals(0, security.compatibleAuditPage(authorized(1002L, "audit:log:query"),
                "GOVERNANCE_TEST", 4001L, "GOVERNANCE_TEST", 1, 10).total());
    }

    /** 合规和灾备总览按状态分组，计数必须与安全域当前事实一致。 */
    @Test
    void summarizesComplianceAndDisasterRecoveryGroups() {
        Map<String, Object> summary = security.governanceSummary(authorized("report:view"));

        List<?> compliance = (List<?>) summary.get("compliance");
        List<?> disasterRecovery = (List<?>) summary.get("disasterRecovery");
        assertFalse(compliance.isEmpty());
        assertFalse(disasterRecovery.isEmpty());
        long complianceCount = compliance.stream()
                .map(row -> ((Number) ((Map<?, ?>) row).get("count")).longValue()).reduce(0L, Long::sum);
        long recoveryCount = disasterRecovery.stream()
                .map(row -> ((Number) ((Map<?, ?>) row).get("count")).longValue()).reduce(0L, Long::sum);
        assertEquals(jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_compliance_item WHERE tenant_id=1001 AND del_flag=0
                """, Long.class), complianceCount);
        assertEquals(jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_dr_plan WHERE tenant_id=1001 AND del_flag=0
                """, Long.class), recoveryCount);
    }

    /** 灾备演练只更新计划与审计链，同一幂等键不会重复写入演练记录。 */
    @Test
    void drillsDisasterRecoveryPlanIdempotently() {
        jdbc.update("""
                INSERT INTO sys_dr_plan(plan_id,tenant_id,name,scenario,target_rpo_minutes,target_rto_minutes,
                    strategy,status,drill_result,create_time,update_time,create_by,del_flag)
                VALUES(990001,1001,'兼容演练计划','AZ_FAILURE',1,15,'模拟流量切换','DEGRADED','FAILED',
                    CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4001,0)
                """);
        CallContext manager = authorized("dr:manage");
        CallContextHolder.set(manager);

        Map<String, Object> first = security.drill(manager, 990001L, "dr-drill-1");
        Map<String, Object> retry = security.drill(manager, 990001L, "dr-drill-1");

        assertEquals("READY", first.get("status"));
        assertEquals("PASSED", first.get("drill_result"));
        assertNotNull(first.get("last_drill_time"));
        assertEquals("PASSED", retry.get("drill_result"));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM agt_audit_log
                WHERE tenant_id=1001 AND action='DR_DRILL' AND resource_type='DR_PLAN' AND resource_id='990001'
                """, Long.class));
        assertEquals(true, security.verify(context).get("valid"));
    }

    /** 治理风控测试复用幂等结果，不增加规则命中计数或命中历史。 */
    @Test
    void testsRiskRuleWithoutPersistingHits() {
        long baselineHits = jdbc.queryForObject("SELECT COUNT(*) FROM agt_risk_hit WHERE tenant_id=1001", Long.class);
        long baselineRuleHits = jdbc.queryForObject("""
                SELECT COALESCE(SUM(hit_count),0) FROM agt_risk_rule WHERE tenant_id=1001
                """, Long.class);
        CallContext manager = authorized("risk:rule:manage");
        CallContextHolder.set(manager);
        RiskRuleTestVO request = new RiskRuleTestVO("\\d{11}", "REPLACE", "联系电话 13800138000");

        Map<String, Object> first = security.testGovernanceRule(manager, request, "risk-test-1");
        Map<String, Object> retry = security.testGovernanceRule(manager, request, "risk-test-1");

        assertEquals(true, first.get("matched"));
        assertEquals("REPLACE", first.get("action"));
        assertNotEquals(request.content(), first.get("output"));
        assertEquals(first, retry);
        assertEquals(baselineHits, jdbc.queryForObject("SELECT COUNT(*) FROM agt_risk_hit WHERE tenant_id=1001", Long.class));
        assertEquals(baselineRuleHits, jdbc.queryForObject("""
                SELECT COALESCE(SUM(hit_count),0) FROM agt_risk_rule WHERE tenant_id=1001
                """, Long.class));
    }

    /** 构造具备指定治理权限的当前租户身份。 */
    private CallContext authorized(String... permissions) {
        return authorized(1001L, permissions);
    }

    /** 构造指定租户和权限组合的身份，用于跨租户隔离断言。 */
    private CallContext authorized(long tenantId, String... permissions) {
        return new CallContext(4001, tenantId, "governance-tester", "Governance Tester",
                List.of("USER"), List.of(permissions), "governance-test", "zh-CN", null);
    }
}
