package com.railway.agent.model.provider;

/** OpenAI 兼容供应商返回的文本和可选真实 Token 用量。 */
public record ProviderResult(String text, Integer promptTokens, Integer completionTokens) {
}
