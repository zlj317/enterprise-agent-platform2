package com.railway.agent.quota.controller;

import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.quota.service.QuotaService;
import com.railway.agent.quota.vo.QuotaSnapshotVO;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 配额和账单的对外只读 API；所有租户条件来自认证上下文。 */
@RestController
@RequestMapping("/api/v1/quota")
public class QuotaController {
    /** 配额领域服务。 */
    private final QuotaService quotas;

    /** 注入配额服务。 */
    public QuotaController(QuotaService quotas) {
        this.quotas = quotas;
    }

    /** 返回当前租户配额、预留 Token 和活跃运行数。 */
    @GetMapping("/snapshot")
    public ApiResponse<QuotaSnapshotVO> snapshot() {
        CallContext context = CallContextHolder.current();
        return ApiResponse.ok(quotas.snapshot(context));
    }

    /** 按月份查询账单；未传月份时返回最近 500 条。 */
    @GetMapping("/bills")
    public ApiResponse<List<Map<String, Object>>> bills(@RequestParam(required = false) String month) {
        return ApiResponse.ok(quotas.bills(CallContextHolder.current(), month));
    }

    /** 返回预占历史，便于定位未释放运行。 */
    @GetMapping("/reservations")
    public ApiResponse<List<Map<String, Object>>> reservations() {
        return ApiResponse.ok(quotas.reservations(CallContextHolder.current()));
    }
}
