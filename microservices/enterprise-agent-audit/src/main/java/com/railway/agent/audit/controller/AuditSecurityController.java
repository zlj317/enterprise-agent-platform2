package com.railway.agent.audit.controller;

import com.railway.agent.audit.service.AuditSecurityService;
import com.railway.agent.audit.vo.AuditPageVO;
import com.railway.agent.audit.vo.RiskRuleTestVO;
import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContextHolder;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 审计与风控管理接口。 */
@RestController
@RequestMapping("/api/v1/security")
public class AuditSecurityController {
    /** 安全领域服务。 */
    private final AuditSecurityService security;

    /** 注入安全服务。 */
    public AuditSecurityController(AuditSecurityService security) {
        this.security = security;
    }

    /** 分页查询审计日志。 */
    @GetMapping("/audits")
    public ApiResponse<AuditPageVO> audits(@RequestParam(required = false) String action,
                                           @RequestParam(required = false) Long userId,
                                           @RequestParam(required = false) String resourceType,
                                           @RequestParam(defaultValue = "1") int page,
                                           @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(security.page(CallContextHolder.current(), action, userId, resourceType, page, size));
    }

    /** 校验审计哈希链。 */
    @GetMapping("/audits/verify")
    public ApiResponse<Map<String, Object>> verify() {
        return ApiResponse.ok(security.verify(CallContextHolder.current()));
    }

    /** 导出审计 CSV。 */
    @GetMapping("/audits/export")
    public ResponseEntity<String> export() {
        String csv = security.export(CallContextHolder.current());
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"audit.csv\"").contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
                .body(csv);
    }

    /** 测试风控规则，不写命中历史。 */
    @PostMapping("/risk-rules/test")
    public ApiResponse<Map<String, Object>> testRisk(@Valid @RequestBody RiskRuleTestVO request) {
        return ApiResponse.ok(security.testRule(CallContextHolder.current(), request));
    }
}
