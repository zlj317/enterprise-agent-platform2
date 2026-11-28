package com.railway.agent.quota.controller;

import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.quota.service.QuotaService;
import com.railway.agent.quota.vo.BillGenerateVO;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 治理页月度账单兼容接口；账单事实仍只由配额域写入。 */
@RestController
@RequestMapping("/api/v1/governance")
public class GovernanceBillingController {
    /** 配额领域服务。 */
    private final QuotaService quotas;

    /** 注入配额领域服务。 */
    public GovernanceBillingController(QuotaService quotas) {
        this.quotas = quotas;
    }

    /** 幂等重算指定月份账单，响应 generated 表示实际生成的用量分组数。 */
    @PostMapping("/bills/generate")
    public ApiResponse<Map<String, Object>> generate(@Valid @RequestBody BillGenerateVO request,
                                                     @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return ApiResponse.ok(quotas.generateBills(CallContextHolder.current(), request.month(), key));
    }
}
