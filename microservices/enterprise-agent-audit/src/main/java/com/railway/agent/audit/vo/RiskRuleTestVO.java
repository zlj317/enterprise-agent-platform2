package com.railway.agent.audit.vo;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 风控规则测试请求，不写入命中历史。 */
public record RiskRuleTestVO(@NotBlank @Size(max = 2000) String pattern,
                             @NotBlank @Size(max = 32) String action,
                             @Size(max = 10000) String content) {
}
