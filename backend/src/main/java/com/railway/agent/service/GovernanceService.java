package com.railway.agent.service;

import com.railway.agent.common.*;
import com.railway.agent.security.AuditService;
import com.railway.agent.security.AuthUser;
import com.railway.agent.security.PermissionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 管理治理门面：覆盖审批、审计、配额报表、计费、生命周期、
 * 灾备模拟、集成和诊断测试。
 *
 * <p>修订设计会把这些职责拆分为独立服务。当前模块化单体门面集中保留现有契约，
 * 同时把领域校验委托给各协作者。</p>
 */
@Service
public class GovernanceService {
    /** 审批、审计投影、用量、策略和集成状态的关系型数据源。 */
    private final JdbcTemplate jdbc;
    /** 每次操作前强制执行管理权限码。 */
    private final PermissionService permissions;
    /** 校验哈希链并记录治理操作。 */
    private final AuditService audit;
    /** 为用量和报表响应提供权威配额快照。 */
    private final QuotaService quota;
    /** 通过供应商网关执行模型连通性测试。 */
    private final ModelGatewayService modelGateway;
    /** 执行受治理的工具测试、发现和健康检查。 */
    private final ToolService tools;
    /** 不启动 Agent 运行，直接评估风控规则测试载荷。 */
    private final RiskService risk;
    /** 序列化出站 Webhook JSON。 */
    private final ObjectMapper objectMapper;
    /** 较短连接超时防止管理测试因不可达主机而一直挂起。 */
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    /** 注入所有治理协作者；门面不重复实现领域策略。 */
    public GovernanceService(JdbcTemplate jdbc, PermissionService permissions, AuditService audit, QuotaService quota,
                             ModelGatewayService modelGateway, ToolService tools, RiskService risk, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.permissions = permissions;
        this.audit = audit;
        this.quota = quota;
        this.modelGateway = modelGateway;
        this.tools = tools;
        this.risk = risk;
        this.objectMapper = objectMapper;
    }

    /** 批准或拒绝一条待处理申请，并将临时工具授权实体化。 */
    public Map<String, Object> handleApproval(AuthUser user, long approvalId, String action, String comment) {
        permissions.require(user, "sys:approval:handle");
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM sys_approval WHERE approval_id=? AND tenant_id=? AND del_flag=0",
                approvalId, user.tenantId());
        if (rows.isEmpty()) {
            throw ApiException.notFound("Approval not found");
        }
        Map<String, Object> approval = rows.get(0);
        // 只有 PENDING 申请可以流转；重复点击返回 409，避免重复授权。
        if (!"PENDING".equals(approval.get("state"))) {
            throw ApiException.conflict("Approval has already been processed");
        }
        if (!"APPROVE".equalsIgnoreCase(action) && !"REJECT".equalsIgnoreCase(action)) {
            throw ApiException.badRequest("Approval action must be APPROVE or REJECT");
        }
        String normalized = "APPROVE".equalsIgnoreCase(action) ? "APPROVED" : "REJECTED";
        LocalDateTime now = LocalDateTime.now();
        // 先持久化审批决定，再创建对应的授权副作用。
        jdbc.update("UPDATE sys_approval SET state=?,finish_time=?,update_time=? WHERE approval_id=? AND tenant_id=?",
                normalized, now, now, approvalId, user.tenantId());
        // 完成首个未回答节点；多节点路由属于后续生产扩展。
        jdbc.update("UPDATE sys_approval_node SET action=?,comment=?,action_time=?,update_time=? WHERE approval_id=? AND tenant_id=? AND action IS NULL",
                action.toUpperCase(Locale.ROOT), comment, now, now, approvalId, user.tenantId());
        if ("APPROVED".equals(normalized) && "TOOL_GRANT".equals(approval.get("biz_type"))) {
            // 批准后的工具访问是临时授权，最长七天。
            long grantId = SnowflakeId.next();
            jdbc.update("""
                    INSERT INTO sys_tool_grant(grant_id,tenant_id,user_id,tool_code,grant_type,start_time,expire_time,
                    approval_id,status,create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,'TEMP',?,?,?,1,?,?,?,0)
                    """, grantId, user.tenantId(), approval.get("applicant_id"), approval.get("target_id"), now,
                    now.plusDays(7), approvalId, now, now, user.userId());
        }
        audit.record(user, "APPROVAL_" + normalized, "APPROVAL", String.valueOf(approvalId), Map.of("comment", comment == null ? "" : comment));
        return jdbc.queryForMap("SELECT * FROM sys_approval WHERE approval_id=? AND tenant_id=?", approvalId, user.tenantId());
    }

    /** 返回经过过滤、租户隔离且页大小有界的审计分页。 */
    public PageResult<Map<String, Object>> auditPage(AuthUser user, String action, Long userId, String resourceType, int page, int size) {
        permissions.require(user, "audit:log:query");
        int safeSize = Math.min(Math.max(size, 1), 500);
        int safePage = Math.max(page, 1);
        StringBuilder where = new StringBuilder("tenant_id=? AND del_flag=0");
        List<Object> params = new ArrayList<>();
        params.add(user.tenantId());
        if (action != null && !action.isBlank()) {
            where.append(" AND action=?");
            params.add(action);
        }
        if (userId != null) {
            where.append(" AND user_id=?");
            params.add(userId);
        }
        if (resourceType != null && !resourceType.isBlank()) {
            where.append(" AND resource_type=?");
            params.add(resourceType);
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM agt_audit_log WHERE " + where, Long.class, params.toArray());
        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(safeSize);
        pageParams.add((safePage - 1) * safeSize);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_audit_log WHERE " + where
                + " ORDER BY create_time DESC,log_id DESC LIMIT ? OFFSET ?", pageParams.toArray());
        return new PageResult<>(rows, total == null ? 0 : total, safePage, safeSize);
    }

    /** 重新计算租户审计哈希链，并报告首个完整性失败点。 */
    public Map<String, Object> verifyAudit(AuthUser user) {
        permissions.require(user, "audit:log:query");
        return audit.verify(user.tenantId());
    }

    /** 按 RFC 风格 CSV 引号规则导出最多五万条审计记录，并记录导出操作。 */
    public String auditCsv(AuthUser user) {
        permissions.require(user, "audit:log:export");
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_audit_log WHERE tenant_id=? AND del_flag=0 ORDER BY create_time,log_id LIMIT 50000",
                user.tenantId());
        StringBuilder csv = new StringBuilder("log_id,user_id,action,resource_type,resource_id,source,ip,create_time,prev_hash,cur_hash\r\n");
        for (Map<String, Object> row : rows) {
            csv.append(csv(row.get("log_id"))).append(',').append(csv(row.get("user_id"))).append(',')
                    .append(csv(row.get("action"))).append(',').append(csv(row.get("resource_type"))).append(',')
                    .append(csv(row.get("resource_id"))).append(',').append(csv(row.get("source"))).append(',')
                    .append(csv(row.get("ip"))).append(',').append(csv(row.get("create_time"))).append(',')
                    .append(csv(row.get("prev_hash"))).append(',').append(csv(row.get("cur_hash"))).append("\r\n");
        }
        String watermark = "AUDIT-" + user.tenantId() + "-" + System.currentTimeMillis();
        jdbc.update("""
                INSERT INTO sys_export_log(log_id,tenant_id,user_id,resource_type,watermark_no,file_name,ip,data_level,
                create_time,update_time,create_by,del_flag) VALUES(?,?,?,'AUDIT',?,?, '127.0.0.1','INTERNAL',?,?,?,0)
                """, SnowflakeId.next(), user.tenantId(), user.userId(), watermark,
                "audit-" + LocalDate.now() + ".csv", LocalDateTime.now(), LocalDateTime.now(), user.userId());
        audit.record(user, "AUDIT_EXPORT", "AUDIT", watermark, Map.of("rows", rows.size()));
        return csv.toString();
    }

    /** 返回当前租户配额配置和实时运行数。 */
    public Map<String, Object> quota(AuthUser user) {
        permissions.require(user, "usage:view");
        return quota.snapshot(user);
    }

    /** 按天、模型和应用汇总最多九十天的 Token 用量。 */
    public Map<String, Object> usage(AuthUser user, int days) {
        permissions.require(user, "usage:view");
        int safeDays = Math.max(1, Math.min(days, 90));
        List<Map<String, Object>> daily = jdbc.queryForList("""
                SELECT stat_date,SUM(prompt_tokens) prompt_tokens,SUM(completion_tokens) completion_tokens,SUM(cost_amount) cost
                FROM agt_token_usage WHERE tenant_id=? AND del_flag=0 AND stat_date>=?
                GROUP BY stat_date ORDER BY stat_date
                """, user.tenantId(), LocalDate.now().minusDays(safeDays - 1).toString());
        // 模型聚合按 Token 总量确定性降序排列。
        List<Map<String, Object>> byModel = jdbc.queryForList("""
                SELECT model_code,SUM(prompt_tokens+completion_tokens) tokens,SUM(cost_amount) cost,COUNT(*) runs
                FROM agt_token_usage WHERE tenant_id=? AND del_flag=0 GROUP BY model_code ORDER BY tokens DESC
                """, user.tenantId());
        List<Map<String, Object>> byApp = jdbc.queryForList("""
                SELECT a.app_id,a.app_name,SUM(u.prompt_tokens+u.completion_tokens) tokens,SUM(u.cost_amount) cost
                FROM agt_token_usage u JOIN agt_app a ON a.app_id=u.app_id WHERE u.tenant_id=? AND u.del_flag=0
                GROUP BY a.app_id,a.app_name ORDER BY tokens DESC
                """, user.tenantId());
        return Map.of("daily", daily, "byModel", byModel, "byApp", byApp, "quota", quota.snapshot(user));
    }

    /** 为指定 YYYY-MM 月份的每个应用/模型组合创建一条 OPEN 账单。 */
    public Map<String, Object> generateBills(AuthUser user, String month) {
        permissions.require(user, "budget:manage");
        String targetMonth = month == null || month.isBlank() ? LocalDate.now().toString().substring(0, 7) : month;
        List<Map<String, Object>> groups = jdbc.queryForList("""
                SELECT app_id,model_code,SUM(prompt_tokens) prompt_tokens,SUM(completion_tokens) completion_tokens,SUM(cost_amount) amount
                FROM agt_token_usage WHERE tenant_id=? AND del_flag=0 AND stat_date LIKE ? GROUP BY app_id,model_code
                """, user.tenantId(), targetMonth + "%");
        for (Map<String, Object> group : groups) {
            jdbc.update("""
                    INSERT INTO sys_bill(bill_id,tenant_id,app_id,model_code,stat_month,prompt_tokens,completion_tokens,
                    amount,status,create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,?,?,?,?,'OPEN',?,?,?,0)
                    """, SnowflakeId.next(), user.tenantId(), group.get("app_id"), group.get("model_code"), targetMonth,
                    group.get("prompt_tokens"), group.get("completion_tokens"), group.get("amount"),
                    LocalDateTime.now(), LocalDateTime.now(), user.userId());
        }
        audit.record(user, "BILL_GENERATE", "BILLING", targetMonth, Map.of("groups", groups.size()));
        return Map.of("month", targetMonth, "generated", groups.size());
    }

    /** 按各启用中的保留策略软删除超期资源。 */
    public Map<String, Object> runLifecycle(AuthUser user) {
        permissions.require(user, "lifecycle:manage");
        List<Map<String, Object>> policies = jdbc.queryForList("SELECT * FROM sys_lifecycle_policy WHERE tenant_id=? AND status=1 AND del_flag=0", user.tenantId());
        int affected = 0;
        for (Map<String, Object> policy : policies) {
            String type = String.valueOf(policy.get("resource_type"));
            String table = switch (type) {
                case "SESSION" -> "agt_session";
                case "STEP" -> "agt_step";
                case "MEMORY" -> "agt_memory";
                case "DOCUMENT" -> "kb_document";
                case "MESSAGE" -> "agt_message";
                case "RUN" -> "agt_run";
                default -> null;
            };
            if (table == null) {
                continue;
            }
            // 表名只能来自这个固定 switch，绝不来自请求数据。
            String dateColumn = "SESSION".equals(type) ? "last_active_time" : "create_time";
            int count = jdbc.update("UPDATE " + table + " SET del_flag=1,update_time=CURRENT_TIMESTAMP WHERE tenant_id=? AND del_flag=0 AND "
                    + dateColumn + "<?", user.tenantId(), LocalDateTime.now().minusDays(((Number) policy.get("retention_days")).longValue()));
            jdbc.update("UPDATE sys_lifecycle_policy SET affected_count=affected_count+?,last_run_time=?,next_run_time=?,update_time=? WHERE policy_id=?",
                    count, LocalDateTime.now(), LocalDateTime.now().plusDays(1), LocalDateTime.now(), policy.get("policy_id"));
            jdbc.update("""
                    INSERT INTO kb_archive_log(archive_id,tenant_id,resource_type,resource_id,action,reason,operator_id,
                    create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,'PURGE',?,?,?,?,?,0)
                    """, SnowflakeId.next(), user.tenantId(), type, policy.get("policy_id"),
                    "Retention policy execution", user.userId(), LocalDateTime.now(), LocalDateTime.now(), user.userId());
            affected += count;
        }
        audit.record(user, "LIFECYCLE_RUN", "LIFECYCLE", "all", Map.of("affected", affected));
        return Map.of("affected", affected, "policies", policies.size());
    }

    /** 在模拟模式下将灾备演练标记为通过；不会实际切换基础设施。 */
    public Map<String, Object> drill(AuthUser user, long planId) {
        permissions.require(user, "dr:manage");
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM sys_dr_plan WHERE plan_id=? AND tenant_id=? AND del_flag=0", planId, user.tenantId());
        if (rows.isEmpty()) {
            throw ApiException.notFound("Disaster recovery plan not found");
        }
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("UPDATE sys_dr_plan SET status='READY',last_drill_time=?,drill_result='PASSED',update_time=? WHERE plan_id=?",
                now, now, planId);
        audit.record(user, "DR_DRILL", "DR_PLAN", String.valueOf(planId), Map.of("result", "PASSED", "mode", "SIMULATION"));
        return jdbc.queryForMap("SELECT * FROM sys_dr_plan WHERE plan_id=? AND tenant_id=?", planId, user.tenantId());
    }

    /** 向已配置 Webhook 发送签名测试事件，并更新投递计数。 */
    public Map<String, Object> testWebhook(AuthUser user, long webhookId) {
        permissions.require(user, "integration:manage");
        Map<String, Object> webhook = jdbc.queryForMap("SELECT * FROM sys_webhook WHERE webhook_id=? AND tenant_id=? AND del_flag=0", webhookId, user.tenantId());
        boolean success = true;
        int status = 200;
        if (!String.valueOf(webhook.get("url")).contains("example")) {
            try {
                // 示例 URL 按模拟成功处理，避免演示数据触发真实外部调用。
                String body = objectMapper.writeValueAsString(Map.of("event", "webhook.test", "tenantId", user.tenantId(), "timestamp", LocalDateTime.now().toString()));
                HttpRequest request = HttpRequest.newBuilder(URI.create(String.valueOf(webhook.get("url"))))
                        .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                        .header("X-Webhook-Secret", String.valueOf(webhook.get("secret")))
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build();
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                status = response.statusCode();
                // 任何非 5xx 响应都证明已投递；4xx 也表示请求到达接收方。
                success = status < 500;
            } catch (Exception ex) {
                success = false;
                status = 0;
            }
        }
        jdbc.update("UPDATE sys_webhook SET success_count=success_count+?,failed_count=failed_count+?,last_delivery_time=?,update_time=? WHERE webhook_id=?",
                success ? 1 : 0, success ? 0 : 1, LocalDateTime.now(), LocalDateTime.now(), webhookId);
        audit.record(user, "WEBHOOK_TEST", "WEBHOOK", String.valueOf(webhookId), Map.of("success", success, "status", status));
        return Map.of("success", success, "status", status, "webhookId", webhookId);
    }

    /** 根据租户级数量、合规、灾备和用量构建治理报表。 */
    public Map<String, Object> report(AuthUser user) {
        permissions.require(user, "report:view");
        Map<String, Object> counts = jdbc.queryForMap("""
                SELECT (SELECT COUNT(*) FROM agt_app WHERE tenant_id=? AND del_flag=0) apps,
                       (SELECT COUNT(*) FROM agt_run WHERE tenant_id=? AND del_flag=0) runs,
                       (SELECT COUNT(*) FROM sys_user WHERE tenant_id=? AND del_flag=0) users,
                       (SELECT COUNT(*) FROM sys_approval WHERE tenant_id=? AND del_flag=0 AND state='PENDING') pendingApprovals,
                       (SELECT COUNT(*) FROM agt_risk_hit WHERE tenant_id=? AND del_flag=0) riskHits,
                       (SELECT COALESCE(AVG(final_score),0) FROM agt_eval_result WHERE tenant_id=? AND del_flag=0) evalScore
                """, user.tenantId(), user.tenantId(), user.tenantId(), user.tenantId(), user.tenantId(), user.tenantId());
        List<Map<String, Object>> compliance = jdbc.queryForList("SELECT status,COUNT(*) count FROM sys_compliance_item WHERE tenant_id=? AND del_flag=0 GROUP BY status", user.tenantId());
        List<Map<String, Object>> dr = jdbc.queryForList("SELECT status,drill_result,COUNT(*) count FROM sys_dr_plan WHERE tenant_id=? AND del_flag=0 GROUP BY status,drill_result", user.tenantId());
        return Map.of("counts", counts, "compliance", compliance, "disasterRecovery", dr, "usage", usage(user, 30));
    }

    /** 通过 Agent 执行使用的同一网关运行模型连通性提示。 */
    public Map<String, Object> testModel(AuthUser user, long modelId, String prompt) {
        permissions.require(user, "model:manage");
        return modelGateway.test(modelId, user.tenantId(), prompt == null ? "请回复连接正常" : prompt);
    }

    /** 从管理控制台调用工具，无需 Agent 运行 ID。 */
    public Map<String, Object> invokeTool(AuthUser user, String code, Map<String, Object> arguments) {
        permissions.require(user, "tool:manage");
        ToolService.ToolResult result = tools.invoke(user, code, arguments == null ? Map.of() : arguments, null, null);
        if (result.output() instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> output = new LinkedHashMap<>((Map<String, Object>) map);
            return output;
        }
        return Map.of("output", result.output());
    }

    /** 探测一个 MCP 服务，并持久化其健康和心跳状态。 */
    public Map<String, Object> toolHealth(AuthUser user, long serverId) {
        permissions.require(user, "tool:manage");
        return tools.health(serverId, user.tenantId());
    }

    /** 列出注册到租户所有 MCP 服务的工具。 */
    public List<Map<String, Object>> discoverTools(AuthUser user, long serverId) {
        permissions.require(user, "tool:manage");
        return tools.discover(serverId, user.tenantId());
    }

    /** 使用示例内容测试风控正则和动作，不持久化命中记录。 */
    public Map<String, Object> testRisk(AuthUser user, String pattern, String action, String content) {
        permissions.require(user, "risk:rule:manage");
        return risk.testRule(pattern, action, content);
    }

    /** 为每个 CSV 字段加引号，并将内部引号加倍，防止列格式损坏。 */
    private String csv(Object value) {
        String text = value == null ? "" : String.valueOf(value);
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }
}
