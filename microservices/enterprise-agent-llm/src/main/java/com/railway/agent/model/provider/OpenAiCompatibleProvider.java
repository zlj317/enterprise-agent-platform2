package com.railway.agent.model.provider;

import com.railway.agent.contract.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** OpenAI 兼容供应商客户端；密钥只从环境变量读取，响应异常统一转换为 502。 */
@Component
public class OpenAiCompatibleProvider {
    /** JSON 序列化和响应解析器。 */
    private final ObjectMapper mapper;
    /** 带连接与读取超时的 HTTP 客户端。 */
    private final RestClient client;

    /** 注入序列化器和模型调用超时。 */
    public OpenAiCompatibleProvider(ObjectMapper mapper,
                                    @Value("${app.model.connect-timeout-ms:10000}") int connectTimeout,
                                    @Value("${app.model.read-timeout-ms:60000}") int readTimeout) {
        this.mapper = mapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeout);
        factory.setReadTimeout(readTimeout);
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    /** 调用一次非流式 chat-completions，并读取供应商真实用量。 */
    public ProviderResult call(Map<String, Object> model, Map<String, Object> app,
                               String question, String context) {
        String baseUrl = String.valueOf(model.getOrDefault("base_url", "")).replaceAll("/+$", "");
        if (baseUrl.isBlank() || "null".equals(baseUrl)) {
            throw new ApiException(503, "Model endpoint is not configured");
        }
        String keyRef = String.valueOf(model.getOrDefault("api_key_ref", "MODEL_API_KEY"));
        String apiKey = System.getenv(keyRef.isBlank() ? "MODEL_API_KEY" : keyRef);
        if (apiKey == null || apiKey.isBlank()) {
            throw new ApiException(503, "Model API key is not configured");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model.get("model_version"));
        payload.put("messages", List.of(
                Map.of("role", "system", "content", app.getOrDefault("system_prompt", "你是企业级轨道交通实训助教。")),
                Map.of("role", "user", "content", question + (context.isBlank() ? "" : "\n\n参考资料：\n" + context))));
        payload.put("temperature", app.getOrDefault("temperature", 0.3));
        payload.put("max_tokens", app.getOrDefault("max_tokens", 2048));
        payload.put("stream", false);
        try {
            String body = client.post().uri(baseUrl + "/chat/completions")
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .body(payload).retrieve().body(String.class);
            JsonNode root = mapper.readTree(body);
            String text = root.path("choices").path(0).path("message").path("content").asString();
            if (text.isBlank()) {
                throw new ApiException(502, "Model provider returned empty content");
            }
            JsonNode usage = root.path("usage");
            return new ProviderResult(text, integer(usage, "prompt_tokens"), integer(usage, "completion_tokens"));
        } catch (RestClientResponseException ex) {
            throw new ApiException(502, "Model provider returned HTTP " + ex.getStatusCode().value());
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ApiException(502, "Model provider request failed");
        }
    }

    /** 缺失用量时返回 null，由调用方使用确定性估算。 */
    private Integer integer(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asInt();
    }
}
