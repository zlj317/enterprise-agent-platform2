package com.railway.agent.quota.service;

import com.railway.agent.contract.CallContext;
import com.railway.agent.quota.vo.QuotaReleaseVO;
import com.railway.agent.quota.vo.QuotaReservationVO;
import com.railway.agent.quota.vo.QuotaReserveVO;
import com.railway.agent.quota.vo.QuotaSettlementResultVO;
import com.railway.agent.quota.vo.QuotaSettlementVO;
import com.railway.agent.quota.vo.QuotaSnapshotVO;

import java.util.List;
import java.util.Map;

/** 配额领域接口；控制器只依赖本接口，不直接访问 Repository。 */
public interface QuotaService {
    /** 在模型调用前原子预占月度 Token、QPS 和并发额度。 */
    QuotaReservationVO reserve(CallContext context, QuotaReserveVO request);

    /** 使用实际 Token 和成本幂等结算预占。 */
    QuotaSettlementResultVO settle(CallContext context, QuotaSettlementVO request);

    /** 运行失败或取消时幂等释放预占。 */
    QuotaSettlementResultVO release(CallContext context, QuotaReleaseVO request);

    /** 返回当前租户的配额和活跃预占快照。 */
    QuotaSnapshotVO snapshot(CallContext context);

    /** 查询当前租户月度账单。 */
    List<Map<String, Object>> bills(CallContext context, String month);

    /** 查询当前租户最近预占记录。 */
    List<Map<String, Object>> reservations(CallContext context);

    /** 按模型域用量确定性重算月度账单，重复执行不会累计或产生重复自然键。 */
    Map<String, Object> generateBills(CallContext context, String month, String idempotencyKey);
}
