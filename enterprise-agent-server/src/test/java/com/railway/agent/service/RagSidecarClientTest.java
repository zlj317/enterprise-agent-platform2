package com.railway.agent.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** 可选 Python 重排侧车及其本地回退的契约测试。 */
class RagSidecarClientTest {

    /** 独立映射器同时用于检查请求和构造 Java 客户端。 */
    private final JsonMapper objectMapper = JsonMapper.builder().build();

    /** 关闭模式必须返回有界本地前缀，且不尝试任何网络访问。 */
    @Test
    void disabledModeReturnsLocalCandidatesWithoutCallingTheSidecar() {
        // 端口 1 有意设为不可达；成功证明关闭分支不会发出 HTTP 调用。
        RagSidecarClient client = new RagSidecarClient(objectMapper, "http://127.0.0.1:1", false);
        List<Map<String, Object>> documents = List.of(
                Map.of("content", "first"),
                Map.of("content", "second")
        );

        // 即使 top-K 非正也保留一个本地回退候选；空输入无需请求。
        assertThat(client.rerank("question", documents, 0)).containsExactly(documents.get(0));
        assertThat(client.rerank("question", List.of(), 5)).isEmpty();
    }

    /** 验证请求截断、top-N 限制和根据侧车索引恢复来源信息。 */
    @Test
    void enabledModeClampsRequestBoundsAndMapsResultIndexes() throws Exception {
        // AtomicReference 安全捕获服务器处理线程写入的请求体。
        AtomicReference<String> requestBody = new AtomicReference<>();
        // 端口零让操作系统分配空闲回环端口，避免固定端口测试冲突。
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rerank", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            // 返回第二个候选，证明客户端按索引关联，而不是信任侧车正文。
            byte[] response = "{\"results\":[{\"index\":1,\"relevance_score\":0.91}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        server.start();

        try {
            RagSidecarClient client = new RagSidecarClient(objectMapper,
                    "http://127.0.0.1:" + server.getAddress().getPort(), true);
            // 一百个候选用于触发请求上限，同时保留足够数据验证索引重映射。
            List<Map<String, Object>> documents = new ArrayList<>();
            for (int index = 0; index < 100; index++) {
                documents.add(Map.of("content", "document-" + index, "page", index + 1));
            }

            List<Map<String, Object>> result = client.rerank("question", documents, 80);
            JsonNode payload = objectMapper.readTree(requestBody.get());

            // 请求 top_n=80 被限制为 20，候选前缀仍限制为 80。
            assertThat(payload.get("top_n").asInt()).isEqualTo(20);
            assertThat(payload.get("documents").size()).isEqualTo(80);
            assertThat(result).hasSize(1);
            // 原始正文/页码元数据保留，侧车评分写入独立键。
            assertThat(result.get(0)).containsEntry("content", "document-1")
                    .containsEntry("page", 2)
                    .containsEntry("rerankScore", 0.91);
        } finally {
            // 始终释放临时端口，确保重复测试运行相互隔离。
            server.stop(0);
        }
    }
}
