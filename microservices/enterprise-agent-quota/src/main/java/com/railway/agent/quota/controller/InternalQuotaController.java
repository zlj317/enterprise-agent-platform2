package com.railway.agent.quota.controller;

import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.quota.service.QuotaService;
import com.railway.agent.quota.vo.QuotaReleaseVO;
import com.railway.agent.quota.vo.QuotaReservationVO;
import com.railway.agent.quota.vo.QuotaReserveVO;
import com.railway.agent.quota.vo.QuotaSettlementResultVO;
import com.railway.agent.quota.vo.QuotaSettlementVO;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Agent Core 专用内部配额 API；仅接受已签名的服务间调用。 */
@RestController
@RequestMapping("/internal/quota")
public class InternalQuotaController {
    /** 配额领域服务。 */
    private final QuotaService quotas;

    /** 注入配额服务。 */
    public InternalQuotaController(QuotaService quotas) {
        this.quotas = quotas;
    }

    /** 模型调用前预占预算。 */
    @PostMapping("/reserve")
    public QuotaReservationVO reserve(@Valid @RequestBody QuotaReserveVO request) {
        return quotas.reserve(CallContextHolder.current(), request);
    }

    /** 模型完成后结算实际用量。 */
    @PostMapping("/settle")
    public QuotaSettlementResultVO settle(@Valid @RequestBody QuotaSettlementVO request) {
        return quotas.settle(CallContextHolder.current(), request);
    }

    /** 运行失败或取消后释放预占。 */
    @PostMapping("/release")
    public QuotaSettlementResultVO release(@Valid @RequestBody QuotaReleaseVO request) {
        return quotas.release(CallContextHolder.current(), request);
    }
}
