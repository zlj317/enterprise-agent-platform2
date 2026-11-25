package com.railway.agent.service;

import com.railway.agent.common.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 可选 Python RAG 能力侧车的 HTTP 客户端。Java 始终负责授权、候选选择和回退，
 * 本客户端只请求重排服务。
 */
@Component
public class RagSidecarClient {
    /** 单次请求接受的最大重排结果数。 */
    private static final int MAX_TOP_K = 20;
    /** 发送给侧车的最大候选载荷数量。 */
    private static final int MAX_DOCUMENTS = 80;

    /** 复用连接超时较短的 HTTP 客户端。 */
    private final HttpClient httpClient;
    /** 序列化请求并反序列化侧车 JSON。 */
    private final ObjectMapper objectMapper;
    /** 去除末尾斜杠后的规范化侧车基础 URL。 */
    private final String baseUrl;
    /** 允许仅本地部署的场景省略 Python 服务的功能开关。 */
    private final boolean enabled;

    /** 注入 JSON 支持、侧车地址和可选启用开关。 */
    public RagSidecarClient(ObjectMapper objectMapper,
                            @Value("${app.rag.sidecar-url:http://localhost:8000}") String baseUrl,
                            @Value("${app.rag.sidecar-enabled:false}") boolean enabled) {
        this.objectMapper = objectMapper;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.enabled = enabled;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    }

    /** 重排候选映射，并按侧车返回的索引恢复原始元数据。 */
    public List<Map<String, Object>> rerank(String question, List<Map<String, Object>> documents, int topK) {
        int safeTopK = Math.max(1, Math.min(topK, MAX_TOP_K));
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        if (!enabled) {
            // 侧车关闭时保持调用方顺序，只限制返回数量。
            return documents.stream().limit(safeTopK).toList();
        }
        List<Map<String, Object>> candidates = documents.stream().limit(MAX_DOCUMENTS).toList();
        // 只发送正文；来源信息保留在 Java 侧，并通过结果索引恢复。
        Map<String, Object> response = post("/rerank", Map.of(
                "query", question,
                "documents", candidates.stream().map(document -> String.valueOf(document.get("content"))).toList(),
                "top_n", safeTopK
        ));
        Object rawResults = response.get("results");
        if (rawResults == null) {
            // 兼容使用 data 包装的替代侧车响应结构。
            rawResults = response.get("data");
        }
        if (!(rawResults instanceof List<?> results)) {
            throw new ApiException(502, "Invalid RAG sidecar response");
        }
        return results.stream().limit(safeTopK).map(item -> {
            Map<String, Object> result = new java.util.LinkedHashMap<>();
            if (item instanceof Map<?, ?>) {
                Map<?, ?> map = (Map<?, ?>) item;
                Object index = map.get("index");
                if (index instanceof Number number && number.intValue() >= 0 && number.intValue() < candidates.size()) {
                    // 校验索引可防止畸形侧车响应注入无关元数据。
                    result.putAll(candidates.get(number.intValue()));
                } else {
                    Object content = map.get("document") != null ? map.get("document") : map.get("content");
                    result.put("content", content == null ? "" : String.valueOf(content));
                }
                Object score = map.get("relevance_score");
                result.put("rerankScore", score instanceof Number ? score : 0.0);
            } else if (item instanceof String text) {
                result.put("content", text);
            }
            return result;
        }).toList();
    }

    /** 发送 JSON，并将传输或协议错误统一转换为网关风格的 502。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> post(String path, Map<String, Object> body) {
        try {
            String json = objectMapper.writeValueAsString(body);
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ApiException(502, "RAG sidecar unavailable");
            }
            return objectMapper.readValue(response.body(), Map.class);
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ApiException(502, "RAG sidecar request failed");
        }
    }
}
