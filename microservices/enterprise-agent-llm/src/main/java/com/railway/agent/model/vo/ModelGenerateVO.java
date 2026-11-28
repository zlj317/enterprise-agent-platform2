package com.railway.agent.model.vo;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.Map;

/** Agent Core 的规范化模型生成请求。 */
public record ModelGenerateVO(@NotNull Map<String, Object> app, @NotBlank String question,
                              String context, boolean simulateFailure, @NotNull Long runId) {
}
