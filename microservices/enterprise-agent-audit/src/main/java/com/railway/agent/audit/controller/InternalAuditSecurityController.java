package com.railway.agent.audit.controller;

import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.audit.service.AuditSecurityService;
import com.railway.agent.audit.vo.AuditRecordVO;
import com.railway.agent.audit.vo.RiskDecisionVO;
import com.railway.agent.audit.vo.RiskInspectVO;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 安全域内部接口，供 Agent Core 和其他签名服务调用。 */
@RestController
@RequestMapping("/internal")
public class InternalAuditSecurityController {
    /** 安全领域服务。 */
    private final AuditSecurityService security;

    /** 注入安全服务。 */
    public InternalAuditSecurityController(AuditSecurityService security) {
        this.security = security;
    }

    /** 执行输入或输出风控。 */
    @PostMapping("/risks/inspect")
    public RiskDecisionVO inspect(@Valid @RequestBody RiskInspectVO request) {
        return security.inspect(CallContextHolder.current(), request);
    }

    /** 向调度域提供合规和灾备分组，避免报表服务直查安全域表。 */
    @GetMapping("/audit/governance-summary")
    public Map<String, Object> governanceSummary() {
        return security.governanceSummary(CallContextHolder.current());
    }

    /** 追加一条审计事件。 */
    @PostMapping("/audit/record")
    public Map<String, Object> record(@Valid @RequestBody AuditRecordVO request) {
        return Map.of("logId", security.record(CallContextHolder.current(), request));
    }
}
