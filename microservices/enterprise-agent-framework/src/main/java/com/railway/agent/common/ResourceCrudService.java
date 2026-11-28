package com.railway.agent.common;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.IdGenerator;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 参数化通用 CRUD；表名和主键列只能来自服务启动时注册的白名单。 */
@Service
public class ResourceCrudService {
    /** 命名参数 JDBC 模板。 */
    private final NamedParameterJdbcTemplate jdbc;
    /** 当前服务的领域表白名单。 */
    private final ResourceCatalog catalog;
    /** 表列元数据缓存；键为白名单表名，值统一转小写。 */
    private final Map<String, Set<String>> columnCache = new ConcurrentHashMap<>();
    /** 不得返回浏览器的敏感字段名。 */
    private static final Set<String> SENSITIVE_COLUMNS = Set.of(
            "password", "client_secret", "secret", "api_key_ref", "access_token", "refresh_token");

    /** 注入数据库和服务目录。 */
    public ResourceCrudService(NamedParameterJdbcTemplate jdbc, ResourceCatalog catalog) {
        this.jdbc = jdbc;
        this.catalog = catalog;
    }

    /** 按租户和创建时间倒序分页，限制单页最大 500 条。 */
    public List<Map<String, Object>> list(String resource, int page, int size) {
        ResourceCatalog.Entry entry = catalog.require(resource);
        CallContext context = CallContextHolder.current();
        int safeSize = Math.min(500, Math.max(1, size));
        int safePage = Math.max(1, page);
        return jdbc.queryForList("SELECT * FROM " + entry.table()
                        + " WHERE tenant_id=:tenant AND del_flag=0 ORDER BY create_time DESC, 1 DESC"
                        + " LIMIT :limit OFFSET :offset",
                params().addValue("tenant", context.tenantId())
                        .addValue("limit", safeSize).addValue("offset", (safePage - 1) * safeSize))
                .stream().map(row -> sanitize(entry, row)).toList();
    }

    /** 统计当前租户的未删除记录。 */
    public long count(String resource) {
        ResourceCatalog.Entry entry = catalog.require(resource);
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM " + entry.table()
                        + " WHERE tenant_id=:tenant AND del_flag=0",
                params().addValue("tenant", CallContextHolder.current().tenantId()), Long.class);
        return count == null ? 0 : count;
    }

    /** 按可选字段过滤并聚合计数、数值列合计，供跨域看板读取当前存量。 */
    public Map<String, Object> summarize(String resource, String field, Object value, List<String> sumFields) {
        ResourceCatalog.Entry entry = catalog.require(resource);
        MapSqlParameterSource parameters = params().addValue("tenant", CallContextHolder.current().tenantId());
        String filter = summaryFilter(entry, field, value, parameters);
        List<String> sums = sumFields == null ? List.of() : sumFields;
        if (sums.size() > 10) {
            throw ApiException.badRequest("Too many summary fields");
        }
        // 聚合列必须位于 FROM 之前；先构造 SELECT 列表，再统一追加租户过滤条件。
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) AS count");
        List<String> validatedSums = new java.util.ArrayList<>(sums.size());
        for (int index = 0; index < sums.size(); index++) {
            String column = summaryColumn(entry, sums.get(index));
            validatedSums.add(column);
            sql.append(", COALESCE(SUM(").append(column).append("),0) AS sum_").append(index);
        }
        sql.append(" FROM ").append(entry.table()).append(" WHERE tenant_id=:tenant AND del_flag=0").append(filter);
        Map<String, Object> row = jdbc.queryForMap(sql.toString(), parameters);
        Map<String, Object> totals = new LinkedHashMap<>();
        for (int index = 0; index < validatedSums.size(); index++) {
            totals.put(validatedSums.get(index), row.getOrDefault("sum_" + index, 0));
        }
        return Map.of("count", row.getOrDefault("count", 0), "sums", totals);
    }

    /** 按可选字段读取首条脱敏记录，供看板获取租户级配额等稳定配置。 */
    public Map<String, Object> findFirst(String resource, String field, Object value) {
        ResourceCatalog.Entry entry = catalog.require(resource);
        MapSqlParameterSource parameters = params().addValue("tenant", CallContextHolder.current().tenantId());
        String filter = summaryFilter(entry, field, value, parameters);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM " + entry.table()
                        + " WHERE tenant_id=:tenant AND del_flag=0" + filter
                        + " ORDER BY " + entry.idColumn() + " LIMIT 1",
                parameters);
        return rows.isEmpty() ? Map.of() : sanitize(entry, rows.get(0));
    }

    /** 读取租户拥有的单条记录。 */
    public Map<String, Object> get(String resource, long id) {
        ResourceCatalog.Entry entry = catalog.require(resource);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM " + entry.table()
                        + " WHERE " + entry.idColumn() + "=:id AND tenant_id=:tenant AND del_flag=0",
                params().addValue("id", id).addValue("tenant", CallContextHolder.current().tenantId()));
        if (rows.isEmpty()) {
            throw ApiException.notFound("Resource not found");
        }
        return sanitize(entry, rows.get(0));
    }

    /** 创建记录并强制写入租户、操作者和审计字段。 */
    public Map<String, Object> create(String resource, Map<String, Object> values) {
        ResourceCatalog.Entry entry = writable(resource);
        CallContext context = CallContextHolder.current();
        Map<String, Object> row = camel(values);
        removeReserved(row, entry.idColumn());
        LocalDateTime now = LocalDateTime.now();
        row.put("tenantId", context.tenantId());
        row.put("delFlag", 0);
        row.put("createBy", context.userId());
        row.put("createTime", now);
        row.put("updateTime", now);
        row.putIfAbsent(camel(entry.idColumn()), IdGenerator.next());
        validateColumns(entry, row);
        String columns = String.join(",", row.keySet().stream().map(this::snake).toList());
        String placeholders = String.join(",", row.keySet().stream().map(key -> ":" + key).toList());
        jdbc.update("INSERT INTO " + entry.table() + " (" + columns + ") VALUES (" + placeholders + ")",
                new MapSqlParameterSource(row));
        long id = ((Number) row.get(camel(entry.idColumn()))).longValue();
        return get(resource, id);
    }

    /** 更新已有记录，禁止修改主键、租户和删除标记。 */
    public Map<String, Object> update(String resource, long id, Map<String, Object> values) {
        ResourceCatalog.Entry entry = writable(resource);
        get(resource, id);
        Map<String, Object> row = camel(values);
        removeReserved(row, entry.idColumn());
        row.remove("delFlag");
        row.remove("createBy");
        row.remove("createTime");
        row.put("updateTime", LocalDateTime.now());
        if (row.isEmpty()) {
            return get(resource, id);
        }
        validateColumns(entry, row);
        String assignments = String.join(",", row.keySet().stream().map(key -> snake(key) + "=:" + key).toList());
        MapSqlParameterSource parameters = new MapSqlParameterSource(row)
                .addValue("id", id).addValue("tenant", CallContextHolder.current().tenantId());
        jdbc.update("UPDATE " + entry.table() + " SET " + assignments + " WHERE " + entry.idColumn()
                + "=:id AND tenant_id=:tenant", parameters);
        return get(resource, id);
    }

    /** 软删除记录，保留审计和历史追踪能力。 */
    public void delete(String resource, long id) {
        ResourceCatalog.Entry entry = writable(resource);
        jdbc.update("UPDATE " + entry.table() + " SET del_flag=1, update_time=:now WHERE "
                        + entry.idColumn() + "=:id AND tenant_id=:tenant",
                params().addValue("id", id).addValue("tenant", CallContextHolder.current().tenantId())
                        .addValue("now", LocalDateTime.now()));
    }

    /** 写操作拒绝只读目录和匿名系统跨租户调用。 */
    private ResourceCatalog.Entry writable(String resource) {
        ResourceCatalog.Entry entry = catalog.require(resource);
        if (entry.readOnly()) {
            throw ApiException.forbidden("Resource is read-only");
        }
        return entry;
    }

    /** 去除客户端不得覆盖的身份字段。 */
    private void removeReserved(Map<String, Object> row, String idColumn) {
        row.remove("tenantId");
        row.remove("createBy");
        row.remove("createTime");
        row.remove("updateTime");
        row.remove("delFlag");
        row.remove(camel(idColumn));
    }

    /** 校验请求字段确实存在于白名单表，阻断列名拼接注入。 */
    private void validateColumns(ResourceCatalog.Entry entry, Map<String, Object> row) {
        Set<String> allowed = allowedColumns(entry);
        for (String key : row.keySet()) {
            String column = snake(key);
            if (!column.matches("[a-z_][a-z0-9_]*") || !allowed.contains(column)) {
                throw new ApiException(400, "Unsupported resource field: " + key,
                        "BAD_REQUEST", "UNSUPPORTED_FIELD");
            }
        }
    }

    /** 构造内部摘要过滤条件；字段名来自元数据白名单，值始终使用参数绑定。 */
    private String summaryFilter(ResourceCatalog.Entry entry, String field, Object value,
                                 MapSqlParameterSource parameters) {
        if ((field == null) != (value == null)) {
            throw ApiException.badRequest("Summary field and value must be provided together");
        }
        if (field == null) {
            return "";
        }
        String column = summaryColumn(entry, field);
        parameters.addValue("filterValue", value);
        return " AND " + column + "=:filterValue";
    }

    /** 校验摘要筛选列和合计列，禁止敏感字段以及任何不在表元数据中的列名。 */
    private String summaryColumn(ResourceCatalog.Entry entry, String field) {
        if (field == null || field.isBlank()) {
            throw ApiException.badRequest("Summary field is required");
        }
        String column = snake(field);
        if (!column.matches("[a-z_][a-z0-9_]*") || SENSITIVE_COLUMNS.contains(column)
                || !allowedColumns(entry).contains(column)) {
            throw ApiException.badRequest("Unsupported summary field: " + field);
        }
        return column;
    }

    /** 读取并缓存白名单表列，避免每次摘要请求重复探测元数据。 */
    private Set<String> allowedColumns(ResourceCatalog.Entry entry) {
        return columnCache.computeIfAbsent(entry.table(), table ->
                jdbc.getJdbcTemplate().query("SELECT * FROM " + table + " WHERE 1=0",
                        (ResultSetExtractor<Set<String>>) rs -> {
                            Set<String> names = new java.util.HashSet<>();
                            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                                names.add(rs.getMetaData().getColumnLabel(i).toLowerCase(Locale.ROOT));
                            }
                            return Set.copyOf(names);
                        }));
    }

    /** 输出前遮蔽敏感字段，掩码值在前端表示保持原密钥不变。 */
    private Map<String, Object> sanitize(ResourceCatalog.Entry entry, Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>(source);
        SENSITIVE_COLUMNS.forEach(column -> {
            if (result.get(column) != null && !String.valueOf(result.get(column)).isBlank()) {
                result.put(column, "********");
            }
        });
        return result;
    }

    /** 创建基础参数源。 */
    private MapSqlParameterSource params() {
        return new MapSqlParameterSource();
    }

    /** camelCase 转 snake_case。 */
    private String snake(String key) {
        return key.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }

    /** snake_case 转 camelCase。 */
    private String camel(String key) {
        StringBuilder result = new StringBuilder();
        boolean upper = false;
        for (char value : key.toCharArray()) {
            if (value == '_') {
                upper = true;
            } else {
                result.append(upper ? Character.toUpperCase(value) : value);
                upper = false;
            }
        }
        return result.toString();
    }

    /** 转换输入 Map 的顶层字段名。 */
    private Map<String, Object> camel(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, value) -> result.put(camel(key), value));
        return result;
    }
}
