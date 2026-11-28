package com.railway.agent.model.vo;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** 模型连通性测试请求。 */
public record ModelTestVO(@NotNull Long modelId, @Size(max = 2000) String prompt) {
}
