package com.railway.agent.quota;

import com.railway.agent.common.InternalServiceClient;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.quota.service.QuotaService;
import com.railway.agent.quota.vo.QuotaReleaseVO;
import com.railway.agent.quota.vo.QuotaReservationVO;
import com.railway.agent.quota.vo.QuotaReserveVO;
import com.railway.agent.quota.vo.QuotaSettlementResultVO;
import com.railway.agent.quota.vo.QuotaSettlementVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/** 配额领域集成测试；使用独立 H2 演示库验证预占、结算、释放和幂等语义。 */
@SpringBootTest(classes = {ResourceQuotaApplication.class, QuotaServiceTest.MockConfiguration.class},
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.application.name=enterprise-agent-quota-test",
                "spring.profiles.active=demo"
        })
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class QuotaServiceTest {
    /** 被测领域服务。 */
    @Autowired
    private QuotaService quotas;
    /** 用于核对账单和用量投影的 JDBC 模板。 */
    @Autowired
    private JdbcTemplate jdbc;
    /** 模拟模型域内部客户端，避免账单测试依赖真实 HTTP 服务。 */
    @Autowired
    private InternalServiceClient internal;
    /** 演示数据中的租户月度上限，用于每个用例前恢复。 */
    private long baselineMonthlyLimit;
    /** 演示数据中的配额已用 Token，用于每个用例前恢复。 */
    private long baselineQuotaUsed;
    /** 演示数据中的租户已用 Token，用于每个用例前恢复。 */
    private long baselineTenantUsed;

    /** 在首个用例前捕获只读基线，避免测试间修改互相污染。 */
    @BeforeAll
    void captureBaseline() {
        baselineMonthlyLimit = jdbc.queryForObject("""
                SELECT monthly_token_limit FROM sys_tenant_quota
                WHERE tenant_id=1001 AND scope_level='TENANT'
                """, Long.class);
        baselineQuotaUsed = jdbc.queryForObject("""
                SELECT used_tokens FROM sys_tenant_quota WHERE tenant_id=1001 AND scope_level='TENANT'
                """, Long.class);
        baselineTenantUsed = jdbc.queryForObject("SELECT used_tokens FROM sys_tenant WHERE tenant_id=1001", Long.class);
    }

    /** 每个用例前恢复演示基线和测试运行号，保证 JUnit 执行顺序不影响结果。 */
    @BeforeEach
    void resetQuotaData() {
        jdbc.update("DELETE FROM ms_quota_reservation WHERE tenant_id=1001 AND run_id BETWEEN 990001 AND 990004");
        jdbc.update("DELETE FROM sys_bill WHERE bill_id BETWEEN 990101 AND 990105");
        jdbc.update("DELETE FROM ms_outbox_event WHERE event_type='quota.bill_generated.v1' AND aggregate_id='1999-01'");
        jdbc.update("DELETE FROM ms_request_dedup WHERE request_key LIKE '4001:governance-bill-generate:%'");
        reset(internal);
        jdbc.update("""
                UPDATE sys_tenant_quota SET monthly_token_limit=?,used_tokens=?
                WHERE tenant_id=1001 AND scope_level='TENANT'
                """, baselineMonthlyLimit, baselineQuotaUsed);
        jdbc.update("UPDATE sys_tenant SET used_tokens=? WHERE tenant_id=1001", baselineTenantUsed);
    }

    /** 每个用例结束后清理线程上下文，避免污染调度线程。 */
    @AfterEach
    void clearContext() {
        CallContextHolder.clear();
    }

    /** 验证重复预占返回同一 ID，重复结算只累计一次实际用量。 */
    @Test
    void reserveSettleAndReleaseAreIdempotent() {
        useTenant(1001);
        QuotaReserveVO reserve = new QuotaReserveVO(8001L, 990001L, 1000L);
        QuotaReservationVO first = quotas.reserve(context(), reserve);
        QuotaReservationVO retry = quotas.reserve(context(), reserve);
        assertTrue(first.accepted());
        assertEquals(first.reservationId(), retry.reservationId());
        assertEquals(first.tokenLimit(), retry.tokenLimit());

        QuotaSettlementVO settlement = new QuotaSettlementVO(first.reservationId(), 990001L,
                "qwen-max", 600, 400, 0.01);
        QuotaSettlementResultVO settled = quotas.settle(context(), settlement);
        QuotaSettlementResultVO repeated = quotas.settle(context(), settlement);
        assertEquals(1000L, settled.totalTokens());
        assertTrue(repeated.idempotentHit());
        Long used = jdbc.queryForObject("""
                SELECT used_tokens FROM sys_tenant_quota WHERE tenant_id=1001 AND scope_level='TENANT'
                """, Long.class);
        assertEquals(baselineQuotaUsed + 1000L, used);

        QuotaReleaseVO release = new QuotaReleaseVO(first.reservationId(), 990001L, "cleanup");
        assertTrue(quotas.release(context(), release).idempotentHit());
    }

    /** 验证释放后的预占不再占用活跃额度，且不会增加实际用量。 */
    @Test
    void releaseRemovesReservationFromActiveUsage() {
        useTenant(1001);
        QuotaReservationVO reservation = quotas.reserve(context(),
                new QuotaReserveVO(8001L, 990002L, 500L));
        QuotaSettlementResultVO released = quotas.release(context(),
                new QuotaReleaseVO(reservation.reservationId(), 990002L, "cancelled"));
        assertEquals("RELEASED", released.state());
        Long active = jdbc.queryForObject("""
                SELECT COUNT(*) FROM ms_quota_reservation WHERE tenant_id=1001 AND run_id=990002 AND state='RESERVED'
                """, Long.class);
        assertEquals(0L, active);
    }

    /** 验证超预算请求返回拒绝回执，且跨租户应用不能预占。 */
    @Test
    void rejectedAndCrossTenantReservationsAreControlled() {
        useTenant(1001);
        jdbc.update("UPDATE sys_tenant_quota SET monthly_token_limit=100 WHERE tenant_id=1001 AND scope_level='TENANT'");
        QuotaReservationVO rejected = quotas.reserve(context(),
                new QuotaReserveVO(8001L, 990003L, 200L));
        assertFalse(rejected.accepted());
        assertTrue(quotas.reserve(context(), new QuotaReserveVO(8001L, 990003L, 200L)).reservationId()
                == rejected.reservationId());

        useTenant(1002);
        assertThrows(com.railway.agent.contract.ApiException.class,
                () -> quotas.reserve(context(), new QuotaReserveVO(8001L, 990004L, 10L)));
    }

    /** 月度账单按用量确定性覆盖，合并重复自然键并软删除无用量的旧账单。 */
    @Test
    void generatesDeterministicBillsWithoutHoldingTransactionDuringRemoteRead() {
        useTenant(1001);
        insertBill(990101L, 8001L, "compat-bill", 1, 1, "0.1000");
        insertBill(990102L, 8001L, "compat-bill", 2, 2, "0.2000");
        insertBill(990103L, 8002L, "stale-bill", 3, 3, "0.3000");
        String path = "/internal/model/usage/bills?month=1999-01";
        when(internal.get("enterprise-agent-llm", path, Map[].class)).thenAnswer(invocation -> {
            // 内部 HTTP 查询不得处于账单写事务中，避免远端抖动长期占用租户行锁。
            assertEquals(false, org.springframework.transaction.support.TransactionSynchronizationManager
                    .isActualTransactionActive());
            return new Map[]{Map.of("app_id", 8001L, "model_code", "compat-bill",
                    "prompt_tokens", 10L, "completion_tokens", 20L, "amount", "0.7500")};
        });

        Map<String, Object> first = quotas.generateBills(context(), "1999-01", "quota-bill-1");
        Map<String, Object> retry = quotas.generateBills(context(), "1999-01", "quota-bill-1");

        assertEquals("1999-01", first.get("month"));
        assertEquals(1, first.get("generated"));
        assertEquals("DETERMINISTIC", first.get("mode"));
        assertEquals(first, retry);
        Map<String, Object> canonical = jdbc.queryForMap("""
                SELECT * FROM sys_bill WHERE tenant_id=1001 AND stat_month='1999-01'
                AND app_id=8001 AND model_code='compat-bill' AND del_flag=0
                """);
        assertEquals(990101L, ((Number) canonical.get("bill_id")).longValue());
        assertEquals(10L, ((Number) canonical.get("prompt_tokens")).longValue());
        assertEquals(20L, ((Number) canonical.get("completion_tokens")).longValue());
        assertEquals(0, new BigDecimal(String.valueOf(canonical.get("amount")))
                .compareTo(new BigDecimal("0.7500")));
        assertEquals(1, jdbc.queryForObject("""
                SELECT del_flag FROM sys_bill WHERE bill_id=990102
                """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT del_flag FROM sys_bill WHERE bill_id=990103
                """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM ms_outbox_event
                WHERE event_type='quota.bill_generated.v1' AND aggregate_id='1999-01'
                """, Long.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM ms_request_dedup
                WHERE request_key='4001:governance-bill-generate:quota-bill-1' AND state='COMPLETED'
                """, Long.class));
    }

    /** 下游空响应属于契约损坏，不能按零用量删除已有账单。 */
    @Test
    void rejectsMissingBillingProjectionWithoutDeletingBills() {
        useTenant(1001);
        insertBill(990104L, 8001L, "compat-bill", 7, 8, "0.8000");
        when(internal.get("enterprise-agent-llm", "/internal/model/usage/bills?month=1999-01", Map[].class))
                .thenReturn(null);

        ApiException error = assertThrows(ApiException.class,
                () -> quotas.generateBills(context(), "1999-01", "quota-bill-missing"));

        assertEquals(503, error.getCode());
        assertEquals("DEPENDENCY_UNAVAILABLE", error.getErrorCode());
        assertEquals(0, jdbc.queryForObject("SELECT del_flag FROM sys_bill WHERE bill_id=990104", Integer.class));
    }

    /** 非法真实月份在调用模型域前被拒绝，不产生幂等记录或账单变更。 */
    @Test
    void rejectsInvalidBillingMonthBeforeRemoteRead() {
        useTenant(1001);

        ApiException error = assertThrows(ApiException.class,
                () -> quotas.generateBills(context(), "1999-13", "quota-bill-invalid"));

        assertEquals(400, error.getCode());
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM ms_request_dedup
                WHERE request_key='4001:governance-bill-generate:quota-bill-invalid'
                """, Long.class));
    }

    /** 写入固定测试账单，覆盖自然键重复和无用量旧账单。 */
    private void insertBill(long billId, long appId, String modelCode, long promptTokens,
                            long completionTokens, String amount) {
        jdbc.update("""
                INSERT INTO sys_bill(bill_id,tenant_id,app_id,model_code,stat_month,prompt_tokens,
                    completion_tokens,retrieval_cost,tool_cost,amount,status,create_time,update_time,create_by,del_flag)
                VALUES(?,1001,?,?,'1999-01',?,?,0,0,?,'OPEN',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4001,0)
                """, billId, appId, modelCode, promptTokens, completionTokens, new BigDecimal(amount));
    }

    /** 用 Mockito 替换模型域内部客户端，使配额集成测试完全本地化。 */
    @TestConfiguration(proxyBeanMethods = false)
    static class MockConfiguration {
        /** 提供主内部客户端，便于验证远程读取和事务边界。 */
        @Bean
        @Primary
        InternalServiceClient mockInternalServiceClient() {
            return mock(InternalServiceClient.class);
        }
    }

    /** 返回当前测试线程已发布的身份，确保跨租户用例真正切换上下文。 */
    private CallContext context() {
        return CallContextHolder.current();
    }

    /** 切换测试租户并发布到当前线程。 */
    private void useTenant(long tenantId) {
        CallContextHolder.set(new CallContext(4001, tenantId, "admin", "Administrator", List.of("ADMIN"),
                List.of("*:*:*", "quota:view", "budget:manage"), "quota-test", "zh-CN", null));
    }
}
