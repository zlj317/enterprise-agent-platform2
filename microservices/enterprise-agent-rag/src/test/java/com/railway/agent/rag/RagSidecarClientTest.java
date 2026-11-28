package com.railway.agent.rag;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.ServiceHeaders;
import com.railway.agent.rag.client.RagSidecarClient;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 微服务 RAG 边车客户端契约测试；重点防止明文 HTTP/2 升级导致请求体丢失。 */
class RagSidecarClientTest {
    /** 独立 JSON 映射器同时用于构造客户端和核对实际请求体。 */
    private final JsonMapper mapper = JsonMapper.builder().build();

    /** 关闭边车时必须直接返回空映射，不能访问不可达端口。 */
    @Test
    void disabledSidecarDoesNotSendHttpRequests() {
        // 端口一通常不可用；调用成功即可证明关闭分支没有发起网络访问。
        RagSidecarClient client = new RagSidecarClient(mapper, "http://127.0.0.1:1", false);

        // 微服务契约使用空映射表示保留本地排序，而不是返回候选前缀。
        assertThat(client.rerank(context(), "受电弓", List.of("first", "second"), 5)).isEmpty();
    }

    /** 验证 HTTP/1.1 请求体、上下文头和候选索引映射，且不发送 h2c Upgrade。 */
    @Test
    void usesHttp11SoUvicornReceivesTheJsonBody() throws Exception {
        // AtomicReference 安全保存服务器线程读取的请求体和请求头。
        AtomicReference<String> requestBody = new AtomicReference<>();
        AtomicReference<com.sun.net.httpserver.Headers> requestHeaders = new AtomicReference<>();
        // 端口零由操作系统分配，避免并行测试和本地服务占用固定端口。
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rerank", exchange -> {
            // 模拟 Uvicorn/h11 对明文 h2c 升级的拒绝行为，防止回归到 JDK 默认 HTTP/2 协商。
            if (exchange.getRequestHeaders().getFirst("Upgrade") != null) {
                byte[] rejected = "upgrade unsupported".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(400, rejected.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(rejected);
                }
                return;
            }
            requestHeaders.set(exchange.getRequestHeaders());
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            // 只返回第二个候选，验证 Java 根据索引恢复分数而不信任正文回传。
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
            // 使用临时服务器地址构造启用边车的客户端。
            RagSidecarClient client = new RagSidecarClient(mapper,
                    "http://127.0.0.1:" + server.getAddress().getPort(), true);

            // 两个候选用于核对完整文档列表和原始索引。
            Map<Integer, Double> rankings = client.rerank(context(), "受电弓", List.of("first", "second"), 5);
            JsonNode payload = mapper.readTree(requestBody.get());

            // 请求体必须真实到达服务器，三个核心字段与 Java 契约完全一致。
            assertThat(payload.get("query").asString()).isEqualTo("受电弓");
            assertThat(payload.get("documents").size()).isEqualTo(2);
            assertThat(payload.get("top_n").asInt()).isEqualTo(5);
            // 租户、用户、追踪和语言头必须继续传播，便于无状态边车关联日志。
            assertThat(requestHeaders.get().getFirst(ServiceHeaders.TENANT_ID)).isEqualTo("1001");
            assertThat(requestHeaders.get().getFirst(ServiceHeaders.USER_ID)).isEqualTo("4001");
            assertThat(requestHeaders.get().getFirst(ServiceHeaders.TRACE_ID)).isEqualTo("sidecar-test");
            assertThat(requestHeaders.get().getFirst(ServiceHeaders.ACCEPT_LANGUAGE)).isEqualTo("zh-CN");
            // 返回映射只包含合法原始索引和归一化分数。
            assertThat(rankings).containsOnlyKeys(1);
            assertThat(rankings.get(1)).isEqualTo(0.91D);
        } finally {
            // 无论断言是否成功都释放临时端口，保证测试可以重复运行。
            server.stop(0);
        }
    }

    /** 非二零零响应只暴露状态码，不把边车错误体中的候选正文带入异常和日志。 */
    @Test
    void httpErrorsExposeStatusWithoutSensitiveResponseBody() throws Exception {
        // 端口零仍然隔离测试；错误体故意放入敏感标记以验证不会被复制。
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rerank", exchange -> {
            byte[] response = "{\"detail\":{\"input\":\"sensitive-candidate\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(422, response.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        server.start();

        try {
            // 构造启用边车的客户端并主动触发协议错误。
            RagSidecarClient client = new RagSidecarClient(mapper,
                    "http://127.0.0.1:" + server.getAddress().getPort(), true);

            // 异常保持统一五百零二契约，同时提供足够定位的状态码。
            ApiException error = assertThrows(ApiException.class,
                    () -> client.rerank(context(), "question", List.of("candidate"), 1));

            // 状态码可用于排障，敏感响应体不得出现在异常消息中。
            assertThat(error.getCode()).isEqualTo(502);
            assertThat(error.getMessage()).contains("HTTP 422").doesNotContain("sensitive-candidate");
        } finally {
            // 关闭临时服务器，避免测试进程退出前残留非守护线程。
            server.stop(0);
        }
    }

    /**
     * 构造边车请求使用的不可变调用上下文。
     *
     * @return 包含租户、用户、追踪和语言信息的测试身份
     */
    private CallContext context() {
        // 权限列表保持最小化；边车客户端只负责传播身份，不执行权限裁决。
        return new CallContext(4001, 1001, "tester", "Tester", List.of("USER"),
                List.of("chat:use"), "sidecar-test", "zh-CN", null);
    }
}
