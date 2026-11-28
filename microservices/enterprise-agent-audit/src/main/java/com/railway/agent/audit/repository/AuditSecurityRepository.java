package com.railway.agent.audit.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 风控规则、命中证据和审计哈希链的数据访问层。 */
@Repository
public class AuditSecurityRepository {
    /** JDBC 模板。 */
    private final JdbcTemplate jdbc;

    /** 注入 JDBC 模板。 */
    public AuditSecurityRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 读取平台和当前租户启用的指定方向规则。 */
    public List<Map<String, Object>> riskRules(long tenantId, String direction) {
        return jdbc.queryForList("""
                SELECT * FROM agt_risk_rule WHERE del_flag=0 AND status=1 AND rule_type=?
                AND (scope='PLATFORM' OR tenant_id=?) ORDER BY priority,rule_id
                """, direction, tenantId);
    }

    /** 增加规则命中计数。 */
    public void incrementRiskHit(long ruleId) {
        jdbc.update("UPDATE agt_risk_rule SET hit_count=hit_count+1,update_time=CURRENT_TIMESTAMP WHERE rule_id=?", ruleId);
    }

    /** 保存脱敏后的风控命中证据。 */
    public void insertRiskHit(long tenantId, long ruleId, Long runId, long userId, String direction,
                              String snippet, String action) {
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO agt_risk_hit(hit_id,tenant_id,rule_id,run_id,user_id,direction,content_snippet,action,
                create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,?,?,?,?,?,?,?,0)
                """, com.railway.agent.contract.IdGenerator.next(), tenantId, ruleId, runId, userId, direction,
                snippet, action, now, now, userId);
    }

    /** 锁定租户行，让多实例审计追加共享同一条哈希链。 */
    public void lockTenant(long tenantId) {
        jdbc.queryForList("SELECT tenant_id FROM sys_tenant WHERE tenant_id=? AND del_flag=0 FOR UPDATE", tenantId);
    }

    /** 读取租户最新审计哈希。 */
    public String latestAuditHash(long tenantId) {
        List<String> rows = jdbc.queryForList("""
                SELECT cur_hash FROM agt_audit_log WHERE tenant_id=? AND del_flag=0
                ORDER BY create_time DESC,log_id DESC LIMIT 1
                """, String.class, tenantId);
        return rows.isEmpty() ? "0".repeat(64) : rows.get(0);
    }

    /** 追加一条审计记录。 */
    public void insertAudit(long logId, long tenantId, long userId, String action, String resourceType,
                            String resourceId, String detail, String source, String prevHash,
                            String curHash, LocalDateTime now) {
        jdbc.update("""
                INSERT INTO agt_audit_log(log_id,tenant_id,user_id,action,resource_type,resource_id,detail,source,
                ip,user_agent,prev_hash,cur_hash,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?,?,?,?,?,'127.0.0.1','platform-console',?,?,?,?,?,0)
                """, logId, tenantId, userId, action, resourceType, resourceId, detail, source,
                prevHash, curHash, now, now, userId);
    }

    /** 按稳定顺序读取租户审计链。 */
    public List<Map<String, Object>> auditRows(long tenantId) {
        return jdbc.queryForList("""
                SELECT * FROM agt_audit_log WHERE tenant_id=? AND del_flag=0 ORDER BY create_time,log_id
                """, tenantId);
    }

    /** 统计满足过滤条件的审计数量。 */
    public long auditCount(long tenantId, String action, Long userId, String resourceType) {
        Filter filter = new Filter(tenantId, action, userId, resourceType);
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM agt_audit_log WHERE " + filter.where(),
                Long.class, filter.params().toArray());
        return count == null ? 0 : count;
    }

    /** 分页读取满足过滤条件的审计记录。 */
    public List<Map<String, Object>> auditPage(long tenantId, String action, Long userId,
                                               String resourceType, int page, int size) {
        Filter filter = new Filter(tenantId, action, userId, resourceType);
        List<Object> params = new ArrayList<>(filter.params());
        params.add(size);
        params.add((page - 1) * size);
        return jdbc.queryForList("SELECT * FROM agt_audit_log WHERE " + filter.where()
                + " ORDER BY create_time DESC,log_id DESC LIMIT ? OFFSET ?", params.toArray());
    }

    /** 按状态汇总当前租户合规控制项，供治理总览展示。 */
    public List<Map<String, Object>> complianceSummary(long tenantId) {
        return jdbc.queryForList("""
                SELECT status,COUNT(*) count FROM sys_compliance_item
                WHERE tenant_id=? AND del_flag=0 GROUP BY status ORDER BY status
                """, tenantId);
    }

    /** 按状态和演练结果汇总当前租户灾备计划，保留单体总览分组口径。 */
    public List<Map<String, Object>> disasterRecoverySummary(long tenantId) {
        return jdbc.queryForList("""
                SELECT status,drill_result,COUNT(*) count FROM sys_dr_plan
                WHERE tenant_id=? AND del_flag=0 GROUP BY status,drill_result ORDER BY status,drill_result
                """, tenantId);
    }

    /** 锁定租户拥有的灾备计划，避免并发演练覆盖彼此的结果。 */
    public Map<String, Object> lockDrPlan(long tenantId, long planId) {
        return jdbc.queryForList("""
                SELECT * FROM sys_dr_plan WHERE tenant_id=? AND plan_id=? AND del_flag=0 FOR UPDATE
                """, tenantId, planId).stream().findFirst().orElse(null);
    }

    /** 保存模拟演练结果；该操作只证明流程状态，不代表真实基础设施切换。 */
    public int markDrilled(long tenantId, long planId, LocalDateTime now) {
        return jdbc.update("""
                UPDATE sys_dr_plan SET status='READY',last_drill_time=?,drill_result='PASSED',update_time=?
                WHERE tenant_id=? AND plan_id=? AND del_flag=0
                """, now, now, tenantId, planId);
    }

    /** 记录审计导出水印。 */
    public void insertExportLog(long tenantId, long userId, String watermark, String fileName) {
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO sys_export_log(log_id,tenant_id,user_id,resource_type,watermark_no,file_name,ip,data_level,
                create_time,update_time,create_by,del_flag) VALUES(?,?,?,'AUDIT',?,?,'127.0.0.1','INTERNAL',?,?,?,0)
                """, com.railway.agent.contract.IdGenerator.next(), tenantId, userId, watermark, fileName,
                now, now, userId);
    }

    /** 仅由白名单过滤字段组成动态 SQL，用户值始终作为绑定参数。 */
    private record Filter(long tenantId, String action, Long userId, String resourceType) {
        /** 生成 WHERE 子句。 */
        String where() {
            StringBuilder where = new StringBuilder("tenant_id=? AND del_flag=0");
            if (action != null && !action.isBlank()) {
                where.append(" AND action=?");
            }
            if (userId != null) {
                where.append(" AND user_id=?");
            }
            if (resourceType != null && !resourceType.isBlank()) {
                where.append(" AND resource_type=?");
            }
            return where.toString();
        }

        /** 按 WHERE 出现顺序提供参数。 */
        List<Object> params() {
            List<Object> values = new ArrayList<>();
            values.add(tenantId);
            if (action != null && !action.isBlank()) {
                values.add(action);
            }
            if (userId != null) {
                values.add(userId);
            }
            if (resourceType != null && !resourceType.isBlank()) {
                values.add(resourceType);
            }
            return values;
        }
    }
}
