package com.railway.agent.mcp.service.impl;

import com.railway.agent.common.AccessControl;
import com.railway.agent.common.MaskingUtil;
import com.railway.agent.common.ServiceProperties;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.IdGenerator;
import com.railway.agent.contract.ServiceHeaders;
import com.railway.agent.contract.ServiceTokenCodec;
import com.railway.agent.mcp.repository.McpRepository;
import com.railway.agent.mcp.service.McpToolService;
import com.railway.agent.mcp.vo.McpHealthVO;
import com.railway.agent.mcp.vo.ToolCandidateVO;
import com.railway.agent.mcp.vo.ToolInvokeVO;
import com.railway.agent.mcp.vo.ToolResultVO;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** MCP 工具治理实现；Java 域负责全部安全决策，Python/远程服务只执行工具。 */
@Service
public class McpToolServiceImpl implements McpToolService {
    /** 最多执行三次，覆盖首次和两次重试。 */
    private static final int MAX_ATTEMPTS = 3;
    /** 演示工具输出和实时 JSON-RPC 共用的结果字段。 */
    private static final String OUTPUT = "output";
    /** tools/list 分页上限，防止远端无限游标导致管理请求长期挂起。 */
    private static final int MAX_DISCOVERY_PAGES = 20;
    /** 单次发现最多写入五百个工具，避免异常上游耗尽数据库和页面资源。 */
    private static final int MAX_DISCOVERED_TOOLS = 500;
    /** 原始 MCP 工具名保存在 Schema 扩展中，本地工具代码使用服务 ID 命名空间。 */
    private static final String REMOTE_NAME_EXTENSION = "x-railway-mcp-tool-name";
    /** 持久化数据访问。 */
    private final McpRepository repository;
    /** JSON Schema 解析和 JSON-RPC 序列化。 */
    private final ObjectMapper mapper;
    /** 服务间签名令牌签发器。 */
    private final ServiceTokenCodec codec;
    /** 当前服务名，写入签名令牌来源。 */
    private final ServiceProperties properties;
    /** 工具级共享限流器。 */
    private final McpRateLimiter rateLimiter;
    /** 可复用 HTTP 客户端。 */
    private final HttpClient httpClient;
    /** demo 使用本地确定性结果，live 访问真实 MCP 端点。 */
    private final boolean demoMode;
    /** 实时请求默认读取超时。 */
    private final int readTimeoutMs;

    /** 注入治理协作者并创建受限 HTTP 客户端。 */
    public McpToolServiceImpl(McpRepository repository, ObjectMapper mapper, ServiceTokenCodec codec,
                              ServiceProperties properties, McpRateLimiter rateLimiter,
                              @Value("${app.mcp.mode:demo}") String mode,
                              @Value("${app.mcp.connect-timeout-ms:5000}") int connectTimeoutMs,
                              @Value("${app.mcp.read-timeout-ms:15000}") int readTimeoutMs) {
        this.repository = repository;
        this.mapper = mapper;
        this.codec = codec;
        this.properties = properties;
        this.rateLimiter = rateLimiter;
        this.demoMode = !"live".equalsIgnoreCase(mode);
        this.readTimeoutMs = Math.max(1000, readTimeoutMs);
        // HTTP 客户端只限制连接阶段，单次读取超时按工具配置动态设置。
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(Math.max(1000, connectTimeoutMs))).build();
    }

    /** 返回应用绑定且当前用户已经授权的工具目录。 */
    @Override
    public List<ToolCandidateVO> tools(CallContext context, long appId) {
        // 内部调用也必须再次校验租户，不能只依赖网关。
        AccessControl.requireTenant(context);
        List<ToolCandidateVO> result = new ArrayList<>();
        for (Map<String, Object> tool : repository.appTools(appId, context.tenantId())) {
            String code = text(tool, "tool_code");
            String permission = text(tool, "permission_code");
            // 目录与执行使用同一授权规则，避免模型看到实际无法调用的工具。
            if (!authorized(context, code, permission)) {
                continue;
            }
            try {
                // Schema 原样解析为 Map，保持 required、enum 和嵌套定义不丢失。
                Map<String, Object> schema = mapper.convertValue(
                        mapper.readTree(text(tool, "schema_json")), Map.class);
                result.add(new ToolCandidateVO(number(tool, "tool_id"), code, text(tool, "tool_name"),
                        text(tool, "risk_level"), schema, number(tool, "timeout_ms")));
            } catch (Exception ex) {
                // 损坏的工具 Schema 不暴露给模型，也不回退为无校验调用。
                throw new ApiException(503, "Tool schema is invalid", "INTERNAL_ERROR", "TOOL_SCHEMA_INVALID");
            }
        }
        return List.copyOf(result);
    }

    /** 执行一个经过完整治理的工具调用。 */
    @Override
    public ToolResultVO invoke(CallContext context, ToolInvokeVO request) {
        AccessControl.requireTenant(context);
        // 控制器已经校验非空，这里对内部直接调用再次防御。
        if (request == null || request.toolCode() == null || request.arguments() == null) {
            throw ApiException.badRequest("Tool code and arguments are required");
        }
        Map<String, Object> tool = repository.tool(request.toolCode(), context.tenantId());
        // 未发布、离线、熔断打开或不健康的工具一律拒绝。
        ensureCallable(tool);
        long appId = request.appId() == null ? 0L : request.appId();
        long runId = request.runId() == null ? 0L : request.runId();
        // Agent 运行必须绑定应用；公开调试 appId=0 时跳过绑定检查。
        if (appId > 0 && !repository.bound(appId, number(tool, "tool_id"), context.tenantId())) {
            throw ApiException.forbidden("Tool is not bound to this application");
        }
        String permission = text(tool, "permission_code");
        // 权限码和有效临时授权满足其一即可。
        if (!authorized(context, request.toolCode(), permission)) {
            throw ApiException.forbidden("Tool permission denied");
        }
        // 参数校验必须先于限流和幂等 claim，避免非法参数消耗配额。
        validateSchema(text(tool, "schema_json"), request.arguments());
        if (!rateLimiter.tryAcquire(context.tenantId(), request.toolCode(), number(tool, "rate_limit_qps"))) {
            throw ApiException.quota("Tool rate limit exceeded");
        }

        // 参数递归规范化后计算哈希，保证语义相同但键顺序不同的对象共享幂等结果。
        String argumentHash = hash(mapper.writeValueAsString(canonical(request.arguments())));
        boolean idempotent = number(tool, "idempotent_flag") == 1;
        // 非幂等工具每次生成新键；幂等工具优先使用公开幂等键，否则使用运行 ID。
        String identity = idempotent
                ? (request.idempotencyKey() == null || request.idempotencyKey().isBlank()
                    ? "run:" + runId : "key:" + request.idempotencyKey())
                : "unique:" + IdGenerator.nextHex();
        String requestKey = "mcp:" + hash(context.tenantId() + ":" + context.userId() + ":" + appId
                + ":" + request.toolCode() + ":" + identity);

        // 读取已有结果，COMPLETED 直接返回首次输出，PROCESSING 拒绝并发重复执行。
        Map<String, Object> existing = repository.invocation(requestKey);
        // FAILED 记录允许后续安全重试，其余已存在状态必须返回首次结果或受控冲突。
        if (existing != null && !"FAILED".equals(text(existing, "state"))) {
            return existingResult(existing);
        }
        // 唯一主键 claim 失败时重新读取，由其他实例的处理结果决定返回或冲突。
        if (!repository.claimInvocation(requestKey, argumentHash)) {
            existing = repository.invocation(requestKey);
            if (existing == null) {
                throw ApiException.conflict("Duplicate tool invocation is being processed");
            }
            return existingResult(existing);
        }

        long started = System.nanoTime();
        int retries = 0;
        RuntimeException lastError = null;
        // 有界重试：客户端参数/权限错误立即停止，网络和 5xx 错误最多重试两次。
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                Map<String, Object> output = execute(tool, request.arguments(), context, runId);
                long costMs = elapsedMs(started);
                Map<String, Object> result = new LinkedHashMap<>();
                result.put(OUTPUT, output);
                result.put("costMs", costMs);
                result.put("idempotentHit", false);
                // 先持久化幂等回执，再记录审计；重试请求不会再次触发上游副作用。
                repository.completeInvocation(requestKey, mapper.writeValueAsString(result));
                repository.recordSuccess(number(tool, "tool_id"), costMs);
                repository.log(context.tenantId(), context.userId(), runId, appId, request.toolCode(),
                        masked(request.arguments()), masked(output), "SUCCESS", costMs, retries,
                        requestKey, null, context.traceId());
                return new ToolResultVO(output, costMs, false);
            } catch (ApiException ex) {
                lastError = ex;
                if (ex.getCode() < 500) {
                    break;
                }
            } catch (Exception ex) {
                // 不把供应商堆栈或敏感响应暴露给调用方。
                lastError = new ApiException(502, "Tool invocation failed");
            }
            retries++;
            if (attempt + 1 < MAX_ATTEMPTS) {
                try {
                    // 200ms、400ms 的短退避足以覆盖瞬时网络抖动，并保持总时长有界。
                    Thread.sleep(100L * (1L << Math.min(retries, 2)));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        long costMs = elapsedMs(started);
        String errorCode = lastError instanceof ApiException api ? api.getErrorCode() : "TOOL_ERROR";
        // 失败记录允许后续重试，同时连续三次失败会自动打开熔断并下线工具。
        repository.failInvocation(requestKey, errorCode);
        repository.recordFailure(number(tool, "tool_id"));
        repository.log(context.tenantId(), context.userId(), runId, appId, request.toolCode(),
                masked(request.arguments()), masked(Map.of("error", "Tool temporarily unavailable")),
                "FAILED", costMs, retries, requestKey, errorCode, context.traceId());
        throw new ApiException(503, "Tool temporarily unavailable", "INTERNAL_ERROR", "TOOL_UNAVAILABLE");
    }

    /** 探测 MCP 服务健康状态。 */
    @Override
    public McpHealthVO health(CallContext context, long serverId) {
        AccessControl.require(context, "tool:manage");
        Map<String, Object> server = repository.server(serverId, context.tenantId());
        long started = System.nanoTime();
        String health = "HEALTHY";
        if (!demoMode) {
            try {
                // 基线使用 GET 探测；生产可替换为带认证的 MCP initialize。
                URI endpoint = safeEndpoint(text(server, "endpoint_url"));
                HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(3))
                        .header("Accept", "application/json").GET().build();
                HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
                health = response.statusCode() < 500 ? "HEALTHY" : "UNHEALTHY";
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                health = "UNHEALTHY";
            } catch (Exception ex) {
                health = "UNHEALTHY";
            }
        }
        // 健康结果持久化，工具目录查询会立即使用最新状态。
        repository.updateServerHealth(serverId, context.tenantId(), health);
        return new McpHealthVO(serverId, health, elapsedMs(started), demoMode ? "DEMO" : "LIVE");
    }

    /** demo 返回本地目录；live 调用 tools/list 并原子同步受治理元数据。 */
    @Override
    public List<Map<String, Object>> discover(CallContext context, long serverId) {
        AccessControl.require(context, "tool:manage");
        // server 查询同时验证租户归属，不存在时返回 404，普通用户无法读取端点配置。
        Map<String, Object> server = repository.server(serverId, context.tenantId());
        if (demoMode) {
            return repository.discover(serverId, context.tenantId());
        }
        try {
            // 网络请求不持有数据库事务；完整解析成功后才一次性写入本地注册表。
            List<Map<String, Object>> discovered = fetchRemoteTools(server, context);
            repository.saveDiscoveredTools(serverId, context.tenantId(), discovered);
        } catch (InterruptedException interrupted) {
            // 中断必须恢复线程标记，并把服务健康状态落库为不可用。
            Thread.currentThread().interrupt();
            repository.updateServerHealth(serverId, context.tenantId(), "UNHEALTHY");
            throw new ApiException(503, "MCP discovery was interrupted", "INTERNAL_ERROR", "MCP_DISCOVERY_INTERRUPTED");
        } catch (ApiException ex) {
            // 受控上游错误保留原错误码，同时确保下次工具目录能看到服务异常。
            repository.updateServerHealth(serverId, context.tenantId(), "UNHEALTHY");
            throw ex;
        } catch (Exception ex) {
            // 不向上游或调用方泄漏端点、响应正文和网络异常细节。
            repository.updateServerHealth(serverId, context.tenantId(), "UNHEALTHY");
            throw new ApiException(502, "MCP discovery failed", "INTERNAL_ERROR", "MCP_DISCOVERY_FAILED");
        }
        return repository.discover(serverId, context.tenantId());
    }

    /** 校验工具当前是否可执行。 */
    private void ensureCallable(Map<String, Object> tool) {
        String status = text(tool, "status");
        if (!"APPROVED".equals(status) && !"ONLINE".equals(status)) {
            throw ApiException.forbidden("Tool is not approved for use");
        }
        if (!"HEALTHY".equals(text(tool, "health_status")) || "OPEN".equals(text(tool, "circuit_state"))) {
            throw new ApiException(503, "Tool is temporarily unavailable", "INTERNAL_ERROR", "TOOL_UNAVAILABLE");
        }
    }

    /** 统一权限码和临时授权判断。 */
    private boolean authorized(CallContext context, String toolCode, String permissionCode) {
        return context.hasPermission(permissionCode)
                || repository.hasGrant(context.userId(), context.tenantId(), toolCode, permissionCode);
    }

    /** 解析并递归校验 JSON Schema 白名单子集。 */
    private void validateSchema(String schemaJson, Map<String, Object> arguments) {
        try {
            JsonNode schema = mapper.readTree(schemaJson);
            // 根 Schema 必须是对象，否则拒绝执行而不是猜测参数结构。
            if (!schema.path("type").asString("object").equals("object")) {
                throw ApiException.badRequest("Tool schema root must be an object");
            }
            validateObject(schema, arguments, "arguments");
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.badRequest("Invalid tool schema");
        }
    }

    /** 校验 required、未知字段、嵌套对象和数组元素。 */
    private void validateObject(JsonNode schema, Map<?, ?> values, String path) {
        JsonNode properties = schema.path("properties");
        // 必填字段必须存在且非空，空字符串不满足 NotBlank 语义。
        for (JsonNode required : schema.path("required")) {
            String key = required.asString();
            if (!values.containsKey(key) || values.get(key) == null
                    || values.get(key) instanceof String blank && blank.isBlank()) {
                throw ApiException.badRequest("Missing tool parameter: " + path + "." + key);
            }
        }
        for (Map.Entry<?, ?> entry : values.entrySet()) {
            String key = String.valueOf(entry.getKey());
            JsonNode property = properties.path(key);
            // 未在 Schema 中声明的字段一律拒绝，防止隐藏参数进入上游。
            if (property.isMissingNode()) {
                throw ApiException.badRequest("Unknown tool parameter: " + path + "." + key);
            }
            validateValue(property, entry.getValue(), path + "." + key);
        }
    }

    /** 校验基础类型、enum、数值边界、字符串长度和数组。 */
    @SuppressWarnings("unchecked")
    private void validateValue(JsonNode schema, Object value, String path) {
        if (value == null) {
            throw ApiException.badRequest("Tool parameter cannot be null: " + path);
        }
        String type = schema.path("type").asString("string");
        boolean valid = switch (type) {
            case "string" -> value instanceof String;
            case "integer" -> value instanceof Number number && number.doubleValue() % 1 == 0;
            case "number" -> value instanceof Number;
            case "boolean" -> value instanceof Boolean;
            case "object" -> value instanceof Map<?, ?>;
            case "array" -> value instanceof List<?>;
            default -> false;
        };
        if (!valid) {
            throw ApiException.badRequest("Invalid type for tool parameter: " + path);
        }
        // 枚举按 JSON 值比较，避免简单字符串包含匹配造成误放行。
        if (schema.has("enum")) {
            JsonNode actual = mapper.valueToTree(value);
            boolean matched = false;
            for (JsonNode allowed : schema.path("enum")) {
                if (actual.equals(allowed)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                throw ApiException.badRequest("Tool parameter is outside allowed values: " + path);
            }
        }
        if (value instanceof Number number) {
            if (number.doubleValue() < schema.path("minimum").asDouble(Double.MIN_VALUE)) {
                throw ApiException.badRequest("Tool parameter is below minimum: " + path);
            }
            if (number.doubleValue() > schema.path("maximum").asDouble(Double.MAX_VALUE)) {
                throw ApiException.badRequest("Tool parameter is above maximum: " + path);
            }
        }
        if (value instanceof String string) {
            if (string.length() < schema.path("minLength").asInt(0)
                    || string.length() > schema.path("maxLength").asInt(Integer.MAX_VALUE)) {
                throw ApiException.badRequest("Tool parameter length is invalid: " + path);
            }
        }
        // 嵌套对象继续执行同样的未知字段和必填校验。
        if (value instanceof Map<?, ?> map && type.equals("object")) {
            validateObject(schema, map, path);
        }
        // 数组按 items Schema 逐项校验，拒绝把对象误传为标量数组。
        if (value instanceof List<?> list && type.equals("array") && schema.has("items")) {
            for (int index = 0; index < list.size(); index++) {
                validateValue(schema.path("items"), list.get(index), path + "[" + index + "]");
            }
        }
    }

    /** 执行演示工具或实时 MCP JSON-RPC 调用。 */
    private Map<String, Object> execute(Map<String, Object> tool, Map<String, Object> arguments,
                                        CallContext context, long runId) throws Exception {
        if (demoMode) {
            return demoOutput(String.valueOf(tool.get("tool_code")), arguments);
        }
        Map<String, Object> server = repository.server(number(tool, "server_id"), context.tenantId());
        // 自动发现的本地代码带服务命名空间，真正发送给远端的是 Schema 中保存的原始工具名。
        Map<String, Object> params = Map.of("name", remoteToolName(tool), "arguments", arguments,
                "context", Map.of("tenantId", context.tenantId(), "userId", context.userId(),
                        "runId", runId, "traceId", context.traceId() == null ? "" : context.traceId()));
        // 工具超时不能超过服务全局读取超时，且最低保留一秒避免立即失败。
        long timeout = Math.min(readTimeoutMs, Math.max(1000, number(tool, "timeout_ms")));
        JsonNode result = rpc(server, context,
                text(tool, "method_name").isBlank() ? "tools/call" : text(tool, "method_name"),
                params, timeout);
        // Agent 契约要求对象输出；标量结果包在固定 result 字段中。
        return result.isObject() ? mapper.convertValue(result, Map.class) : Map.of("result", result);
    }

    /** 分页读取远端 tools/list，并把白名单字段转换为本地注册命令。 */
    private List<Map<String, Object>> fetchRemoteTools(Map<String, Object> server,
                                                       CallContext context) throws Exception {
        List<Map<String, Object>> discovered = new ArrayList<>();
        Map<String, Object> params = new LinkedHashMap<>();
        String cursor = "";
        // 有界分页避免恶意 nextCursor 无限循环，也限制单次管理请求的数据库写入量。
        for (int page = 0; page < MAX_DISCOVERY_PAGES; page++) {
            params.clear();
            if (!cursor.isBlank()) {
                params.put("cursor", cursor);
            }
            JsonNode result = rpc(server, context, "tools/list", params, readTimeoutMs);
            JsonNode remoteTools = result.path("tools");
            if (!remoteTools.isArray()) {
                throw new ApiException(502, "MCP tools/list result is invalid", "INTERNAL_ERROR", "MCP_DISCOVERY_INVALID");
            }
            for (JsonNode remote : remoteTools) {
                String name = remote.path("name").asString("");
                if (!remote.isObject() || name.isBlank() || discovered.size() >= MAX_DISCOVERED_TOOLS) {
                    throw new ApiException(502, "MCP tool metadata is invalid", "INTERNAL_ERROR", "MCP_DISCOVERY_INVALID");
                }
                // 只接受对象 inputSchema；缺失时使用最保守的空对象 Schema。
                JsonNode inputSchema = remote.path("inputSchema");
                ObjectNode schema = inputSchema.isObject()
                        ? (ObjectNode) inputSchema.deepCopy()
                        : mapper.createObjectNode().put("type", "object").set("properties", mapper.createObjectNode());
                schema.put(REMOTE_NAME_EXTENSION, name);
                JsonNode annotations = remote.path("annotations");
                boolean readOnly = annotations.path("readOnlyHint").asBoolean(false);
                boolean destructive = annotations.path("destructiveHint").asBoolean(true);
                boolean idempotentHint = annotations.path("idempotentHint").asBoolean(false);
                String code = discoveredToolCode(number(server, "server_id"), name);
                Map<String, Object> command = new LinkedHashMap<>();
                command.put("toolCode", code);
                command.put("toolName", truncate(name, 128));
                command.put("description", truncate(remote.path("description").asString(""), 1024));
                command.put("schemaJson", mapper.writeValueAsString(schema));
                command.put("permissionCode", truncate("tool:" + code, 128));
                // 未声明只读且默认破坏性的远端工具按 HIGH 处理，强制管理员显式审核。
                command.put("riskLevel", readOnly ? "READ" : destructive ? "HIGH" : "WRITE");
                command.put("idempotent", readOnly || idempotentHint ? 1 : 0);
                discovered.add(command);
            }
            cursor = result.path("nextCursor").asString("");
            if (cursor.isBlank()) {
                return discovered;
            }
        }
        throw new ApiException(502, "MCP tools/list pagination limit exceeded", "INTERNAL_ERROR", "MCP_DISCOVERY_LIMIT");
    }

    /** 生成稳定且全局唯一的本地工具代码，原始名称仍保存在 Schema 扩展中。 */
    private String discoveredToolCode(long serverId, String remoteName) {
        // 替换空白和标点，避免工具代码进入日志、权限码或前端选择器时产生歧义。
        String normalized = remoteName.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        if (normalized.isBlank()) {
            normalized = "tool";
        }
        String code = "mcp." + serverId + "." + normalized;
        // 超长名称使用 SHA-256 后缀，既满足字段长度又避免简单截断造成碰撞。
        if (code.length() > 128) {
            code = "mcp." + serverId + "." + normalized.substring(0, Math.min(80, normalized.length()))
                    + "." + hash(remoteName).substring(0, 12);
        }
        return code;
    }

    /** 发送带服务身份上下文的 JSON-RPC 请求，并统一转换为受控上游错误。 */
    private JsonNode rpc(Map<String, Object> server, CallContext context, String method,
                         Map<String, Object> params, long timeoutMs) throws Exception {
        URI endpoint = safeEndpoint(text(server, "endpoint_url"));
        // JSON-RPC id 使用雪花整数，响应必须回传同一个值，避免错配并发请求。
        long requestId = IdGenerator.next();
        Map<String, Object> payload = Map.of("jsonrpc", "2.0", "id", requestId,
                "method", method, "params", params);
        HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header(ServiceHeaders.SERVICE_TOKEN, codec.issue(properties.getName(), context))
                .header(ServiceHeaders.SERVICE_NAME, properties.getName())
                .header(ServiceHeaders.TENANT_ID, String.valueOf(context.tenantId()))
                .header(ServiceHeaders.USER_ID, String.valueOf(context.userId()))
                .header(ServiceHeaders.TRACE_ID, context.traceId() == null ? "" : context.traceId())
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload))).build();
        HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        // 上游 4xx/5xx 和超过 8 MiB 的响应都视为依赖失败，不把正文直接返回给用户。
        if (response.statusCode() >= 400 || response.body().length > 8 * 1024 * 1024) {
            throw new ApiException(502, "MCP upstream error", "INTERNAL_ERROR", "MCP_UPSTREAM_ERROR");
        }
        JsonNode root = mapper.readTree(new String(response.body(), StandardCharsets.UTF_8));
        if (!root.isObject() || root.hasNonNull("error")
                || root.path("id").asLong(Long.MIN_VALUE) != requestId || !root.has("result")) {
            throw new ApiException(502, "MCP RPC error", "INTERNAL_ERROR", "MCP_RPC_ERROR");
        }
        return root.path("result");
    }

    /** 读取自动发现工具保存的原始远端名称；旧注册工具继续直接使用 tool_code。 */
    private String remoteToolName(Map<String, Object> tool) {
        try {
            String remoteName = mapper.readTree(text(tool, "schema_json"))
                    .path(REMOTE_NAME_EXTENSION).asString("");
            return remoteName.isBlank() ? text(tool, "tool_code") : remoteName;
        } catch (Exception ex) {
            // Schema 损坏已在调用前校验；此处回退仅用于保证错误信息不掩盖原始治理失败。
            return text(tool, "tool_code");
        }
    }

    /** 按数据库字段长度安全截断远端文本，避免异常元数据导致写入失败。 */
    private String truncate(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    /** 返回与单体演示一致的确定性轨交工具输出。 */
    private Map<String, Object> demoOutput(String code, Map<String, Object> arguments) {
        return switch (code) {
            case "rail.fault.query" -> Map.of("benchId", arguments.getOrDefault("benchId", "BENCH-A03"),
                    "code", "PTO_017", "severity", "WARNING", "message", "升弓联锁信号异常",
                    "recommendedAction", "检查联锁输入与升弓电磁阀");
            case "rail.manual.search" -> Map.of("results", List.of(Map.of("docId", 10101,
                    "page", 18, "title", "受电弓安全操作规程", "snippet", "检查控制电源、气路压力与升弓电磁阀状态。")));
            case "rail.bench.reset" -> Map.of("benchId", arguments.get("benchId"), "reset", true,
                    "message", "演示环境：台架复位指令已模拟执行");
            case "edu.course.get" -> Map.of("courseId", arguments.getOrDefault("courseId", "RAIL-101"),
                    "name", "牵引系统实训", "progress", 68, "nextLesson", "受电弓联锁故障排查");
            case "rag.document.parse" -> Map.of("docId", arguments.get("docId"), "status", "PARSED", "chunks", 12);
            default -> Map.of("success", true, "tool", code, "echo", arguments);
        };
    }

    /** 将已有幂等记录转换为回执。 */
    private ToolResultVO existingResult(Map<String, Object> existing) {
        String state = text(existing, "state");
        if ("COMPLETED".equals(state)) {
            try {
                // 持久化回执已经包含首次输出和耗时，命中时只把幂等标记改为 true。
                ToolResultVO saved = mapper.convertValue(
                        mapper.readTree(String.valueOf(existing.get("response_json"))), ToolResultVO.class);
                return new ToolResultVO(saved.output(), saved.costMs(), true);
            } catch (Exception ex) {
                throw new ApiException(409, "Stored tool result is invalid", "REQUEST_CONFLICT", "IDEMPOTENCY_RESULT_INVALID");
            }
        }
        if ("FAILED".equals(state)) {
            // 失败记录由 claimInvocation 恢复为 PROCESSING，正常流程不会到这里。
            throw ApiException.conflict("Previous tool invocation failed");
        }
        throw ApiException.conflict("Duplicate tool invocation is being processed");
    }

    /** 限制 MCP 端点只能是 HTTP/HTTPS，阻断 file 等本地协议。 */
    private URI safeEndpoint(String endpoint) {
        try {
            URI uri = URI.create(endpoint);
            if (uri.getHost() == null || !("http".equalsIgnoreCase(uri.getScheme())
                    || "https".equalsIgnoreCase(uri.getScheme()))) {
                throw new IllegalArgumentException("Unsupported MCP endpoint");
            }
            return uri;
        } catch (Exception ex) {
            throw new ApiException(502, "Invalid MCP endpoint", "INTERNAL_ERROR", "MCP_ENDPOINT_INVALID");
        }
    }

    /** 递归排序 Map 键，生成稳定参数 JSON。 */
    private Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((key, item) -> sorted.put(String.valueOf(key), canonical(item)));
            return sorted;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(this::canonical).toList();
        }
        return value;
    }

    /** 对输入或输出 JSON 应用统一脱敏规则。 */
    private String masked(Object value) {
        try {
            return MaskingUtil.mask(mapper.writeValueAsString(value));
        } catch (Exception ex) {
            // 序列化失败时保存固定占位，不阻断已经完成的工具调用。
            return MaskingUtil.mask("{\"redacted\":true}");
        }
    }

    /** 计算 SHA-256 十六进制哈希。 */
    private String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            // SHA-256 是 JDK 必选算法，异常属于不可恢复环境错误。
            throw new IllegalStateException("Unable to hash tool request", ex);
        }
    }

    /** 将纳秒耗时转换为毫秒，避免负数和时间精度噪声。 */
    private long elapsedMs(long startedNanos) {
        return Math.max(0, (System.nanoTime() - startedNanos) / 1_000_000);
    }

    /** 安全读取文本列，null 统一转换为空字符串。 */
    private String text(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    /** 安全读取数值列，null 或非数值返回零。 */
    private int number(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value instanceof Number number ? number.intValue() : 0;
    }
}
