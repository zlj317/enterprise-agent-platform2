package com.railway.agent.audit.controller;

import com.railway.agent.audit.service.AuditSecurityService;
import com.railway.agent.audit.vo.RiskRuleTestVO;
import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.PageResult;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** 治理页审计、风控和灾备兼容接口；安全域既有 /security 契约保持不变。 */
@RestController
@RequestMapping("/api/v1/governance")
public class GovernanceController {
    /** 审计与安全领域服务。 */
    private final AuditSecurityService security;

    /** 注入安全领域服务。 */
    public GovernanceController(AuditSecurityService security) {
        this.security = security;
    }

    /** 返回 snake_case 审计分页，兼容单体治理表格字段。 */
    @GetMapping("/audit")
    public ApiResponse<PageResult<Map<String, Object>>> audit(@RequestParam(required = false) String action,
                                                              @RequestParam(required = false) Long userId,
                                                              @RequestParam(required = false) String resourceType,
                                                              @RequestParam(defaultValue = "1") int page,
                                                              @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(security.compatibleAuditPage(CallContextHolder.current(), action, userId,
                resourceType, page, size));
    }

    /** 校验租户审计哈希链。 */
    @GetMapping("/audit/verify")
    public ApiResponse<Map<String, Object>> verify() {
        return ApiResponse.ok(security.verify(CallContextHolder.current()));
    }

    /** 导出带 UTF-8 BOM 的 CSV，保证 Excel 正确显示中文。 */
    @GetMapping("/audit/export")
    public ResponseEntity<byte[]> export() {
        byte[] content = ("\ufeff" + security.export(CallContextHolder.current()))
                .getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=audit-log.csv")
                .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8")).body(content);
    }

    /** 幂等测试候选风控规则，不写入命中历史。 */
    @PostMapping("/risk-rules/test")
    public ApiResponse<Map<String, Object>> testRisk(@Valid @RequestBody RiskRuleTestVO request,
                                                     @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return ApiResponse.ok(security.testGovernanceRule(CallContextHolder.current(), request, key));
    }

    /** 幂等执行模拟灾备演练并返回更新后的计划。 */
    @PostMapping("/dr/{planId}/drill")
    public ApiResponse<Map<String, Object>> drill(@PathVariable long planId,
                                                  @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return ApiResponse.ok(security.drill(CallContextHolder.current(), planId, key));
    }
}
