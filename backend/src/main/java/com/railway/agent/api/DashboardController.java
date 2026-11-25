package com.railway.agent.api;

import com.railway.agent.common.ApiResponse;
import com.railway.agent.security.AuthUser;
import com.railway.agent.security.PermissionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

import java.time.LocalDate;
import java.util.*;

/** 当前租户的只读仪表盘聚合接口。 */
@RestController
@RequestMapping("/api/v1/dashboard")
public class DashboardController {
    /** 执行参数化聚合查询，控制器绝不接受客户端 SQL。 */
    private final JdbcTemplate jdbc;
    /** 披露任何租户指标前校验仪表盘权限。 */
    private final PermissionService permissions;

    /** 注入持久化和授权依赖。 */
    public DashboardController(JdbcTemplate jdbc, PermissionService permissions) {
        this.jdbc = jdbc;
        this.permissions = permissions;
    }

    /** 返回核心指标、七日用量、应用排行、告警和当前配额。 */
    @GetMapping
    public ApiResponse<Map<String, Object>> dashboard(@AuthenticationPrincipal AuthUser user) {
        permissions.require(user, "dashboard:view");
        // 所有查询均以认证租户为条件，绝不采用客户端传入的 tenant_id。
        long tenantId = user.tenantId();
        long apps = count("SELECT COUNT(*) FROM agt_app WHERE tenant_id=? AND del_flag=0 AND status=1", tenantId);
        long sessions = count("SELECT COUNT(*) FROM agt_session WHERE tenant_id=? AND del_flag=0", tenantId);
        long runs = count("SELECT COUNT(*) FROM agt_run WHERE tenant_id=? AND del_flag=0", tenantId);
        long success = count("SELECT COUNT(*) FROM agt_run WHERE tenant_id=? AND del_flag=0 AND state='SUCCESS'", tenantId);
        long tokens = count("SELECT COALESCE(SUM(prompt_tokens+completion_tokens),0) FROM agt_token_usage WHERE tenant_id=?", tenantId);
        double cost = jdbc.queryForObject("SELECT COALESCE(SUM(cost_amount),0) FROM agt_token_usage WHERE tenant_id=?", Double.class, tenantId);
        long users = count("SELECT COUNT(*) FROM sys_user WHERE tenant_id=? AND del_flag=0 AND status=1", tenantId);
        long pending = count("SELECT COUNT(*) FROM sys_approval WHERE tenant_id=? AND del_flag=0 AND state='PENDING'", tenantId);
        long risks = count("SELECT COUNT(*) FROM agt_risk_hit WHERE tenant_id=? AND del_flag=0", tenantId);

        // 生成完整七日序列，无用量的日期补零，并按从旧到新排列。
        List<Map<String, Object>> trend = new ArrayList<>();
        for (int i = 6; i >= 0; i--) {
            LocalDate date = LocalDate.now().minusDays(i);
            Map<String, Object> point = jdbc.queryForMap("""
                    SELECT COALESCE(SUM(prompt_tokens+completion_tokens),0) tokens,
                           COALESCE(SUM(cost_amount),0) cost,
                           COUNT(*) runs
                    FROM agt_token_usage WHERE tenant_id=? AND stat_date=?
                    """, tenantId, date.toString());
            trend.add(Map.of("date", date.toString(), "tokens", ((Number) point.get("tokens")).longValue(),
                    "cost", ((Number) point.get("cost")).doubleValue(), "runs", ((Number) point.get("runs")).longValue()));
        }
        // LEFT JOIN 保留空闲应用；生产报表应先聚合两张事实表，避免笛卡尔放大。
        List<Map<String, Object>> ranking = jdbc.queryForList("""
                SELECT a.app_id, a.app_name, COUNT(r.run_id) runs,
                       COALESCE(SUM(u.prompt_tokens+u.completion_tokens),0) tokens
                FROM agt_app a LEFT JOIN agt_run r ON r.app_id=a.app_id AND r.del_flag=0
                LEFT JOIN agt_token_usage u ON u.app_id=a.app_id AND u.del_flag=0
                WHERE a.tenant_id=? AND a.del_flag=0 GROUP BY a.app_id,a.app_name ORDER BY runs DESC
                """, tenantId);
        List<Map<String, Object>> alerts = jdbc.queryForList("""
                SELECT 'approval' type, '待处理审批' title, CAST(COUNT(*) AS VARCHAR) metric_value, 'normal' level
                FROM sys_approval WHERE tenant_id=? AND state='PENDING' AND del_flag=0
                UNION ALL
                SELECT 'risk' type, '风控命中' title, CAST(COUNT(*) AS VARCHAR) metric_value, 'warning' level
                FROM agt_risk_hit WHERE tenant_id=? AND del_flag=0
                UNION ALL
                SELECT 'task' type, '运行中长任务' title, CAST(COUNT(*) AS VARCHAR) metric_value, 'info' level
                FROM agt_workflow_task WHERE tenant_id=? AND state='RUNNING' AND del_flag=0
                """, tenantId, tenantId, tenantId);
        Map<String, Object> quota = jdbc.queryForMap("SELECT monthly_token_limit,used_tokens,qps_limit,concurrent_run_limit FROM sys_tenant_quota WHERE tenant_id=? AND scope_level='TENANT' AND del_flag=0 ORDER BY quota_id LIMIT 1", tenantId);

        return ApiResponse.ok(Map.of(
                "stats", Map.of("publishedApps", apps, "sessions", sessions, "runs", runs,
                        "successRate", runs == 0 ? 100.0 : Math.round(success * 10000.0 / runs) / 100.0,
                        "tokens", tokens, "cost", cost, "activeUsers", users, "pendingApprovals", pending, "riskHits", risks),
                "trend", trend, "ranking", ranking, "alerts", alerts, "quota", quota,
                // 仅基线展示状态；生产应从 Actuator/SkyWalking 探针获取真实值。
                "systemHealth", Map.of("api", "UP", "database", "UP", "modelGateway", "UP", "mcpHub", "UP", "rag", "DEGRADED")));
    }

    /** 执行内部计数/求和查询，并将 SQL NULL 规范为 JSON 中的 0。 */
    private long count(String sql, long tenantId) {
        Long value = jdbc.queryForObject(sql, Long.class, tenantId);
        return value == null ? 0 : value;
    }
}
