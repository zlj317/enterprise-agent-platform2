package com.railway.agent.quota.vo;

import java.util.List;
import java.util.Map;

/** 当前租户配额快照；保留 TENANT、ORG、USER 全部范围供管理端展示。 */
public record QuotaSnapshotVO(
        long tenantId,
        long monthlyTokenLimit,
        long usedTokens,
        long reservedTokens,
        int qpsLimit,
        int concurrentRunLimit,
        long activeReservations,
        String exceedPolicy,
        List<Map<String, Object>> scopes
) {
}
