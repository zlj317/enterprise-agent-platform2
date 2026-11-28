package com.railway.agent.quota.vo;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/** Agent Core 发起配额预占的稳定请求契约。 */
public record QuotaReserveVO(
        @NotNull Long appId,
        @NotNull Long runId,
        @Positive long estimatedTokens
) {
}
