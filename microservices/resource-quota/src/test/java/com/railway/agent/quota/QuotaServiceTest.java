package com.railway.agent.quota;

import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.quota.service.QuotaService;
import com.railway.agent.quota.vo.QuotaReleaseVO;
import com.railway.agent.quota.vo.QuotaReservationVO;
import com.railway.agent.quota.vo.QuotaReserveVO;
import com.railway.agent.quota.vo.QuotaSettlementResultVO;
import com.railway.agent.quota.vo.QuotaSettlementVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 配额领域集成测试；使用独立 H2 演示库验证预占、结算、释放和幂等语义。 */
@SpringBootTest(classes = ResourceQuotaApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "spring.application.name=resource-quota",
                "spring.config.location=classpath:microservices-default.yml",
                "spring.profiles.active=demo"
        })
class QuotaServiceTest {
    /** 被测领域服务。 */
    @Autowired
    private QuotaService quotas;
    /** 用于核对账单和用量投影的 JDBC 模板。 */
    @Autowired
    private JdbcTemplate jdbc;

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

        QuotaSettlementVO settlement = new QuotaSettlementVO(first.reservationId(), 990001L,
                "qwen-max", 600, 400, 0.01);
        QuotaSettlementResultVO settled = quotas.settle(context(), settlement);
        QuotaSettlementResultVO repeated = quotas.settle(context(), settlement);
        assertEquals(1000L, settled.totalTokens());
        assertTrue(repeated.idempotentHit());
        Long used = jdbc.queryForObject("""
                SELECT used_tokens FROM sys_tenant_quota WHERE tenant_id=1001 AND scope_level='TENANT'
                """, Long.class);
        assertEquals(12684000L + 1000L, used);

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

    /** 返回当前测试线程已发布的身份，确保跨租户用例真正切换上下文。 */
    private CallContext context() {
        return CallContextHolder.current();
    }

    /** 切换测试租户并发布到当前线程。 */
    private void useTenant(long tenantId) {
        CallContextHolder.set(new CallContext(4001, tenantId, "admin", "Administrator", List.of("ADMIN"),
                List.of("*:*:*", "quota:view"), "quota-test", "zh-CN", null));
    }
}
