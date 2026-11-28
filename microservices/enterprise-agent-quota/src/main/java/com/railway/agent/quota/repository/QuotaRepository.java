package com.railway.agent.quota.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** 配额数据访问层；只执行参数化 SQL，不包含业务裁决或跨域写入。 */
@Repository
public class QuotaRepository {
    /** 关系型数据库访问模板。 */
    private final JdbcTemplate jdbc;

    /** 注入 JDBC 模板。 */
    public QuotaRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 读取租户配额；运行时预占使用行锁串行化同一租户的预算判断。 */
    public Map<String, Object> tenantQuota(long tenantId, boolean lock) {
        String sql = """
                SELECT q.* FROM sys_tenant_quota q JOIN sys_tenant t ON t.tenant_id=q.tenant_id
                WHERE q.tenant_id=? AND q.scope_level='TENANT' AND q.del_flag=0 AND q.status=1
                  AND t.del_flag=0 AND t.status=1 AND (t.expire_time IS NULL OR t.expire_time>CURRENT_TIMESTAMP)
                ORDER BY q.quota_id LIMIT 1
                """;
        if (lock) {
            sql += " FOR UPDATE";
        }
        List<Map<String, Object>> rows = jdbc.queryForList(sql, tenantId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 校验应用仍属于当前租户且已发布，防止跨租户预留预算。 */
    public boolean publishedAppExists(long tenantId, long appId) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM agt_app WHERE tenant_id=? AND app_id=? AND del_flag=0 AND status=1
                """, Long.class, tenantId, appId);
        return count != null && count > 0;
    }

    /** 按租户和运行号查找唯一预占，支持请求重试。 */
    public Map<String, Object> findReservation(long tenantId, long runId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT * FROM ms_quota_reservation WHERE tenant_id=? AND run_id=? AND del_flag=0
                """, tenantId, runId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 汇总尚未结算或释放的预留 Token。 */
    public long reservedTokens(long tenantId) {
        Long value = jdbc.queryForObject("""
                SELECT COALESCE(SUM(estimated_tokens),0) FROM ms_quota_reservation
                WHERE tenant_id=? AND state='RESERVED' AND del_flag=0
                """, Long.class, tenantId);
        return value == null ? 0 : value;
    }

    /** 统计当前活跃运行数，用于并发配额判断。 */
    public long activeReservations(long tenantId) {
        Long value = jdbc.queryForObject("""
                SELECT COUNT(*) FROM ms_quota_reservation WHERE tenant_id=? AND state='RESERVED' AND del_flag=0
                """, Long.class, tenantId);
        return value == null ? 0 : value;
    }

    /** 统计最近一秒的预占请求，数据库行锁保证多实例判断的一致性。 */
    public long recentReservations(long tenantId, LocalDateTime since) {
        Long value = jdbc.queryForObject("""
                SELECT COUNT(*) FROM ms_quota_reservation WHERE tenant_id=? AND create_time>=? AND del_flag=0
                """, Long.class, tenantId, since);
        return value == null ? 0 : value;
    }

    /** 写入接受或拒绝的预占；拒绝记录同样支持幂等重试。 */
    public long insertReservation(long tenantId, long appId, long runId, long userId,
                                  long estimatedTokens, String state, String reason, LocalDateTime now) {
        long reservationId = com.railway.agent.contract.IdGenerator.next();
        jdbc.update("""
                INSERT INTO ms_quota_reservation(reservation_id,tenant_id,app_id,run_id,user_id,estimated_tokens,
                state,reason,create_time,update_time,del_flag) VALUES(?,?,?,?,?,?,?,?,?,?,0)
                """, reservationId, tenantId, appId, runId, userId, estimatedTokens, state, reason, now, now);
        return reservationId;
    }

    /** 锁定单条预占，保证结算和释放不会并发修改同一状态。 */
    public Map<String, Object> lockReservation(long tenantId, long reservationId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT * FROM ms_quota_reservation WHERE tenant_id=? AND reservation_id=? AND del_flag=0 FOR UPDATE
                """, tenantId, reservationId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 将 RESERVED 条件更新为 SETTLED，并保存模型实际用量。 */
    public int markSettled(long tenantId, long reservationId, String modelCode, int promptTokens,
                           int completionTokens, double costAmount, LocalDateTime now) {
        return jdbc.update("""
                UPDATE ms_quota_reservation SET state='SETTLED',model_code=?,prompt_tokens=?,completion_tokens=?,
                cost_amount=?,reason=NULL,update_time=? WHERE tenant_id=? AND reservation_id=? AND state='RESERVED'
                """, modelCode, promptTokens, completionTokens, costAmount, now, tenantId, reservationId);
    }

    /** 将 RESERVED 条件更新为 RELEASED，不扣减实际用量。 */
    public int markReleased(long tenantId, long reservationId, String reason, LocalDateTime now) {
        return jdbc.update("""
                UPDATE ms_quota_reservation SET state='RELEASED',reason=?,update_time=?
                WHERE tenant_id=? AND reservation_id=? AND state='RESERVED'
                """, reason, now, tenantId, reservationId);
    }

    /** 同一本地事务内更新租户报表和 TENANT 配额实际用量。 */
    public void incrementUsage(long tenantId, long totalTokens) {
        jdbc.update("UPDATE sys_tenant SET used_tokens=used_tokens+?,update_time=? WHERE tenant_id=?", totalTokens,
                LocalDateTime.now(), tenantId);
        jdbc.update("""
                UPDATE sys_tenant_quota SET used_tokens=used_tokens+?,update_time=?
                WHERE tenant_id=? AND scope_level='TENANT' AND del_flag=0
                """, totalTokens, LocalDateTime.now(), tenantId);
    }

    /** 按月、应用和模型累计账单；调用方已持有租户配额行锁。 */
    public void upsertBill(long tenantId, long appId, String modelCode, int promptTokens,
                           int completionTokens, double costAmount, LocalDateTime now) {
        String month = now.toLocalDate().toString().substring(0, 7);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT bill_id FROM sys_bill WHERE tenant_id=? AND app_id=? AND model_code=?
                AND stat_month=? AND del_flag=0 ORDER BY bill_id LIMIT 1
                """, tenantId, appId, modelCode, month);
        if (rows.isEmpty()) {
            jdbc.update("""
                    INSERT INTO sys_bill(bill_id,tenant_id,app_id,model_code,stat_month,prompt_tokens,
                    completion_tokens,retrieval_cost,tool_cost,amount,status,create_time,update_time,create_by,del_flag)
                    VALUES(?,?,?,?,?,?,?,0,0,?,'OPEN',?,?,?,0)
                    """, com.railway.agent.contract.IdGenerator.next(), tenantId, appId, modelCode, month,
                    promptTokens, completionTokens, costAmount, now, now, 0L);
            return;
        }
        jdbc.update("""
                UPDATE sys_bill SET prompt_tokens=prompt_tokens+?,completion_tokens=completion_tokens+?,
                amount=amount+?,update_time=? WHERE bill_id=? AND tenant_id=?
                """, promptTokens, completionTokens, costAmount, now,
                ((Number) rows.get(0).get("bill_id")).longValue(), tenantId);
    }

    /** 锁定当前租户，串行化账单重算并兼容尚未配置 TENANT 配额的租户。 */
    public Map<String, Object> lockTenant(long tenantId) {
        return jdbc.queryForList("""
                SELECT tenant_id FROM sys_tenant WHERE tenant_id=? AND del_flag=0 FOR UPDATE
                """, tenantId).stream().findFirst().orElse(null);
    }

    /** 锁定月份内的全部活跃账单，供确定性重算时合并历史重复并保留首条 ID。 */
    public List<Map<String, Object>> activeBillsForMonth(long tenantId, String month) {
        return jdbc.queryForList("""
                SELECT * FROM sys_bill WHERE tenant_id=? AND stat_month=? AND del_flag=0
                ORDER BY bill_id FOR UPDATE
                """, tenantId, month);
    }

    /** 覆盖规范账单的 Token 与金额，不改变结算接口的增量语义。 */
    public int replaceBill(long tenantId, long billId, long promptTokens, long completionTokens,
                           BigDecimal amount, LocalDateTime now) {
        return jdbc.update("""
                UPDATE sys_bill SET prompt_tokens=?,completion_tokens=?,amount=?,status='OPEN',update_time=?
                WHERE tenant_id=? AND bill_id=? AND del_flag=0
                """, promptTokens, completionTokens, amount, now, tenantId, billId);
    }

    /** 写入一条确定性月度账单，组织字段由用量域当前事实决定为空。 */
    public long insertBill(long tenantId, Long appId, String modelCode, String month, long promptTokens,
                           long completionTokens, BigDecimal amount, long userId, LocalDateTime now) {
        long billId = com.railway.agent.contract.IdGenerator.next();
        jdbc.update("""
                INSERT INTO sys_bill(bill_id,tenant_id,app_id,model_code,stat_month,prompt_tokens,completion_tokens,
                retrieval_cost,tool_cost,amount,status,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?,?,?,?,0,0,?,'OPEN',?,?,?,0)
                """, billId, tenantId, appId, modelCode, month, promptTokens, completionTokens,
                amount, now, now, userId);
        return billId;
    }

    /** 软删除历史重复或已不再存在用量事实的账单，保留审计追溯。 */
    public int softDeleteBill(long tenantId, long billId, LocalDateTime now) {
        return jdbc.update("UPDATE sys_bill SET del_flag=1,update_time=? WHERE tenant_id=? AND bill_id=? AND del_flag=0",
                now, tenantId, billId);
    }

    /** 返回当前租户全部配额范围。 */
    public List<Map<String, Object>> scopes(long tenantId) {
        return jdbc.queryForList("""
                SELECT * FROM sys_tenant_quota WHERE tenant_id=? AND del_flag=0 ORDER BY scope_level,quota_id
                """, tenantId);
    }

    /** 查询月度账单，月份为空时返回全部未删除账单。 */
    public List<Map<String, Object>> bills(long tenantId, String month) {
        return jdbc.queryForList("""
                SELECT * FROM sys_bill WHERE tenant_id=? AND (? IS NULL OR stat_month=?) AND del_flag=0
                ORDER BY stat_month DESC,bill_id DESC LIMIT 500
                """, tenantId, month, month);
    }

    /** 查询当前租户最近的预占记录，供运维排查配额泄漏。 */
    public List<Map<String, Object>> reservations(long tenantId) {
        return jdbc.queryForList("""
                SELECT * FROM ms_quota_reservation WHERE tenant_id=? AND del_flag=0
                ORDER BY create_time DESC LIMIT 500
                """, tenantId);
    }
}
