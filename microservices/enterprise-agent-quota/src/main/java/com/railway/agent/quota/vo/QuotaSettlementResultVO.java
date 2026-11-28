package com.railway.agent.quota.vo;

/** 结算或释放结果；idempotentHit 表示本次请求命中了已有终态。 */
public record QuotaSettlementResultVO(long reservationId, String state, long totalTokens,
                                      double costAmount, boolean idempotentHit) {
}
