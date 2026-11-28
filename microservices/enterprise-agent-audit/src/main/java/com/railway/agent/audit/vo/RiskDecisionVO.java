package com.railway.agent.audit.vo;

/** 风控决策；与 Agent Core 的三字段契约完全一致。 */
public record RiskDecisionVO(String action, boolean blocked, String replacement) {
}
