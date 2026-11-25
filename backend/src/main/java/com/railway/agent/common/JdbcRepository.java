package com.railway.agent.common;

import org.springframework.jdbc.core.ColumnMapRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.*;

/**
 * ResourceController 使用的通用租户级 CRUD 仓库。
 * 表名来自白名单，所有字段值均使用绑定参数，数据库 snake_case 列会转换为 camelCase。
 */
@Repository
public class JdbcRepository {
    /** 通用 API 允许访问的表集合；严禁把客户端传入的表名直接拼入 SQL。 */
    private static final Set<String> TABLES = Set.of(
            "sys_tenant", "sys_org", "sys_dept", "sys_user", "sys_user_group", "sys_group_member",
            "sys_role", "sys_user_role", "sys_perm", "sys_role_perm", "sys_data_scope", "sys_tenant_quota",
            "sys_approval", "sys_approval_node", "sys_tool_grant", "sys_export_log", "sys_bill",
            "sys_change_record", "sys_webhook", "sys_oauth_client", "sys_dict", "sys_lifecycle_policy",
            "sys_dr_plan", "sys_compliance_item", "agt_audit_log", "agt_risk_rule", "agt_risk_hit",
            "agt_app", "agt_app_version", "agt_app_tool", "agt_prompt_template", "agt_prompt_version", "agt_prompt_fragment",
            "agt_prompt_abtest", "agt_mcp_server", "agt_tool", "agt_session", "agt_message",
            "agt_run", "agt_step", "agt_workflow_task", "agt_memory", "kb_dataset",
            "kb_document", "kb_chunk", "kb_archive_log", "agt_model_config", "agt_model_route",
            "agt_token_usage", "agt_tool_invoke_log", "agt_eval_case", "agt_eval_run", "agt_eval_result"
    );
    /** 使用位置参数的 JdbcTemplate，处理直接更新和计数查询。 */
    private final JdbcTemplate jdbc;
    /** 命名参数 JDBC 访问器，用于动态生成但仍采用绑定参数的 CRUD 语句。 */
    private final NamedParameterJdbcTemplate named;

    /** 基于同一个数据源封装命名参数支持。 */
    public JdbcRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
    }

    /** 按创建时间倒序返回租户内一页数据，并限制单页最大记录数。 */
    public List<Map<String, Object>> list(String table, long tenantId, int page, int size) {
        validate(table);
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), 500);
        return named.queryForList("SELECT * FROM " + table + " WHERE tenant_id=:tenant AND del_flag=0 ORDER BY create_time DESC, 1 DESC LIMIT :limit OFFSET :offset",
                new MapSqlParameterSource().addValue("tenant", tenantId).addValue("limit", safeSize).addValue("offset", (safePage - 1) * safeSize))
                .stream().map(this::camel).toList();
    }

    /** 返回租户内全部未删除记录；调用方必须自行限制结果规模。 */
    public List<Map<String, Object>> all(String table, long tenantId) {
        validate(table);
        return named.queryForList("SELECT * FROM " + table + " WHERE tenant_id=:tenant AND del_flag=0 ORDER BY create_time DESC, 1 DESC",
                new MapSqlParameterSource().addValue("tenant", tenantId)).stream().map(this::camel).toList();
    }

    /** 统计白名单表内某租户的未删除记录数。 */
    public long count(String table, long tenantId) {
        validate(table);
        Long count = named.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE tenant_id=:tenant AND del_flag=0",
                new MapSqlParameterSource().addValue("tenant", tenantId), Long.class);
        return count == null ? 0 : count;
    }

    /** 查询一条租户拥有的记录；不存在或已软删除时返回 null。 */
    public Map<String, Object> get(String table, String idColumn, long id, long tenantId) {
        validate(table);
        List<Map<String, Object>> rows = named.query("SELECT * FROM " + table + " WHERE " + idColumn + "=:id AND tenant_id=:tenant AND del_flag=0",
                new MapSqlParameterSource().addValue("id", id).addValue("tenant", tenantId), new ColumnMapRowMapper());
        return rows.isEmpty() ? null : camel(rows.get(0));
    }

    /** 插入记录，强制写入租户归属和审计字段，未传主键时自动生成 ID。 */
    public Map<String, Object> insert(String table, String idColumn, long tenantId, Map<String, Object> values) {
        validate(table);
        Map<String, Object> row = new LinkedHashMap<>(camel(values));
        String primaryKey = camel(idColumn);
        // 通用客户端载荷不得覆盖租户归属和删除状态。
        row.put("tenantId", tenantId);
        row.putIfAbsent("delFlag", 0);
        row.put("createTime", LocalDateTime.now());
        row.put("updateTime", LocalDateTime.now());
        row.putIfAbsent("createBy", CurrentUserContext.userId());
        Object suppliedId = row.get(primaryKey);
        long id = suppliedId instanceof Number number ? number.longValue()
                : suppliedId instanceof String text && !text.isBlank() ? Long.parseLong(text) : SnowflakeId.next();
        row.remove(idColumn);
        row.put(primaryKey, id);
        String columns = String.join(", ", row.keySet().stream().map(this::snake).toList());
        String params = String.join(", ", row.keySet().stream().map(k -> ":" + k).toList());
        named.update("INSERT INTO " + table + " (" + columns + ") VALUES (" + params + ")", new MapSqlParameterSource(row));
        return get(table, idColumn, id, tenantId);
    }

    /** 更新一条已存在的租户记录，同时禁止修改主键和 tenant_id。 */
    public Map<String, Object> update(String table, String idColumn, long id, long tenantId, Map<String, Object> values) {
        validate(table);
        Map<String, Object> existing = get(table, idColumn, id, tenantId);
        if (existing == null) {
            throw ApiException.notFound("Resource not found");
        }
        Map<String, Object> row = new LinkedHashMap<>(camel(values));
        row.remove(idColumn);
        row.remove(camel(idColumn));
        row.remove("tenantId");
        row.put("updateTime", LocalDateTime.now());
        String assignments = String.join(", ", row.keySet().stream().map(k -> snake(k) + "=:" + k).toList());
        MapSqlParameterSource params = new MapSqlParameterSource(row).addValue("id", id).addValue("tenant", tenantId);
        named.update("UPDATE " + table + " SET " + assignments + " WHERE " + idColumn + "=:id AND tenant_id=:tenant", params);
        return get(table, idColumn, id, tenantId);
    }

    /** 将租户记录标记为删除，保留物理数据以供审计和历史追溯。 */
    public void softDelete(String table, String idColumn, long id, long tenantId) {
        validate(table);
        named.update("UPDATE " + table + " SET del_flag=1, update_time=:now WHERE " + idColumn + "=:id AND tenant_id=:tenant",
                new MapSqlParameterSource().addValue("id", id).addValue("tenant", tenantId).addValue("now", LocalDateTime.now()));
    }

    /** 执行调用方提供的参数化语句；仅供可信服务代码使用。 */
    public void execute(String sql, Map<String, Object> params) {
        named.update(sql, new MapSqlParameterSource(params));
    }

    /** 执行调用方提供的参数化查询；调用方仍需自行保证租户条件。 */
    public <T> List<T> query(String sql, Map<String, Object> params, Class<T> type) {
        return named.queryForList(sql, new MapSqlParameterSource(params), type);
    }

    /** 返回查询结果的第一行；结果为空时返回 null。 */
    public <T> T queryOne(String sql, Map<String, Object> params, Class<T> type) {
        List<T> values = query(sql, params, type);
        return values.isEmpty() ? null : values.get(0);
    }

    /** 向需要使用仓库管理 ID 的服务暴露 Snowflake 分配能力。 */
    public long nextId() {
        return SnowflakeId.next();
    }

    /** 在把表名拼入动态 SQL 前拒绝不支持的资源类型。 */
    private void validate(String table) {
        if (!TABLES.contains(table)) {
            throw ApiException.badRequest("Unsupported resource type");
        }
    }

    /** 将 camelCase 键转换为 snake_case 列名。 */
    private String snake(String key) {
        return key.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }

    /** 将单个 snake_case 列名转换为 camelCase。 */
    private String camel(String key) {
        StringBuilder result = new StringBuilder();
        boolean upper = false;
        for (char c : key.toCharArray()) {
            if (c == '_') {
                // 丢弃下划线，并将下一个字符转为大写。
                upper = true;
            } else {
                result.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            }
        }
        return result.toString();
    }

    /** 将数据库行中的所有顶层键转换为 camelCase。 */
    private Map<String, Object> camel(Map<String, Object> source) {
        Map<String, Object> target = new LinkedHashMap<>();
        source.forEach((key, value) -> target.put(camel(key), value));
        return target;
    }

    /** 将 API/内部 Map 转换回 snake_case，以兼容既有响应契约。 */
    public Map<String, Object> snakeCase(Map<String, Object> source) {
        Map<String, Object> target = new LinkedHashMap<>();
        source.forEach((key, value) -> target.put(snake(key), value));
        return target;
    }

    /** 对列表中的每一行执行 snakeCase 转换。 */
    public List<Map<String, Object>> snakeCase(List<Map<String, Object>> source) {
        return source.stream().map(this::snakeCase).toList();
    }
}
