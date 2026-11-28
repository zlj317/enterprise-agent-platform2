package com.railway.agent.mcp;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.mcp.service.McpToolService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** MCP 实时发现集成测试；验证分页、租户隔离、服务身份头和安全审批默认值。 */
@SpringBootTest(classes = McpBusApplication.class, webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.application.name=enterprise-agent-mcp-live-test",
                "spring.profiles.active=demo",
                "app.mcp.mode=live",
                "app.service.peer-urls="
        })
class McpDiscoveryLiveTest {
    /** 被测实时发现服务。 */
    @Autowired
    private McpToolService service;
    /** 用于构造服务注册表并核对治理结果的 JDBC 模板。 */
    @Autowired
    private JdbcTemplate jdbc;
    /** 用于构造和解析标准 JSON-RPC 报文。 */
    @Autowired
    private ObjectMapper mapper;

    /** 每个用例前删除专用服务及其自动发现工具，避免演示数据影响断言。 */
    @BeforeEach
    void resetDiscoveredTools() {
        jdbc.update("DELETE FROM agt_tool WHERE server_id=990001");
        jdbc.update("DELETE FROM agt_mcp_server WHERE server_id=990001");
    }

    /** 普通用户不能探测端点；管理员可分页发现工具且重复同步不会覆盖治理决策。 */
    @Test
    void discoversPaginatedToolsWithoutAutoApprovingThem() throws Exception {
        // 本地 MCP 模拟端按游标返回两个工具，并记录所有请求供测试复核。
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        AtomicReference<String> tenantHeader = new AtomicReference<>();
        AtomicReference<String> serviceToken = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                JsonNode request = mapper.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                requests.add(request);
                tenantHeader.set(exchange.getRequestHeaders().getFirst("X-Tenant-Id"));
                serviceToken.set(exchange.getRequestHeaders().getFirst("X-Service-Token"));
                String cursor = request.path("params").path("cursor").asString("");
                JsonNode result = cursor.equals("page-2")
                        ? mapper.readTree("""
                                {"tools":[{"name":"remote.write","description":"写入测试","inputSchema":{"type":"object","required":["value"],"properties":{"value":{"type":"string"}}},"annotations":{"readOnlyHint":false,"destructiveHint":true,"idempotentHint":false}}]}
                                """)
                        : mapper.readTree("""
                                {"tools":[{"name":"remote.read","description":"只读测试","inputSchema":{"type":"object","required":["key"],"properties":{"key":{"type":"string"}}},"annotations":{"readOnlyHint":true,"destructiveHint":false,"idempotentHint":true}}],"nextCursor":"page-2"}
                                """);
                Map<String, Object> response = Map.of("jsonrpc", "2.0", "id", request.path("id").asLong(), "result", result);
                byte[] body = mapper.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            jdbc.update("""
                    INSERT INTO agt_mcp_server(server_id,tenant_id,server_name,server_code,endpoint_url,protocol,
                        auth_type,health_status,tool_count,status,create_time,update_time,create_by,del_flag)
                    VALUES(990001,1001,'实时发现测试','LIVE_TEST',?,'HTTP_SSE','SIGNATURE','UNKNOWN',0,1,
                        CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4001,0)
                    """, endpoint);

            // 端点属于敏感配置，只有同租户 tool:manage 管理员可以触发实时探测。
            assertThrows(ApiException.class, () -> service.discover(context(4002, 1001, "chat:use"), 990001L));
            List<Map<String, Object>> discovered = service.discover(context(4001, 1001, "tool:manage"), 990001L);
            assertEquals(2, discovered.size());
            assertEquals("PENDING", discovered.get(0).get("status"));
            assertEquals("PENDING", discovered.get(1).get("status"));
            assertEquals("READ", discovered.get(0).get("risk_level"));
            assertEquals("HIGH", discovered.get(1).get("risk_level"));
            assertEquals(1, ((Number) discovered.get(0).get("idempotent_flag")).intValue());
            assertEquals(0, ((Number) discovered.get(1).get("idempotent_flag")).intValue());
            assertEquals("page-2", requests.get(1).path("params").path("cursor").asString());
            assertEquals("1001", tenantHeader.get());
            assertNotNull(serviceToken.get());
            assertFalse(serviceToken.get().isBlank());

            // Schema 保留远端 required 字段，同时只写入用于回传原始工具名的受控扩展。
            String schema = String.valueOf(discovered.get(0).get("schema_json"));
            assertTrue(schema.contains("\"required\":[\"key\"]"));
            assertTrue(schema.contains("x-railway-mcp-tool-name"));
            assertTrue(schema.contains("remote.read"));
            assertEquals("HEALTHY", jdbc.queryForObject(
                    "SELECT health_status FROM agt_mcp_server WHERE server_id=990001", String.class));
            assertEquals(2, jdbc.queryForObject(
                    "SELECT tool_count FROM agt_mcp_server WHERE server_id=990001", Integer.class));

            // 管理员审批和权限配置后，重复发现只能更新元数据，不能撤销或重置治理决策。
            String code = String.valueOf(discovered.get(0).get("tool_code"));
            jdbc.update("""
                    UPDATE agt_tool SET status='APPROVED',permission_code='tool:custom.read',risk_level='HIGH'
                    WHERE tool_code=? AND tenant_id=1001
                    """, code);
            List<Map<String, Object>> repeated = service.discover(context(4001, 1001, "tool:manage"), 990001L);
            assertEquals(2, repeated.size());
            Map<String, Object> approved = repeated.stream()
                    .filter(tool -> code.equals(tool.get("tool_code"))).findFirst().orElseThrow();
            assertEquals("APPROVED", approved.get("status"));
            assertEquals("tool:custom.read", approved.get("permission_code"));
            assertEquals("HIGH", approved.get("risk_level"));

            // 其他租户即使知道服务 ID 也不能读取或同步该注册表。
            assertThrows(ApiException.class, () -> service.discover(context(4999, 1002, "tool:manage"), 990001L));
        } finally {
            // 无论断言是否成功都关闭本地 HTTP 服务，释放测试端口。
            server.stop(0);
        }
    }

    /** 创建精确控制权限和租户的测试上下文。 */
    private CallContext context(long userId, long tenantId, String permission) {
        return new CallContext(userId, tenantId, "tester", "Tester", List.of("USER"),
                List.of(permission), "mcp-live-test", "zh-CN", null);
    }
}
