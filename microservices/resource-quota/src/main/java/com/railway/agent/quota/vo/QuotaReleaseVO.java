package com.railway.agent.quota.vo;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** 运行失败或取消时释放未结算预占的请求契约。 */
public record QuotaReleaseVO(
        @NotNull Long reservationId,
        @NotNull Long runId,
        @Size(max = 500) String reason
) {
}
