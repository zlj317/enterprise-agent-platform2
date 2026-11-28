package com.railway.agent.mcp;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.mcp.event.ApprovalGrantHandler;
import com.railway.agent.mcp.service.McpToolService;
import com.railway.agent.mcp.vo.McpHealthVO;
import com.railway.agent.mcp.vo.ToolCandidateVO;
import com.railway.agent.mcp.vo.ToolInvokeVO;
import com.railway.agent.mcp.vo.ToolResultVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** MCP 领域集成测试；验证授权、绑定、Schema、幂等、限流和管理端点。 */
@SpringBootTest(classes = McpBusApplication.class, webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.application.name=enterprise-agent-mcp", "spring.profiles.active=demo"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpServiceTest {
    /** 被测工具治理服务。 */
    @Autowired
    private McpToolService service;
    /** 用于恢复演示工具状态和核对审计的 JDBC 模板。 */
    @Autowired
    private JdbcTemplate jdbc;
    /** 用于验证审批决定物化临时授权的处理器。 */
    @Autowired
    private ApprovalGrantHandler approvalGrantHandler;

    /** 每个用例前清理测试运行日志并恢复工具治理状态。 */
    @BeforeEach
    void resetTools() {
        // 测试专用运行号区间不会影响演示数据。
        jdbc.update("DELETE FROM agt_tool_invoke_log WHERE run_id BETWEEN 990000 AND 990999");
        jdbc.update("DELETE FROM ms_tool_invocation WHERE request_key LIKE 'mcp:%'");
        jdbc.update("DELETE FROM sys_tool_grant WHERE approval_id IN (990001,5811349164979012829)");
        // 恢复熔断、健康、限流和调用计数，避免用例顺序影响结果。
        jdbc.update("""
                UPDATE agt_tool SET status='APPROVED',health_status='HEALTHY',circuit_state='CLOSED',
                    fail_count=0,rate_limit_qps=20,invoke_count=0,avg_cost_ms=0 WHERE tool_id IN (9601,9602)
                """);
    }

    /** 验证应用绑定、启用状态和用户授权共同过滤工具目录。 */
    @Test
    void appToolsFilterBindingAndAuthorization() {
        // 用户拥有故障查询权限，应用 8002 绑定故障查询和手册检索。
        List<ToolCandidateVO> allowed = service.tools(context(4002, "tool:rail.fault.query"), 8002);
        assertEquals(1, allowed.size());
        assertEquals("rail.fault.query", allowed.get(0).toolCode());
        assertTrue(allowed.get(0).inputSchema().containsKey("properties"));
        // 未绑定且禁用的台架复位工具不能出现在目录。
        assertFalse(allowed.stream().anyMatch(tool -> tool.toolCode().equals("rail.bench.reset")));
        // 其他租户即使知道应用 ID 也看不到任何工具。
        assertTrue(service.tools(context(4002, "tool:rail.fault.query").tenantId() == 1001
                ? new CallContext(4002, 1002, "other", "Other", List.of("USER"),
                    List.of("tool:rail.fault.query"), "mcp-cross", "en", null)
                : context(4002, "tool:rail.fault.query"), 8002).isEmpty());
    }

    /** 验证持久化幂等只执行一次并追加一条审计。 */
    @Test
    void invokeUsesPersistentIdempotency() {
        ToolInvokeVO request = new ToolInvokeVO("rail.fault.query", Map.of("benchId", "BENCH-A03"),
                990001L, 8002L, null);
        // 首次调用真实走演示工具执行路径。
        ToolResultVO first = service.invoke(context(4002, "tool:rail.fault.query"), request);
        assertFalse(first.idempotentHit());
        assertEquals("PTO_017", first.output().get("code"));
        // 相同运行和参数重试必须命中持久化结果且耗时为返回零。
        ToolResultVO retry = service.invoke(context(4002, "tool:rail.fault.query"), request);
        assertTrue(retry.idempotentHit());
        assertEquals(0, retry.costMs());
        // 调用次数和日志都只能增加一次。
        assertEquals(1, jdbc.queryForObject("SELECT invoke_count FROM agt_tool WHERE tool_id=9601", Long.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agt_tool_invoke_log WHERE run_id=990001", Long.class));
    }

    /** 验证越权、未知字段、缺少必填和数值边界全部被拦截。 */
    @Test
    void rejectsUnauthorizedAndInvalidArguments() {
        ToolInvokeVO valid = new ToolInvokeVO("rail.fault.query", Map.of("benchId", "BENCH-A03"),
                990002L, 8002L, null);
        // 没有权限码且没有临时授权的用户不能调用工具。
        assertThrows(ApiException.class, () -> service.invoke(context(4999, "chat:use"), valid));
        // 缺少 benchId 必须在执行前返回 400。
        assertThrows(ApiException.class, () -> service.invoke(context(4002, "tool:rail.fault.query"),
                new ToolInvokeVO("rail.fault.query", Map.of(), 990003L, 8002L, null)));
        // 未知字段不能被悄悄忽略或传给上游。
        assertThrows(ApiException.class, () -> service.invoke(context(4002, "tool:rail.fault.query"),
                new ToolInvokeVO("rail.fault.query", Map.of("benchId", "BENCH-A03", "admin", true),
                        990004L, 8002L, null)));
        // topK 超过 Schema maximum 时拒绝调用。
        assertThrows(ApiException.class, () -> service.invoke(context(4002, "tool:rail.manual.search"),
                new ToolInvokeVO("rail.manual.search", Map.of("query", "受电弓", "topK", 99),
                        990005L, 8002L, null)));
    }

    /** 验证快速连续调用会触发工具级限流。 */
    @Test
    void enforcesToolRateLimit() {
        // 将每秒限额降到一次，二十次快速调用至少有一次必须被拒绝。
        jdbc.update("UPDATE agt_tool SET rate_limit_qps=1 WHERE tool_id=9601");
        boolean limited = false;
        for (int index = 0; index < 20; index++) {
            try {
                service.invoke(context(4002, "tool:rail.fault.query"), new ToolInvokeVO("rail.fault.query",
                        Map.of("benchId", "BENCH-A03"), 990100L + index, 8002L, null));
            } catch (ApiException ex) {
                if (ex.getCode() == 429) {
                    limited = true;
                    break;
                }
            }
        }
        assertTrue(limited);
    }

    /** 验证服务健康检查和发现需要工具管理权限。 */
    @Test
    void healthAndDiscoverRequireManager() {
        // 普通用户不能读取或探测服务端点配置。
        assertThrows(ApiException.class, () -> service.health(context(4002, "chat:use"), 9501));
        // 工具管理员在 demo 模式得到确定性健康结果。
        McpHealthVO health = service.health(context(4002, "tool:manage"), 9501);
        assertEquals("HEALTHY", health.health());
        assertEquals("DEMO", health.mode());
        // 发现结果来自同租户注册表，并刷新工具数量。
        assertEquals(3, service.discover(context(4002, "tool:manage"), 9501).size());
    }

    /** 审批通过事件只物化一次 24 小时临时授权，并拒绝跨租户或非工具审批。 */
    @Test
    void materializesToolGrantExactlyOnce() {
        // Outbox 会把 unsafe Long 写成字符串，审批 ID 和申请人 ID 都必须精确恢复。
        long approvalId = 5_811_349_164_979_012_829L;
        long userId = 5_811_349_164_979_012_830L;
        DomainEvent approved = new DomainEvent("approval-grant-1", "approval.decided.v1", Long.toString(approvalId),
                1001, "mcp-test", Instant.now(), Map.of("approvalId", Long.toString(approvalId), "bizType", "TOOL_GRANT",
                "state", "APPROVED", "targetId", "rail.fault.query", "applicantId", Long.toString(userId)));
        approvalGrantHandler.handle(approved);
        approvalGrantHandler.handle(approved);
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_tool_grant
                WHERE tenant_id=1001 AND approval_id=? AND user_id=? AND grant_type='TEMP'
                """, Long.class, approvalId, userId));
        assertTrue(jdbc.queryForObject("""
                SELECT expire_time>CURRENT_TIMESTAMP FROM sys_tool_grant
                WHERE tenant_id=1001 AND approval_id=?
                """, Boolean.class, approvalId));

        // 非工具审批和跨租户工具代码都不能创建授权。
        approvalGrantHandler.handle(new DomainEvent("approval-grant-2", "approval.decided.v1", "990002",
                1001, "mcp-test", Instant.now(), Map.of("approvalId", 990002L, "bizType", "DATA_EXPORT",
                "state", "APPROVED", "targetId", "rail.fault.query", "applicantId", 4002L)));
        approvalGrantHandler.handle(new DomainEvent("approval-grant-3", "approval.decided.v1", "990003",
                1002, "mcp-test", Instant.now(), Map.of("approvalId", 990003L, "bizType", "TOOL_GRANT",
                "state", "APPROVED", "targetId", "rail.fault.query", "applicantId", 4002L)));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_tool_grant WHERE approval_id IN (990002,990003)
                """, Long.class));
    }

    /** 创建带指定权限的测试上下文。 */
    private CallContext context(long userId, String permission) {
        // 所有测试默认属于演示租户 1001，权限列表按用例精确控制。
        return new CallContext(userId, 1001, "tester", "Tester", List.of("USER"),
                List.of("chat:use", permission), "mcp-test-" + userId, "zh-CN", null);
    }
}
