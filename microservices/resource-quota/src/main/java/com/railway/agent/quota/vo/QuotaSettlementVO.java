package com.railway.agent.quota.vo;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/** 使用模型实际 Token 和成本结算预占的请求契约。 */
public record QuotaSettlementVO(
        @NotNull Long reservationId,
        @NotNull Long runId,
        @NotBlank String modelCode,
        @PositiveOrZero int promptTokens,
        @PositiveOrZero int completionTokens,
        @PositiveOrZero double costAmount
) {
}
