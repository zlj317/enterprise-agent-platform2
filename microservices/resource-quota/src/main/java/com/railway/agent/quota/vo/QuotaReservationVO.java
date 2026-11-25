package com.railway.agent.quota.vo;

/** 配额预占回执；字段与 Agent Core 内部契约完全一致。 */
public record QuotaReservationVO(long reservationId, boolean accepted, long tokenLimit) {
}
