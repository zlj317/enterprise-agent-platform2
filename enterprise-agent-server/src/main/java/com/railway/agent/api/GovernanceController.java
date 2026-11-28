package com.railway.agent.api;

import com.railway.agent.common.*;
import com.railway.agent.security.AuthUser;
import com.railway.agent.service.GovernanceService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** 审批、审计、账单、运维和集成测试的管理 HTTP 门面。 */
@RestController
@RequestMapping("/api/v1/governance")
public class GovernanceController {
    /** 应用动作级授权和租户级治理业务规则。 */
    private final GovernanceService governance;
    /** 对重试的管理写操作和外部副作用返回缓存结果。 */
    private final IdempotencyService idempotency;

    /** 注入治理行为和幂等保护。 */
    public GovernanceController(GovernanceService governance, IdempotencyService idempotency) {
        this.governance = governance;
        this.idempotency = idempotency;
    }

    /** 批准或拒绝待处理请求，并应用配置的授权/过期效果。 */
    @PostMapping("/approvals/{approvalId}/decision")
    public ApiResponse<Map<String, Object>> decide(@AuthenticationPrincipal AuthUser user, @PathVariable long approvalId,
            @RequestBody ApprovalDecisionRequest request, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":approval:" + approvalId + ":" + key,
                () -> governance.handleApproval(user, approvalId, request.action(), request.comment())));
    }

    /** 返回可筛选、可分页的租户审计视图。 */
    @GetMapping("/audit")
    public ApiResponse<PageResult<Map<String, Object>>> audit(@AuthenticationPrincipal AuthUser user,
            @RequestParam(required = false) String action, @RequestParam(required = false) Long userId,
            @RequestParam(required = false) String resourceType, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(governance.auditPage(user, action, userId, resourceType, page, size));
    }

    /** 重算租户哈希链并报告第一条完整性失败。 */
    @GetMapping("/audit/verify")
    public ApiResponse<Map<String, Object>> verify(@AuthenticationPrincipal AuthUser user) {
        return ApiResponse.ok(governance.verifyAudit(user));
    }

    /** 导出 UTF-8 CSV 审计记录，并添加 BOM 保证 Excel 中文显示。 */
    @GetMapping("/audit/export")
    public ResponseEntity<byte[]> exportAudit(@AuthenticationPrincipal AuthUser user) {
        // BOM 属于响应字节，不由服务层 CSV 内容携带。
        byte[] content = ("\ufeff" + governance.auditCsv(user)).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=audit-log.csv")
                .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8")).body(content);
    }

    /** 返回租户 Token/QPS/并发限制和当前持久化用量。 */
    @GetMapping("/quota")
    public ApiResponse<Map<String, Object>> quota(@AuthenticationPrincipal AuthUser user) {
        return ApiResponse.ok(governance.quota(user));
    }

    /** 按应用、模型和日期聚合近期用量。 */
    @GetMapping("/usage")
    public ApiResponse<Map<String, Object>> usage(@AuthenticationPrincipal AuthUser user,
            @RequestParam(defaultValue = "30") int days) {
        return ApiResponse.ok(governance.usage(user, days));
    }

    /** 为请求月份生成确定性账单。 */
    @PostMapping("/bills/generate")
    public ApiResponse<Map<String, Object>> bills(@AuthenticationPrincipal AuthUser user,
            @RequestBody BillRequest request, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":bill:generate:" + request.month() + ":" + key,
                () -> governance.generateBills(user, request.month())));
    }

    /** 对固定治理生命周期表执行保留/清理检查。 */
    @PostMapping("/lifecycle/run")
    public ApiResponse<Map<String, Object>> lifecycle(@AuthenticationPrincipal AuthUser user,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":lifecycle:run:" + key, () -> governance.runLifecycle(user)));
    }

    /** 执行基线容灾模拟，并记录演示耗时和 RPO/RTO。 */
    @PostMapping("/dr/{planId}/drill")
    public ApiResponse<Map<String, Object>> drill(@AuthenticationPrincipal AuthUser user, @PathVariable long planId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":dr:drill:" + planId + ":" + key,
                () -> governance.drill(user, planId)));
    }

    /** 向已配置 Webhook 端点发送受控测试通知。 */
    @PostMapping("/webhooks/{webhookId}/test")
    public ApiResponse<Map<String, Object>> webhook(@AuthenticationPrincipal AuthUser user, @PathVariable long webhookId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":webhook:test:" + webhookId + ":" + key,
                () -> governance.testWebhook(user, webhookId)));
    }

    /** 返回治理总览页所需的报表聚合。 */
    @GetMapping("/reports/overview")
    public ApiResponse<Map<String, Object>> report(@AuthenticationPrincipal AuthUser user) {
        return ApiResponse.ok(governance.report(user));
    }

    /** 通过一个已配置模型运行测试 Prompt，验证连通性和配置。 */
    @PostMapping("/models/{modelId}/test")
    public ApiResponse<Map<String, Object>> testModel(@AuthenticationPrincipal AuthUser user, @PathVariable long modelId,
            @RequestBody TestPromptRequest request, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":model:test:" + modelId + ":" + key,
                () -> governance.testModel(user, modelId, request.prompt())));
    }

    /** 通过 Agent 运行相同的权限/限流/熔断路径调用受控工具。 */
    @PostMapping("/tools/invoke")
    public ApiResponse<Map<String, Object>> invokeTool(@AuthenticationPrincipal AuthUser user,
            @RequestBody ToolInvokeRequest request, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":tool:invoke:" + request.code() + ":" + key,
                () -> governance.invokeTool(user, request.code(), request.arguments())));
    }

    /** 探测一个 MCP 服务配置的健康端点。 */
    @PostMapping("/mcp/servers/{serverId}/health")
    public ApiResponse<Map<String, Object>> health(@AuthenticationPrincipal AuthUser user, @PathVariable long serverId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":mcp:health:" + serverId + ":" + key,
                () -> governance.toolHealth(user, serverId)));
    }

    /** 请求服务工具列表，并将发现的元数据 upsert 到本地注册表。 */
    @PostMapping("/mcp/servers/{serverId}/discover")
    public ApiResponse<List<Map<String, Object>>> discover(@AuthenticationPrincipal AuthUser user, @PathVariable long serverId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":mcp:discover:" + serverId + ":" + key,
                () -> governance.discoverTools(user, serverId)));
    }

    /** 使用候选风控规则测试示例内容，不保存规则。 */
    @PostMapping("/risk-rules/test")
    public ApiResponse<Map<String, Object>> testRisk(@AuthenticationPrincipal AuthUser user,
            @RequestBody RiskTestRequest request, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":risk:test:" + key,
                () -> governance.testRisk(user, request.pattern(), request.action(), request.content())));
    }

    /** 管理变更或出站测试调用前必须提供幂等 key。 */
    private void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
    }

    /** 审核决定及随审批保存的可选理由。 */
    public record ApprovalDecisionRequest(String action, String comment) {}
    /** 管理界面传入的账单月份。 */
    public record BillRequest(String month) {}
    /** 非生产模型连通性测试使用的 Prompt 文本。 */
    public record TestPromptRequest(String prompt) {}
    /** 已注册工具编码和 JSON 兼容参数对象。 */
    public record ToolInvokeRequest(String code, Map<String, Object> arguments) {}
    /** 风控规则试运行所需的候选正则/动作和示例文本。 */
    public record RiskTestRequest(String pattern, String action, String content) {}
}
