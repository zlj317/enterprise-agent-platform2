package com.railway.agent.model.vo;

/** 模型生成结果；字段与 Agent Core 的内部契约保持一致。 */
public record ModelGenerationVO(String text, int promptTokens, int completionTokens, String modelCode,
                                boolean fallbackUsed, long costMs, double costAmount) {
}
