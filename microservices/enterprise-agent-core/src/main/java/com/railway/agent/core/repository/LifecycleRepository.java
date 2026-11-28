package com.railway.agent.core.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;

/** Agent Core 生命周期数据访问；只软删除本域拥有的会话、步骤和记忆。 */
@Repository
public class LifecycleRepository {
    /** JDBC 模板。 */
    private final JdbcTemplate jdbc;

    /** 注入 JDBC 模板。 */
    public LifecycleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 归档过期会话及其消息，返回会话影响条数。 */
    public int archiveSessions(long tenantId, LocalDateTime cutoff) {
        jdbc.update("""
                UPDATE agt_message SET del_flag=1,update_time=CURRENT_TIMESTAMP
                WHERE tenant_id=? AND del_flag=0 AND session_id IN (
                    SELECT session_id FROM agt_session WHERE tenant_id=? AND del_flag=0
                    AND COALESCE(last_active_time,create_time)<?
                )
                """, tenantId, tenantId, cutoff);
        return jdbc.update("""
                UPDATE agt_session SET del_flag=1,update_time=CURRENT_TIMESTAMP
                WHERE tenant_id=? AND del_flag=0 AND COALESCE(last_active_time,create_time)<?
                """, tenantId, cutoff);
    }

    /** 归档过期运行步骤，返回步骤影响条数。 */
    public int archiveSteps(long tenantId, LocalDateTime cutoff) {
        return jdbc.update("""
                UPDATE agt_step SET del_flag=1,update_time=CURRENT_TIMESTAMP
                WHERE tenant_id=? AND del_flag=0 AND create_time<?
                """, tenantId, cutoff);
    }

    /** 逻辑清除过期记忆；保留行用于审计和故障恢复，不执行物理删除。 */
    public int purgeMemories(long tenantId, LocalDateTime cutoff) {
        return jdbc.update("""
                UPDATE agt_memory SET del_flag=1,status=0,update_time=CURRENT_TIMESTAMP
                WHERE tenant_id=? AND del_flag=0 AND create_time<?
                """, tenantId, cutoff);
    }
}
