package com.railway.agent.audit.vo;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 单次输入或输出风控请求。 */
public record RiskInspectVO(@NotBlank String stage, @Size(max = 100000) String content, Long runId) {
}
