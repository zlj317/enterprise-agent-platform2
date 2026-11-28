package com.railway.agent.service;

import com.railway.agent.common.ApiException;
import com.railway.agent.common.SnowflakeId;
import com.railway.agent.security.AuthUser;
import com.railway.agent.security.PermissionService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 受治理的 MCP/工具调用边界。授权、模式校验、限流、重试、熔断、
 * 幂等和调用日志都在 HTTP 调用前后执行。
 *
 * <p>演示模式返回确定性工具输出；实时模式向存储的端点发送 JSON-RPC 2.0。
 * 限流窗口、幂等缓存和熔断计数均保存在进程内；修订后的生产设计需要共享 Redis 状态
 * 和完整的 MCP 传输实现。</p>
 */
@Service
public class ToolService {
    /**
     * 规范化调用结果。
     * @param success 工具是否成功完成。
     * @param output 供应商结果或错误占位信息。
     * @param costMs 调用总耗时。
     * @param retries 已执行的重试次数。
     * @param idempotentHit 是否命中缓存并避免重复执行。
     * @param errorCode 规范化后的供应商/传输错误码。
     */
    public record ToolResult(boolean success, Object output, long costMs, int retries, boolean idempotentHit, String errorCode) {}
    /** 租户和工具组合的一秒限流窗口。 */
    private record RateWindow(long second, AtomicInteger count) {}
    /** 进程内连续失败计数和熔断打开时间。 */
    private record Circuit(int failures, long openedAt) {}

    /** 加载工具、MCP 服务、授权和调用日志。 */
    private final JdbcTemplate jdbc;
    /** 除临时授权外，还检查权限码。 */
    private final PermissionService permissions;
    /** 序列化 JSON-RPC 载荷，并读取工具模式和响应。 */
    private final ObjectMapper objectMapper;
    /** 复用连接超时受限的 HTTP 客户端。 */
    private final HttpClient httpClient;
    /** 选择本地确定性输出，而不是真实 MCP 调用。 */
    private final boolean demoMode;
    /** 进程内幂等缓存；尚无 TTL 或跨实例协调。 */
    private final Map<String, Object> idempotency = new ConcurrentHashMap<>();
    /** 以租户和工具代码为键的进程内 QPS 窗口。 */
    private final Map<String, RateWindow> rates = new ConcurrentHashMap<>();
    /** 以工具代码为键的进程内熔断计数。 */
    private final Map<String, Circuit> circuits = new ConcurrentHashMap<>();

    /** 注入持久化、授权、JSON 支持和演示模式配置。 */
    public ToolService(JdbcTemplate jdbc, PermissionService permissions, ObjectMapper objectMapper,
                       @Value("${app.demo-mode:true}") boolean demoMode) {
        this.jdbc = jdbc;
        this.permissions = permissions;
        this.objectMapper = objectMapper;
        this.demoMode = demoMode;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    }

    /** 调用和管理操作共用的租户级工具查询。 */
    public Map<String, Object> tool(String code, long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_tool WHERE tool_code=? AND tenant_id=? AND del_flag=0", code, tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("Tool not found");
        }
        return rows.get(0);
    }

    /** 授权、校验并以有界重试和审计日志调用一个工具。 */
    public ToolResult invoke(AuthUser user, String code, Map<String, Object> args, Long runId, Long appId) {
        Map<String, Object> tool = tool(code, user.tenantId());
        String status = String.valueOf(tool.get("status"));
        // 草稿、待审核和离线工具不可调用，即使用户拥有权限码。
        if (!"APPROVED".equals(status) && !"ONLINE".equals(status)) {
            throw ApiException.forbidden("Tool is not approved for use");
        }
        if (!"HEALTHY".equals(tool.get("health_status")) || "OPEN".equals(tool.get("circuit_state"))) {
            throw new ApiException(503, "Tool is temporarily unavailable");
        }
        String permissionCode = String.valueOf(tool.get("permission_code"));
        // 普通权限或未过期的审批授权均可批准调用。
        boolean authorized = permissions.has(user, permissionCode) || hasGrant(user, code);
        if (!authorized) {
            throw ApiException.forbidden("Tool permission denied. Submit an access request first.");
        }
        validate(tool, args);
        enforceRate(user, tool);
        // 排序参数键，让语义相同的 JSON 对象共享同一幂等哈希。
        String argHash = hash(objectMapper.writeValueAsString(new TreeMap<>(args)));
        String idemKey = runId + ":" + code + ":" + argHash;
        if (((Number) tool.getOrDefault("idempotent_flag", 1)).intValue() == 1 && idempotency.containsKey(idemKey)) {
            @SuppressWarnings("unchecked")
            ToolResult cached = (ToolResult) idempotency.get(idemKey);
            return new ToolResult(cached.success(), cached.output(), 0, 0, true, cached.errorCode());
        }
        long started = System.currentTimeMillis();
        int retries = 0;
        RuntimeException lastError = null;
        // 最多三次尝试：客户端错误立即停止，服务端/网络错误才重试。
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                Object output = executeHttp(tool, args, user, runId);
                long cost = System.currentTimeMillis() - started;
                ToolResult result = new ToolResult(true, output, cost, retries, false, null);
                if (((Number) tool.getOrDefault("idempotent_flag", 1)).intValue() == 1) {
                    idempotency.put(idemKey, result);
                }
                recordSuccess(tool, cost);
                log(user, runId, appId, code, args, output, "SUCCESS", cost, retries, idemKey, null);
                return result;
            } catch (ApiException ex) {
                lastError = ex;
                if (ex.getCode() < 500) {
                    // 认证和校验错误是确定性的，不应重试。
                    break;
                }
            } catch (Exception ex) {
                lastError = new ApiException(502, "Tool invocation failed");
            }
            retries++;
            try {
                // 指数退避：先 200ms，再 400ms；三次尝试循环中保持有界。
                Thread.sleep(100L * (1L << Math.min(retries, 2)));
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        long cost = System.currentTimeMillis() - started;
        recordFailure(tool);
        String errorCode = lastError instanceof ApiException api ? String.valueOf(api.getCode()) : "TOOL_ERROR";
        log(user, runId, appId, code, args, Map.of("error", "Tool temporarily unavailable"), "FAILED", cost, retries, idemKey, errorCode);
        throw new ApiException(503, "Tool temporarily unavailable. Please try again later.");
    }

    /** 探测一个 MCP 服务，持久化健康状态并返回耗时/模式元数据。 */
    public Map<String, Object> health(long serverId, long tenantId) {
        Map<String, Object> server = jdbc.queryForMap("SELECT * FROM agt_mcp_server WHERE server_id=? AND tenant_id=? AND del_flag=0", serverId, tenantId);
        String health = "HEALTHY";
        long started = System.currentTimeMillis();
        if (!demoMode) {
            try {
                // 基线健康探测使用普通 GET；生产环境可能需要认证的 MCP initialize。
                HttpRequest request = HttpRequest.newBuilder(URI.create(String.valueOf(server.get("endpoint_url"))))
                        .timeout(Duration.ofSeconds(3)).header("Accept", "application/json").GET().build();
                HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
                health = response.statusCode() < 500 ? "HEALTHY" : "UNHEALTHY";
            } catch (Exception ex) {
                health = "UNHEALTHY";
            }
        }
        jdbc.update("UPDATE agt_mcp_server SET health_status=?,last_heartbeat=? WHERE server_id=?", health, LocalDateTime.now(), serverId);
        return Map.of("serverId", serverId, "health", health, "latencyMs", System.currentTimeMillis() - started, "mode", demoMode ? "DEMO" : "LIVE");
    }

    /** 列出已注册到服务的工具；这是数据库发现，不是实时 MCP tools/list。 */
    public List<Map<String, Object>> discover(long serverId, long tenantId) {
        Map<String, Object> server = jdbc.queryForMap("SELECT * FROM agt_mcp_server WHERE server_id=? AND tenant_id=? AND del_flag=0", serverId, tenantId);
        List<Map<String, Object>> tools = jdbc.queryForList("SELECT * FROM agt_tool WHERE server_id=? AND tenant_id=? AND del_flag=0 ORDER BY tool_code", serverId, tenantId);
        jdbc.update("UPDATE agt_mcp_server SET tool_count=? WHERE server_id=?", tools.size(), serverId);
        return tools;
    }

    /** 执行确定性演示工具，或向其 MCP 服务发送实时 JSON-RPC 请求。 */
    private Object executeHttp(Map<String, Object> tool, Map<String, Object> args, AuthUser user, Long runId) {
        if (demoMode) {
            return switch (String.valueOf(tool.get("tool_code"))) {
                case "rail.fault.query" -> Map.of("benchId", args.getOrDefault("benchId", "BENCH-A03"), "code", "PTO_017",
                        "severity", "WARNING", "message", "升弓联锁信号异常", "recommendedAction", "检查联锁输入与升弓电磁阀");
                case "rail.manual.search" -> Map.of("results", List.of(Map.of("docId", 10101, "page", 18, "title", "受电弓安全操作规程", "snippet", "检查控制电源、气路压力与升弓电磁阀状态。")));
                case "rail.bench.reset" -> Map.of("benchId", args.get("benchId"), "reset", true, "message", "演示环境：台架复位指令已模拟执行");
                case "edu.course.get" -> Map.of("courseId", args.getOrDefault("courseId", "RAIL-101"), "name", "牵引系统实训", "progress", 68, "nextLesson", "受电弓联锁故障排查");
                case "rag.document.parse" -> Map.of("docId", args.get("docId"), "status", "PARSED", "chunks", 12);
                default -> Map.of("success", true, "tool", tool.get("tool_code"), "echo", args);
            };
        }
        Map<String, Object> server = jdbc.queryForMap("SELECT * FROM agt_mcp_server WHERE server_id=? AND del_flag=0", tool.get("server_id"));
        Map<String, Object> payload = Map.of("jsonrpc", "2.0", "id", SnowflakeId.next(), "method", tool.get("method_name"),
                "params", Map.of("name", tool.get("tool_code"), "arguments", args,
                        "context", Map.of("tenantId", user.tenantId(), "userId", user.userId(), "runId", runId == null ? 0 : runId)));
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(String.valueOf(server.get("endpoint_url"))))
                    .timeout(Duration.ofMillis(((Number) tool.getOrDefault("timeout_ms", 10000)).longValue()))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload))).build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 500) {
                throw new ApiException(502, "Tool upstream error");
            }
            JsonNode root = objectMapper.readTree(response.body());
            if (root.has("error")) {
                throw new ApiException(502, "Tool RPC error");
            }
            return root.path("result");
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ApiException(502, "Tool connection failed");
        }
    }

    /** 校验必需字段、已知属性、基础类型和简单枚举成员。 */
    private void validate(Map<String, Object> tool, Map<String, Object> args) {
        try {
            JsonNode schema = objectMapper.readTree(String.valueOf(tool.get("schema_json")));
            for (JsonNode required : schema.path("required")) {
                if (!args.containsKey(required.asString())) {
                    throw ApiException.badRequest("Missing tool parameter: " + required.asString());
                }
            }
            var properties = schema.path("properties");
            for (var entry : args.entrySet()) {
                JsonNode property = properties.path(entry.getKey());
                if (property.isMissingNode()) {
                    throw ApiException.badRequest("Unknown tool parameter: " + entry.getKey());
                }
                String type = property.path("type").asString("string");
                Object value = entry.getValue();
                boolean valid = switch (type) {
                    case "string" -> value instanceof String;
                    case "integer" -> value instanceof Number;
                    case "number" -> value instanceof Number;
                    case "boolean" -> value instanceof Boolean;
                    case "object" -> value instanceof Map<?, ?>;
                    case "array" -> value instanceof List<?>;
                    default -> true;
                };
                if (!valid) {
                    throw ApiException.badRequest("Invalid type for tool parameter: " + entry.getKey());
                }
                if (property.has("enum") && !property.path("enum").toString().contains("\"" + value + "\"")) {
                    // 基线枚举检查是文本匹配；完整 JSON Schema 校验仍待实现。
                    throw ApiException.badRequest("Tool parameter is outside the allowed values: " + entry.getKey());
                }
            }
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.badRequest("Invalid tool schema");
        }
    }

    /** 除永久权限码外，还检查生效中的临时授权。 */
    private boolean hasGrant(AuthUser user, String toolCode) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_tool_grant WHERE tenant_id=? AND user_id=? AND tool_code=? AND status=1
                AND start_time<=CURRENT_TIMESTAMP AND (expire_time IS NULL OR expire_time>CURRENT_TIMESTAMP) AND del_flag=0
                """, Long.class, user.tenantId(), user.userId(), toolCode);
        return count != null && count > 0;
    }

    /** 执行进程内租户/工具级 QPS 窗口限流。 */
    private void enforceRate(AuthUser user, Map<String, Object> tool) {
        long second = System.currentTimeMillis() / 1000;
        String key = user.tenantId() + ":" + tool.get("tool_code");
        RateWindow window = rates.compute(key, (k, old) -> old == null || old.second() != second ? new RateWindow(second, new AtomicInteger()) : old);
        if (window.count().incrementAndGet() > ((Number) tool.getOrDefault("rate_limit_qps", 10)).intValue()) {
            throw ApiException.tooMany("Tool rate limit exceeded");
        }
    }

    /** 成功后重置失败/熔断状态，并更新滚动平均耗时。 */
    private void recordSuccess(Map<String, Object> tool, long cost) {
        jdbc.update("UPDATE agt_tool SET invoke_count=invoke_count+1,avg_cost_ms=ROUND((avg_cost_ms*invoke_count+?)/(invoke_count+1)),fail_count=0,circuit_state='CLOSED',health_status='HEALTHY' WHERE tool_id=?", cost, tool.get("tool_id"));
        circuits.remove(String.valueOf(tool.get("tool_code")));
    }

    /** 增加失败计数，三次失败后将工具下线。 */
    private void recordFailure(Map<String, Object> tool) {
        jdbc.update("UPDATE agt_tool SET fail_count=fail_count+1 WHERE tool_id=?", tool.get("tool_id"));
        String key = String.valueOf(tool.get("tool_code"));
        Circuit circuit = circuits.compute(key, (k, old) -> new Circuit(old == null ? 1 : old.failures() + 1, System.currentTimeMillis()));
        if (circuit.failures() >= 3) {
            // 当前基线没有半开探测，必须由管理员恢复工具。
            jdbc.update("UPDATE agt_tool SET circuit_state='OPEN',health_status='UNHEALTHY',status='OFFLINE' WHERE tool_id=?", tool.get("tool_id"));
        }
    }

    /** 持久化一条包含输入/输出 JSON 和追踪关联的调用审计行。 */
    private void log(AuthUser user, Long runId, Long appId, String code, Map<String, Object> input, Object output,
                     String status, long cost, int retries, String idemKey, String errorCode) {
        var now = LocalDateTime.now();
        jdbc.update("INSERT INTO agt_tool_invoke_log(log_id,tenant_id,run_id,app_id,user_id,tool_code,input_json,output_json,status,cost_ms,retry_count,idempotency_key,error_code,trace_id,create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0)",
                SnowflakeId.next(), user.tenantId(), runId, appId, user.userId(), code, objectMapper.writeValueAsString(input),
                objectMapper.writeValueAsString(output), status, cost, retries, idemKey, errorCode, com.railway.agent.common.TraceContext.current(), now, now, user.userId());
    }

    /** 生成稳定的 SHA-256 参数哈希；hashCode 回退仅作防御性兜底。 */
    private String hash(String value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            return Integer.toHexString(value.hashCode());
        }
    }
}
