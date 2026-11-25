package com.railway.agent.api;

import com.railway.agent.common.*;
import com.railway.agent.security.AuditService;
import com.railway.agent.security.AuthUser;
import com.railway.agent.security.PermissionService;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 平台已显式注册管理资源的通用 CRUD 门面。
 * 公开资源名映射到固定的表、ID 和权限契约，客户端无法选择任意 SQL 标识符；
 * 所有数据库操作都保持租户隔离。
 */
@RestController
@RequestMapping("/api/v1/resources")
public class ResourceController {
    /** 一个公开路由标识与其持久化、安全契约之间的不可变映射。 */
    private record Spec(String table, String idColumn, String readPermission, String writePermission) {}

    /** 封闭的资源注册表；未知资源在构建任何查询之前就会被拒绝。 */
    private static final Map<String, Spec> SPECS = Map.ofEntries(
            Map.entry("tenants", new Spec("sys_tenant", "tenant_id", "sys:tenant:manage", "sys:tenant:manage")),
            Map.entry("orgs", new Spec("sys_org", "org_id", "sys:org:manage", "sys:org:manage")),
            Map.entry("depts", new Spec("sys_dept", "dept_id", "sys:org:manage", "sys:org:manage")),
            Map.entry("users", new Spec("sys_user", "user_id", "sys:user:manage", "sys:user:manage")),
            Map.entry("groups", new Spec("sys_user_group", "group_id", "sys:group:manage", "sys:group:manage")),
            Map.entry("roles", new Spec("sys_role", "role_id", "sys:role:grant", "sys:role:grant")),
            Map.entry("data-scopes", new Spec("sys_data_scope", "scope_id", "sys:role:grant", "sys:role:grant")),
            Map.entry("quotas", new Spec("sys_tenant_quota", "quota_id", "usage:view", "quota:manage")),
            Map.entry("approvals", new Spec("sys_approval", "approval_id", "approval:view", "sys:approval:handle")),
            Map.entry("approval-nodes", new Spec("sys_approval_node", "node_id", "approval:view", "sys:approval:handle")),
            Map.entry("tool-grants", new Spec("sys_tool_grant", "grant_id", "tool:grant", "tool:grant")),
            Map.entry("export-logs", new Spec("sys_export_log", "log_id", "audit:log:query", "export:data")),
            Map.entry("bills", new Spec("sys_bill", "bill_id", "usage:bill:view", "budget:manage")),
            Map.entry("changes", new Spec("sys_change_record", "change_id", "change:manage", "change:manage")),
            Map.entry("webhooks", new Spec("sys_webhook", "webhook_id", "integration:manage", "integration:manage")),
            Map.entry("oauth-clients", new Spec("sys_oauth_client", "client_id", "integration:manage", "integration:manage")),
            Map.entry("dicts", new Spec("sys_dict", "dict_id", "sys:dict:manage", "sys:dict:manage")),
            Map.entry("lifecycle-policies", new Spec("sys_lifecycle_policy", "policy_id", "lifecycle:manage", "lifecycle:manage")),
            Map.entry("dr-plans", new Spec("sys_dr_plan", "plan_id", "dr:manage", "dr:manage")),
            Map.entry("compliance-items", new Spec("sys_compliance_item", "item_id", "compliance:view", "compliance:view")),
            Map.entry("apps", new Spec("agt_app", "app_id", "agent:app:list", "agent:app:edit")),
            Map.entry("app-tools", new Spec("agt_app_tool", "id", "agent:app:list", "agent:app:edit")),
            Map.entry("messages", new Spec("agt_message", "msg_id", "monitor:run:view", "monitor:run:view")),
            Map.entry("token-usage", new Spec("agt_token_usage", "usage_id", "usage:view", "usage:view")),
            Map.entry("tool-logs", new Spec("agt_tool_invoke_log", "log_id", "monitor:run:view", "monitor:run:view")),
            Map.entry("app-versions", new Spec("agt_app_version", "version_id", "agent:app:list", "agent:app:edit")),
            Map.entry("prompt-templates", new Spec("agt_prompt_template", "template_id", "prompt:manage", "prompt:manage")),
            Map.entry("prompt-versions", new Spec("agt_prompt_version", "version_id", "prompt:manage", "prompt:manage")),
            Map.entry("prompt-fragments", new Spec("agt_prompt_fragment", "fragment_id", "prompt:manage", "prompt:manage")),
            Map.entry("prompt-experiments", new Spec("agt_prompt_abtest", "experiment_id", "prompt:manage", "prompt:manage")),
            Map.entry("mcp-servers", new Spec("agt_mcp_server", "server_id", "tool:manage", "tool:manage")),
            Map.entry("tools", new Spec("agt_tool", "tool_id", "tool:manage", "tool:manage")),
            Map.entry("sessions", new Spec("agt_session", "session_id", "monitor:run:view", "monitor:run:view")),
            Map.entry("runs", new Spec("agt_run", "run_id", "monitor:run:view", "monitor:run:view")),
            Map.entry("workflow-tasks", new Spec("agt_workflow_task", "task_id", "monitor:run:view", "monitor:run:view")),
            Map.entry("memories", new Spec("agt_memory", "memory_id", "memory:view", "memory:clear")),
            Map.entry("datasets", new Spec("kb_dataset", "dataset_id", "kb:manage", "kb:manage")),
            Map.entry("documents", new Spec("kb_document", "doc_id", "kb:manage", "kb:doc:upload")),
            Map.entry("chunks", new Spec("kb_chunk", "chunk_id", "kb:manage", "kb:manage")),
            Map.entry("archive-logs", new Spec("kb_archive_log", "archive_id", "lifecycle:manage", "lifecycle:manage")),
            Map.entry("models", new Spec("agt_model_config", "model_id", "model:manage", "model:manage")),
            Map.entry("model-routes", new Spec("agt_model_route", "route_id", "model:manage", "model:manage")),
            Map.entry("eval-cases", new Spec("agt_eval_case", "case_id", "eval:view", "eval:run:create")),
            Map.entry("eval-runs", new Spec("agt_eval_run", "eval_run_id", "eval:view", "eval:run:create")),
            Map.entry("eval-results", new Spec("agt_eval_result", "result_id", "eval:view", "eval:view")),
            Map.entry("risk-rules", new Spec("agt_risk_rule", "rule_id", "risk:rule:manage", "risk:rule:manage")),
            Map.entry("risk-hits", new Spec("agt_risk_hit", "hit_id", "risk:hit:view", "risk:rule:manage"))
    );

    /** 归属和审计字段由服务端管理，所有客户端写入都必须拒绝这些字段。 */
    private static final Set<String> RESERVED = Set.of("tenantId", "createTime", "updateTime", "createBy", "delFlag");
    /** 已知时间列在绑定 JDBC 参数前会将 ISO 时间字符串规范化。 */
    private static final Set<String> TIME_FIELDS = Set.of("expireTime", "startTime", "endTime", "finishTime", "actionTime", "lastHeartbeat", "lastActiveTime", "lastLoginTime", "lockedUntil", "publishedTime", "lastRunTime", "nextRunTime", "lastDrillTime", "dueDate", "lastDeliveryTime", "lastUsedTime", "lastHitTime");
    /** 以 ID 结尾但实际保存不透明字符串的业务字段，不能按数字主键解析。 */
    private static final Set<String> NON_NUMERIC_IDS = Set.of("resourceId", "targetId", "traceId", "vectorId");
    /** 输出时需要脱敏、写入前需要编码的 camelCase 敏感字段。 */
    private static final Set<String> SENSITIVE_FIELDS = Set.of("password", "clientSecret", "secret", "apiKeyRef");
    /** 通用 API 响应离开服务端前需要脱敏的 snake_case 数据库列。 */
    private static final Set<String> SENSITIVE_KEYS = Set.of("password", "client_secret", "secret", "api_key_ref");
    /** 客户端明文必须先经过 PasswordEncoder 转换才能写入的字段。 */
    private static final Map<String, String> ENCODED_SECRET_FIELDS = Map.of("sys_user", "password", "sys_oauth_client", "clientSecret");
    /** 列名转换前限制 JSON 属性名只能使用安全的 ASCII 标识符。 */
    private static final Pattern SAFE_KEY = Pattern.compile("^[A-Za-z][A-Za-z0-9]*(?:_[A-Za-z0-9]+)*$");
    /** 返回给编辑器的固定非敏感占位符；原样回传表示保留已有值。 */
    private static final String MASK = "********";

    /** 执行白名单内的租户级 CRUD，并完成 camelCase/snake_case 转换。 */
    private final JdbcRepository repository;
    /** 按资源应用对应的读写权限码。 */
    private final PermissionService permissions;
    /** 将新建、更新和删除元数据追加到审计链。 */
    private final AuditService audit;
    /** 客户端重试携带 Idempotency-Key 的通用写入时防止重复执行。 */
    private final IdempotencyService idempotency;
    /** 将嵌套 JSON 字段序列化为数据库兼容的文本。 */
    private final tools.jackson.databind.ObjectMapper objectMapper;
    /** 对用户密码和 OAuth 客户端密钥做哈希，而不是保存明文。 */
    private final PasswordEncoder passwordEncoder;

    /** 注入持久化、授权、审计、序列化和密钥编码协作者。 */
    public ResourceController(JdbcRepository repository, PermissionService permissions, AuditService audit,
                              IdempotencyService idempotency, tools.jackson.databind.ObjectMapper objectMapper,
                              PasswordEncoder passwordEncoder) {
        this.repository = repository;
        this.permissions = permissions;
        this.audit = audit;
        this.idempotency = idempotency;
        this.objectMapper = objectMapper;
        this.passwordEncoder = passwordEncoder;
    }

    /** 分页列出某个已注册资源，并脱敏敏感列。 */
    @GetMapping("/{resource}")
    public ApiResponse<PageResult<Map<String, Object>>> list(@AuthenticationPrincipal AuthUser user,
            @PathVariable String resource, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        Spec spec = spec(resource);
        permissions.require(user, spec.readPermission());
        // 仓库执行 LIMIT/OFFSET 前先规范化分页参数。
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), 500);
        List<Map<String, Object>> records = repository.snakeCase(repository.list(spec.table(), user.tenantId(), safePage, safeSize))
                .stream().map(this::mask).toList();
        return ApiResponse.ok(new PageResult<>(records, repository.count(spec.table(), user.tenantId()), safePage, safeSize));
    }

    /** 读取一条租户所有的记录；不存在时返回统一的未找到响应。 */
    @GetMapping("/{resource}/{id}")
    public ApiResponse<Map<String, Object>> get(@AuthenticationPrincipal AuthUser user, @PathVariable String resource, @PathVariable long id) {
        Spec spec = spec(resource);
        permissions.require(user, spec.readPermission());
        Map<String, Object> value = repository.get(spec.table(), spec.idColumn(), id, user.tenantId());
        if (value == null) {
            throw ApiException.notFound("Resource not found");
        }
        return ApiResponse.ok(mask(repository.snakeCase(value)));
    }

    /** 新建经过清洗的记录，审计生成的 ID，并返回脱敏后的数据。 */
    @PostMapping("/{resource}")
    public ApiResponse<Map<String, Object>> create(@AuthenticationPrincipal AuthUser user, @PathVariable String resource,
            @RequestBody Map<String, Object> body, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        Spec spec = spec(resource);
        permissions.require(user, spec.writePermission());
        requireKey(key);
        String idemKey = user.userId() + ":" + resource + ":create:" + key;
        return ApiResponse.ok(idempotency.execute(idemKey, () -> {
            Map<String, Object> value = repository.insert(spec.table(), spec.idColumn(), user.tenantId(), sanitize(spec, body, true));
            audit.record(user, "RESOURCE_CREATE", resource, String.valueOf(value.get(camel(spec.idColumn()))), Map.of("resource", resource));
            return mask(repository.snakeCase(value));
        }));
    }

    /** 仅更新租户所有记录的允许字段，不允许修改身份字段。 */
    @PutMapping("/{resource}/{id}")
    public ApiResponse<Map<String, Object>> update(@AuthenticationPrincipal AuthUser user, @PathVariable String resource,
            @PathVariable long id, @RequestBody Map<String, Object> body,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        Spec spec = spec(resource);
        permissions.require(user, spec.writePermission());
        requireKey(key);
        String idemKey = user.userId() + ":" + resource + ":update:" + id + ":" + key;
        return ApiResponse.ok(idempotency.execute(idemKey, () -> {
            Map<String, Object> value = repository.update(spec.table(), spec.idColumn(), id, user.tenantId(), sanitize(spec, body, false));
            // 审计仅记录字段名；客户端值可能包含凭据或业务敏感内容。
            audit.record(user, "RESOURCE_UPDATE", resource, String.valueOf(id), Map.of("fields", body.keySet()));
            return mask(repository.snakeCase(value));
        }));
    }

    /** 校验租户归属后软删除记录，保留历史引用所需的数据。 */
    @DeleteMapping("/{resource}/{id}")
    public ApiResponse<Void> delete(@AuthenticationPrincipal AuthUser user, @PathVariable String resource,
            @PathVariable long id, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        Spec spec = spec(resource);
        permissions.require(user, spec.writePermission());
        requireKey(key);
        String idemKey = user.userId() + ":" + resource + ":delete:" + id + ":" + key;
        idempotency.execute(idemKey, () -> {
            if (repository.get(spec.table(), spec.idColumn(), id, user.tenantId()) == null) {
                throw ApiException.notFound("Resource not found");
            }
            repository.softDelete(spec.table(), spec.idColumn(), id, user.tenantId());
            audit.record(user, "RESOURCE_DELETE", resource, String.valueOf(id), Map.of());
            return null;
        });
        return ApiResponse.ok("Deleted", null);
    }

    /** 通过固定注册表解析路由标识；未知资源类型不能被当作 SQL 枚举。 */
    private Spec spec(String resource) {
        Spec spec = SPECS.get(resource);
        if (spec == null) {
            throw ApiException.notFound("Unknown resource type");
        }
        return spec;
    }

    /** 拒绝缺少重试保护的新建、更新和删除请求。 */
    private void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required for write operations");
        }
    }

    /**
     * 将不可信 JSON 字段转换为安全的 JDBC 参数映射。
     * 拒绝保留字段和重复字段名，更新时保留脱敏密钥，写入前哈希编码敏感字段，
     * 校验数字 ID，并规范化嵌套 JSON 和已知时间字段。
     */
    private Map<String, Object> sanitize(Spec spec, Map<String, Object> source, boolean create) {
        Map<String, Object> result = new LinkedHashMap<>();
        String primaryKey = camel(spec.idColumn());
        String encodedSecret = ENCODED_SECRET_FIELDS.get(spec.table());
        source.forEach((key, value) -> {
            if (key == null || !SAFE_KEY.matcher(key).matches()) {
                throw ApiException.badRequest("Invalid resource field name");
            }
            String name = camel(key);
            if (RESERVED.contains(name)) {
                throw ApiException.badRequest("Reserved field cannot be written: " + key);
            }
            if (!create && name.equals(primaryKey)) {
                throw ApiException.badRequest("Resource ID cannot be changed");
            }
            if (result.containsKey(name)) {
                throw ApiException.badRequest("Duplicate resource field: " + key);
            }
            if (value == null) {
                // 在这种类似补丁的通用更新中，null 表示“未提供”，而不是显式写入 SQL NULL。
                return;
            }
            if (name.equals(encodedSecret) || SENSITIVE_FIELDS.contains(name)) {
                if (!(value instanceof String text)) {
                    throw ApiException.badRequest(key + " must be a string");
                }
                if (!create && (text.isBlank() || MASK.equals(text))) {
                    // 编辑器会原样回传掩码；忽略该值，避免覆盖已存储的密钥。
                    return;
                }
                if (name.equals(encodedSecret)) {
                    if (text.isBlank()) {
                        throw ApiException.badRequest(key + " is required");
                    }
                    result.put(name, passwordEncoder.encode(text));
                } else if (!text.isBlank()) {
                    result.put(name, text);
                }
                return;
            }
            if (isIdField(name)) {
                result.put(name, parseId(key, value));
                return;
            }
            if (value instanceof Map<?, ?> || value instanceof List<?>) {
                // 共享 JDBC 模型使用文本保存 JSON 列。
                try {
                    result.put(name, objectMapper.writeValueAsString(value));
                } catch (Exception ex) {
                    throw ApiException.badRequest("Invalid JSON field: " + key);
                }
            } else if (value instanceof String text && TIME_FIELDS.contains(name) && !text.isBlank()) {
                try {
                    result.put(name, OffsetDateTime.parse(text).toLocalDateTime());
                } catch (Exception ex) {
                    try {
                        result.put(name, LocalDateTime.parse(text));
                    } catch (Exception ignored) {
                        // 保留无法识别的时间文本，交由数据库校验，不静默丢弃输入。
                        result.put(name, text);
                    }
                }
            } else {
                result.put(name, value);
            }
        });
        return result;
    }

    /** 只接受非负精确整数 ID；小数、溢出和非数字字符串均返回 400。 */
    private long parseId(String key, Object value) {
        try {
            if (value instanceof String text && !text.matches("\\d+")) {
                throw new NumberFormatException();
            }
            long id = new BigDecimal(value.toString()).longValueExact();
            if (id < 0) {
                throw new NumberFormatException();
            }
            return id;
        } catch (ArithmeticException | NumberFormatException ex) {
            throw ApiException.badRequest(key + " must be a valid numeric ID");
        }
    }

    /** 识别数字 ID 列，同时排除不透明的 trace/target/vector 标识符。 */
    private boolean isIdField(String name) {
        return name.equals("id") || name.endsWith("Id") && !NON_NUMERIC_IDS.contains(name);
    }

    /** 返回响应副本，将已知敏感数据库列替换为固定掩码。 */
    private Map<String, Object> mask(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, value) -> result.put(key, SENSITIVE_KEYS.contains(key) && value != null ? MASK : value));
        return result;
    }

    /** 将数据库 snake_case 列名转换为前端载荷使用的 camelCase 形式。 */
    private String camel(String value) {
        String normalized = value.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
        return Arrays.stream(normalized.split("_")).reduce((a, b) -> a + Character.toUpperCase(b.charAt(0)) + b.substring(1)).orElse(value);
    }
}
