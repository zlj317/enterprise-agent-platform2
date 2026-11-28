package com.railway.agent.mcp.repository;

import com.railway.agent.contract.IdGenerator;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** MCP 领域参数化数据访问；所有业务查询都同时约束租户和删除标记。 */
@Repository
public class McpRepository {
    /** Spring JDBC 模板。 */
    private final JdbcTemplate jdbc;

    /** 注入数据库访问模板。 */
    public McpRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 按工具代码读取租户内有效工具。 */
    public Map<String, Object> tool(String code, long tenantId) {
        // 使用列表查询统一将不存在转换为领域 404，避免 EmptyResultDataAccessException 泄漏。
        return jdbc.queryForList("""
                        SELECT * FROM agt_tool
                        WHERE tool_code=? AND tenant_id=? AND del_flag=0
                        """, code, tenantId).stream().findFirst()
                .orElseThrow(() -> new com.railway.agent.contract.ApiException(404, "Tool not found"));
    }

    /** 读取应用已绑定、启用且健康发布的工具。 */
    public List<Map<String, Object>> appTools(long appId, long tenantId) {
        // 绑定表和工具表都约束租户，防止跨域复制数据造成越权。
        return jdbc.queryForList("""
                        SELECT t.* FROM agt_tool t
                        JOIN agt_app_tool a ON a.tool_id=t.tool_id AND a.tenant_id=t.tenant_id
                        WHERE a.app_id=? AND a.tenant_id=? AND a.enabled=1 AND a.del_flag=0
                          AND t.del_flag=0 AND t.status IN ('APPROVED','ONLINE')
                          AND t.health_status='HEALTHY' AND t.circuit_state='CLOSED'
                        ORDER BY a.sort_no,t.tool_id
                        """, appId, tenantId);
    }

    /** 校验工具是否仍然绑定到指定应用。 */
    public boolean bound(long appId, long toolId, long tenantId) {
        // 应用 ID 为零表示公开调试，不强制绑定；Agent 内部调用始终传真实应用 ID。
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM agt_app_tool
                WHERE app_id=? AND tool_id=? AND tenant_id=? AND enabled=1 AND del_flag=0
                """, Long.class, appId, toolId, tenantId);
        return count != null && count > 0;
    }

    /** 检查未过期的用户工具授权，同时兼容旧数据中的权限码和工具代码。 */
    public boolean hasGrant(long userId, long tenantId, String toolCode, String permissionCode) {
        // 历史演示数据曾把 permission_code 写入 tool_code，因此两种值都接受。
        Long count = jdbc.queryForObject("""
                        SELECT COUNT(*) FROM sys_tool_grant
                        WHERE tenant_id=? AND user_id=? AND status=1 AND del_flag=0
                          AND start_time<=CURRENT_TIMESTAMP
                          AND (expire_time IS NULL OR expire_time>CURRENT_TIMESTAMP)
                          AND (tool_code=? OR tool_code=?)
                        """, Long.class, tenantId, userId, toolCode, permissionCode);
        return count != null && count > 0;
    }

    /** 按服务 ID 读取租户内有效注册表记录。 */
    public Map<String, Object> server(long serverId, long tenantId) {
        // 服务端点属于敏感配置，只有同租户工具管理员可以探测。
        return jdbc.queryForList("""
                        SELECT * FROM agt_mcp_server
                        WHERE server_id=? AND tenant_id=? AND del_flag=0
                        """, serverId, tenantId).stream().findFirst()
                .orElseThrow(() -> new com.railway.agent.contract.ApiException(404, "MCP server not found"));
    }

    /** 列出服务下已经注册的工具并刷新工具数量。 */
    public List<Map<String, Object>> discover(long serverId, long tenantId) {
        // 发现操作同步本地注册元数据，不信任上游返回的正文或租户信息。
        List<Map<String, Object>> tools = jdbc.queryForList("""
                        SELECT * FROM agt_tool
                        WHERE server_id=? AND tenant_id=? AND del_flag=0
                        ORDER BY tool_code
                        """, serverId, tenantId);
        // 工具数量是注册表投影，可在同一事务外安全重算。
        jdbc.update("UPDATE agt_mcp_server SET tool_count=?,update_time=? WHERE server_id=? AND tenant_id=?",
                tools.size(), LocalDateTime.now(), serverId, tenantId);
        return tools;
    }

    /** 原子同步远端发现的工具元数据；新工具保持待审批，既有治理字段不被覆盖。 */
    @Transactional
    public void saveDiscoveredTools(long serverId, long tenantId, List<Map<String, Object>> tools) {
        // 远端只提供名称、描述和 Schema；权限、风险、审批、健康与熔断仍由本地管理员控制。
        LocalDateTime now = LocalDateTime.now();
        for (Map<String, Object> tool : tools) {
            String code = String.valueOf(tool.get("toolCode"));
            List<Map<String, Object>> existing = jdbc.queryForList("""
                    SELECT tool_id FROM agt_tool
                    WHERE tool_code=? AND tenant_id=? AND server_id=? AND del_flag=0
                    """, code, tenantId, serverId);
            if (existing.isEmpty()) {
                try {
                    // 首次发现默认 PENDING/UNKNOWN，绝不能因为远端声明而自动变成可执行工具。
                    jdbc.update("""
                            INSERT INTO agt_tool(tool_id,tenant_id,tool_code,tool_name,server_id,method_name,
                                description,schema_json,timeout_ms,idempotent_flag,permission_code,rate_limit_qps,
                                risk_level,status,health_status,fail_count,circuit_state,invoke_count,avg_cost_ms,
                                version,create_time,update_time,create_by,del_flag)
                            VALUES(?,?,?,?,?,'tools/call',?,?,10000,?,?,10,?,'PENDING','UNKNOWN',0,'CLOSED',0,0,
                                '1.0.0',?,?,?,0)
                            """, IdGenerator.next(), tenantId, code, tool.get("toolName"), serverId,
                            tool.get("description"), tool.get("schemaJson"), tool.get("idempotent"),
                            tool.get("permissionCode"), tool.get("riskLevel"), now, now, 0L);
                } catch (DuplicateKeyException duplicate) {
                    // 并发发现由唯一约束兜底，获胜者已插入时仅补齐可更新元数据。
                    updateDiscoveredMetadata(code, tenantId, serverId, tool, now);
                }
            } else {
                // 重复发现只刷新描述和 Schema，保留管理员配置的权限、风险、审批和限流。
                updateDiscoveredMetadata(code, tenantId, serverId, tool, now);
            }
        }
        // 服务工具数和健康状态在同一次本地事务中更新，避免发现成功但投影不一致。
        jdbc.update("""
                UPDATE agt_mcp_server SET tool_count=?,health_status='HEALTHY',last_heartbeat=?,update_time=?
                WHERE server_id=? AND tenant_id=? AND del_flag=0
                """, tools.size(), now, now, serverId, tenantId);
    }

    /** 仅更新远端拥有的展示元数据，避免自动发现覆盖本地安全治理决策。 */
    private void updateDiscoveredMetadata(String code, long tenantId, long serverId,
                                          Map<String, Object> tool, LocalDateTime now) {
        jdbc.update("""
                UPDATE agt_tool SET tool_name=?,description=?,schema_json=?,update_time=?
                WHERE tool_code=? AND tenant_id=? AND server_id=? AND del_flag=0
                """, tool.get("toolName"), tool.get("description"), tool.get("schemaJson"),
                now, code, tenantId, serverId);
    }

    /** 更新 MCP 服务健康状态和最近心跳。 */
    public void updateServerHealth(long serverId, long tenantId, String health) {
        // 状态更新仍带租户条件，避免内部管理接口跨租户改写。
        jdbc.update("""
                UPDATE agt_mcp_server SET health_status=?,last_heartbeat=?,update_time=?
                WHERE server_id=? AND tenant_id=?
                """, health, LocalDateTime.now(), LocalDateTime.now(), serverId, tenantId);
    }

    /** 查询未过期的工具幂等记录。 */
    public Map<String, Object> invocation(String requestKey) {
        // 过期记录不参与命中判断，调用方会在重新 claim 前清理它。
        return jdbc.queryForList("""
                        SELECT * FROM ms_tool_invocation
                        WHERE request_key=? AND expire_time>?
                        """, requestKey, LocalDateTime.now()).stream().findFirst().orElse(null);
    }

    /** 首次占用幂等键；并发或已处理请求返回 false。 */
    public boolean claimInvocation(String requestKey, String requestHash) {
        // 先清理同一键的过期记录，避免主键冲突导致新的调用永久失败。
        jdbc.update("DELETE FROM ms_tool_invocation WHERE request_key=? AND expire_time<=?",
                requestKey, LocalDateTime.now());
        // 已失败记录允许安全重试，但处理中或已完成记录不能被覆盖。
        int recovered = jdbc.update("""
                UPDATE ms_tool_invocation SET state='PROCESSING',request_hash=?,error_code=NULL,
                    response_json=NULL,update_time=?,expire_time=?
                WHERE request_key=? AND state='FAILED' AND expire_time>?
                """, requestHash, LocalDateTime.now(), LocalDateTime.now().plusHours(24),
                requestKey, LocalDateTime.now());
        // 更新失败记录成功时无需再次插入。
        if (recovered > 0) {
            return true;
        }
        try {
            // 唯一主键把并发首次请求中的一方转换为受控冲突。
            jdbc.update("""
                            INSERT INTO ms_tool_invocation(request_key,request_hash,state,create_time,update_time,expire_time)
                            VALUES(?,?,'PROCESSING',?,?,?)
                            """, requestKey, requestHash, LocalDateTime.now(), LocalDateTime.now(),
                    LocalDateTime.now().plusHours(24));
            return true;
        } catch (DuplicateKeyException duplicate) {
            // 其他实例可能已经占用或完成，具体回执由 invoke 方法重新查询。
            return false;
        }
    }

    /** 保存工具首次成功输出。 */
    public void completeInvocation(String requestKey, String responseJson) {
        // 只有当前处理中的记录能够完成，防止过期任务覆盖新请求。
        jdbc.update("""
                UPDATE ms_tool_invocation SET state='COMPLETED',response_json=?,update_time=?
                WHERE request_key=? AND state='PROCESSING'
                """, responseJson, LocalDateTime.now(), requestKey);
    }

    /** 标记工具执行失败，允许后续使用相同幂等键重试。 */
    public void failInvocation(String requestKey, String errorCode) {
        // 不保存供应商错误正文，避免敏感信息进入幂等表。
        jdbc.update("""
                UPDATE ms_tool_invocation SET state='FAILED',error_code=?,update_time=?
                WHERE request_key=? AND state='PROCESSING'
                """, errorCode, LocalDateTime.now(), requestKey);
    }

    /** 成功调用重置熔断并更新滚动平均耗时。 */
    public void recordSuccess(long toolId, long costMs) {
        // 先使用旧 invoke_count 计算加权平均，再增加调用次数。
        jdbc.update("""
                UPDATE agt_tool SET invoke_count=invoke_count+1,
                    avg_cost_ms=ROUND((avg_cost_ms*invoke_count+?)/(invoke_count+1)),
                    fail_count=0,circuit_state='CLOSED',health_status='HEALTHY',update_time=?
                WHERE tool_id=?
                """, costMs, LocalDateTime.now(), toolId);
    }

    /** 失败调用增加计数，连续三次失败后自动下线并打开熔断。 */
    public void recordFailure(long toolId) {
        // 先增加失败次数，再按数据库最新值判断是否达到阈值。
        jdbc.update("UPDATE agt_tool SET fail_count=fail_count+1,update_time=? WHERE tool_id=?",
                LocalDateTime.now(), toolId);
        // 管理员可通过健康检查或重新发布恢复，避免半开期间重复执行高危工具。
        jdbc.update("""
                UPDATE agt_tool SET circuit_state='OPEN',health_status='UNHEALTHY',status='OFFLINE',update_time=?
                WHERE tool_id=? AND fail_count>=3
                """, LocalDateTime.now(), toolId);
    }

    /** 判断审批单是否已经物化为临时工具授权。 */
    public boolean toolGrantExists(long tenantId, long approvalId) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_tool_grant
                WHERE tenant_id=? AND approval_id=? AND del_flag=0
                """, Long.class, tenantId, approvalId);
        return count != null && count > 0;
    }

    /** 将审批通过事件物化为 24 小时临时授权；唯一索引保证并发事件只成功一次。 */
    public boolean insertToolGrant(long tenantId, long userId, String toolCode, long approvalId,
                                   LocalDateTime startTime, LocalDateTime expireTime) {
        try {
            jdbc.update("""
                    INSERT INTO sys_tool_grant(grant_id,tenant_id,user_id,tool_code,grant_type,
                    start_time,expire_time,approval_id,status,create_time,update_time,create_by,del_flag)
                    VALUES(?,?,?,?,'TEMP',?,?,?,1,?,?,?,0)
                    """, com.railway.agent.contract.IdGenerator.next(), tenantId, userId, toolCode,
                    startTime, expireTime, approvalId, startTime, startTime, userId);
            return true;
        } catch (DuplicateKeyException duplicate) {
            return false;
        }
    }

    /** 追加一条脱敏工具调用审计。 */
    public void log(long tenantId, long userId, long runId, long appId, String toolCode,
                    String inputJson, String outputJson, String status, long costMs,
                    int retries, String requestKey, String errorCode, String traceId) {
        // 日志表只追加，不提供更新删除入口。
        jdbc.update("""
                        INSERT INTO agt_tool_invoke_log(log_id,tenant_id,run_id,app_id,user_id,tool_code,
                            input_json,output_json,status,cost_ms,retry_count,idempotency_key,error_code,
                            trace_id,create_time,update_time,create_by,del_flag)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0)
                        """, com.railway.agent.contract.IdGenerator.next(), tenantId, runId, appId, userId,
                toolCode, inputJson, outputJson, status, costMs, retries, requestKey, errorCode,
                traceId, LocalDateTime.now(), LocalDateTime.now(), userId);
    }
}
