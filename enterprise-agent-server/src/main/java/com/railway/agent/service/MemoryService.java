package com.railway.agent.service;

import com.railway.agent.common.ApiException;
import com.railway.agent.common.PageResult;
import com.railway.agent.common.SnowflakeId;
import com.railway.agent.security.AuthUser;
import com.railway.agent.security.PermissionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 持久化用户记忆基线。当前实现将事实和偏好保存在 SQL 中，
 * 并通过词法重叠召回；修订架构中的 Redis 热缓存、LRU 限制和向量召回尚未实现。
 */
@Service
public class MemoryService {
    /** 持久化记忆记录和命中计数。 */
    private final JdbcTemplate jdbc;
    /** 区分用户自助访问与管理员可见/管理权限。 */
    private final PermissionService permissions;

    /** 注入持久化和权限检查依赖。 */
    public MemoryService(JdbcTemplate jdbc, PermissionService permissions) {
        this.jdbc = jdbc;
        this.permissions = permissions;
    }

    /** 列出启用中的记忆；通常仅限调用者，管理员除外。 */
    public PageResult<Map<String, Object>> page(AuthUser user, Long appId, String type, int page, int size) {
        permissions.require(user, "memory:view");
        int safeSize = Math.min(Math.max(size, 1), 200);
        int safePage = Math.max(page, 1);
        boolean allUsers = permissions.has(user, "memory:clear");
        // 即使清理任务尚未软删除，过期记录也不可被查询到。
        StringBuilder where = new StringBuilder("tenant_id=? AND del_flag=0 AND (expire_time IS NULL OR expire_time>CURRENT_TIMESTAMP)");
        List<Object> params = new ArrayList<>();
        params.add(user.tenantId());
        if (!allUsers) {
            // 自助用户绝不能翻页查看其他用户的记忆。
            where.append(" AND user_id=?");
            params.add(user.userId());
        }
        if (appId != null) {
            where.append(" AND (app_id=? OR app_id IS NULL)");
            params.add(appId);
        }
        if (type != null && !type.isBlank()) {
            where.append(" AND memory_type=?");
            params.add(normalizeType(type));
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM agt_memory WHERE " + where, Long.class, params.toArray());
        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(safeSize);
        pageParams.add((safePage - 1) * safeSize);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_memory WHERE " + where
                + " ORDER BY importance DESC,last_hit_time DESC,create_time DESC LIMIT ? OFFSET ?", pageParams.toArray());
        return new PageResult<>(rows, total == null ? 0 : total, safePage, safeSize);
    }

    /** 词法检索调用者的活跃记忆，并返回评分最高的记录。 */
    public List<Map<String, Object>> search(AuthUser user, String query, Long appId, int topK) {
        permissions.require(user, "memory:view");
        if (query == null || query.isBlank()) {
            throw ApiException.badRequest("Memory query is required");
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT * FROM agt_memory WHERE tenant_id=? AND user_id=? AND del_flag=0 AND status=1
                AND (expire_time IS NULL OR expire_time>CURRENT_TIMESTAMP)
                AND (? IS NULL OR app_id=? OR app_id IS NULL) ORDER BY importance DESC,create_time DESC LIMIT 200
                """, user.tenantId(), user.userId(), appId, appId);
        Set<String> queryTokens = tokens(query);
        return rows.stream()
                .map(row -> Map.of("memory", row, "score", score(queryTokens, String.valueOf(row.get("content")))))
                .sorted(Comparator.comparingDouble((Map<String, Object> item) -> ((Number) item.get("score")).doubleValue()).reversed())
                .limit(Math.max(1, Math.min(topK, 20)))
                .map(item -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> row = new LinkedHashMap<>((Map<String, Object>) item.get("memory"));
                    row.put("score", item.get("score"));
                    return row;
                }).toList();
    }

    /** 为一次运行构建最多五条记忆上下文，并增加命中计数以便观测。 */
    public String contextFor(AuthUser user, Long appId, String question) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT * FROM agt_memory WHERE tenant_id=? AND user_id=? AND del_flag=0 AND status=1
                AND (expire_time IS NULL OR expire_time>CURRENT_TIMESTAMP)
                AND (? IS NULL OR app_id=? OR app_id IS NULL) ORDER BY importance DESC,create_time DESC LIMIT 100
                """, user.tenantId(), user.userId(), appId, appId);
        Set<String> queryTokens = tokens(question);
        List<Map<String, Object>> selected = rows.stream()
                .sorted(Comparator.comparingDouble((Map<String, Object> row) -> score(queryTokens, String.valueOf(row.get("content")))).reversed())
                .limit(5).toList();
        for (Map<String, Object> row : selected) {
            // 命中计数有助于调试哪些记忆影响了提示词构建。
            jdbc.update("UPDATE agt_memory SET hit_count=hit_count+1,last_hit_time=? WHERE memory_id=?",
                    LocalDateTime.now(), row.get("memory_id"));
        }
        return selected.stream().map(row -> String.valueOf(row.get("content"))).collect(Collectors.joining("\n"));
    }

    /** 新建调用者自有的记忆，规范化类型、限制重要度并可设置过期时间。 */
    public Map<String, Object> create(AuthUser user, Long appId, String type, String content, double importance, Integer expiresInDays) {
        permissions.require(user, "memory:clear");
        if (content == null || content.isBlank()) {
            throw ApiException.badRequest("Memory content is required");
        }
        long id = SnowflakeId.next();
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO agt_memory(memory_id,tenant_id,user_id,app_id,memory_type,content,vector_id,importance,
                source_run_id,hit_count,last_hit_time,expire_time,status,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?,?,?,?,?,NULL,0,NULL,?,1,?,?,?,0)
                """, id, user.tenantId(), user.userId(), appId, normalizeType(type), content.trim(),
                "mem_" + id, Math.max(0, Math.min(1, importance)),
                expiresInDays == null ? null : now.plusDays(Math.max(1, expiresInDays)), now, now, user.userId());
        return get(user, id);
    }

    /** 更新记忆；未提供的重要度通过 COALESCE 保留原值。 */
    public Map<String, Object> update(AuthUser user, long id, Long appId, String type, String content, Double importance) {
        permissions.require(user, "memory:clear");
        if (content == null || content.isBlank()) {
            throw ApiException.badRequest("Memory content is required");
        }
        int updated = jdbc.update("""
                UPDATE agt_memory SET app_id=?,memory_type=?,content=?,importance=COALESCE(?,importance),update_time=?
                WHERE memory_id=? AND tenant_id=? AND (?=1 OR user_id=?)
                """, appId, normalizeType(type), content.trim(), importance, LocalDateTime.now(), id, user.tenantId(),
                permissions.has(user, "sys:user:manage") ? 1 : 0, user.userId());
        if (updated == 0) {
            throw ApiException.notFound("Memory not found");
        }
        return get(user, id);
    }

    /** Agent 运行成功后，从用户文本中提取少量确定性事实。 */
    public void remember(AuthUser user, Long appId, String question, long runId) {
        if (question == null || question.isBlank()) {
            return;
        }
        List<String> facts = new ArrayList<>();
        // 基线事实提取有意保持保守，并基于正则表达式。
        java.util.regex.Matcher bench = java.util.regex.Pattern.compile("(?:台架(?:编号)?|bench)\\s*[:：]?\\s*([A-Za-z0-9-]+)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(question);
        if (bench.find()) {
            facts.add("用户常用台架编号为 " + bench.group(1).toUpperCase(Locale.ROOT));
        }
        java.util.regex.Matcher identity = java.util.regex.Pattern.compile("我(?:是|叫)\\s*([\\p{L}\\p{Nd}_-]{2,20})").matcher(question);
        if (identity.find()) {
            facts.add("用户自我介绍：" + identity.group(1));
        }
        if (question.contains("我的岗位") || question.contains("我的部门")) {
            facts.add(question.length() > 160 ? question.substring(0, 160) : question);
        }
        for (String fact : facts) {
            // 按正文精确去重，防止重复运行产生重复事实。
            Long exists = jdbc.queryForObject("SELECT COUNT(*) FROM agt_memory WHERE tenant_id=? AND user_id=? AND content=? AND del_flag=0",
                    Long.class, user.tenantId(), user.userId(), fact);
            if (exists != null && exists > 0) {
                continue;
            }
            long id = SnowflakeId.next();
            LocalDateTime now = LocalDateTime.now();
            jdbc.update("""
                    INSERT INTO agt_memory(memory_id,tenant_id,user_id,app_id,memory_type,content,vector_id,importance,
                    source_run_id,hit_count,last_hit_time,expire_time,status,create_time,update_time,create_by,del_flag)
                    VALUES(?,?,?,?,'FACT',?,?,0.70,?,0,NULL,NULL,1,?,?,?,0)
                    """, id, user.tenantId(), user.userId(), appId, fact, "mem_" + id, runId, now, now, user.userId());
        }
    }

    /** 软删除调用者自有的记忆；用户管理员可删除租户内任意记忆。 */
    public void delete(AuthUser user, long id) {
        permissions.require(user, "memory:clear");
        int updated = jdbc.update("UPDATE agt_memory SET del_flag=1,update_time=? WHERE memory_id=? AND tenant_id=? AND (?=1 OR user_id=?)",
                LocalDateTime.now(), id, user.tenantId(), permissions.has(user, "sys:user:manage") ? 1 : 0, user.userId());
        if (updated == 0) {
            throw ApiException.notFound("Memory not found");
        }
    }

    /** 清空调用者的全部记忆，或仅清空某个应用的全局记忆和关联记忆。 */
    public int clear(AuthUser user, Long appId) {
        permissions.require(user, "memory:clear");
        if (appId == null) {
            return jdbc.update("UPDATE agt_memory SET del_flag=1,update_time=? WHERE tenant_id=? AND user_id=?",
                    LocalDateTime.now(), user.tenantId(), user.userId());
        }
        return jdbc.update("UPDATE agt_memory SET del_flag=1,update_time=? WHERE tenant_id=? AND user_id=? AND (app_id=? OR app_id IS NULL)",
                LocalDateTime.now(), user.tenantId(), user.userId(), appId);
    }

    /** 返回按类型统计的活跃数量和调用者存储的记忆总数。 */
    public Map<String, Object> summary(AuthUser user) {
        permissions.require(user, "memory:view");
        List<Map<String, Object>> byType = jdbc.queryForList("""
                SELECT memory_type,COUNT(*) count FROM agt_memory WHERE tenant_id=? AND user_id=? AND del_flag=0
                AND (expire_time IS NULL OR expire_time>CURRENT_TIMESTAMP) GROUP BY memory_type
                """, user.tenantId(), user.userId());
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM agt_memory WHERE tenant_id=? AND user_id=? AND del_flag=0",
                Long.class, user.tenantId(), user.userId());
        return Map.of("total", total == null ? 0 : total, "byType", byType);
    }

    /** 新建或更新后立即使用的租户级明细查询。 */
    private Map<String, Object> get(AuthUser user, long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_memory WHERE memory_id=? AND tenant_id=? AND del_flag=0", id, user.tenantId());
        if (rows.isEmpty()) {
            throw ApiException.notFound("Memory not found");
        }
        return rows.get(0);
    }

    /** 将外部类型名映射为数据库支持的四种取值。 */
    private String normalizeType(String type) {
        return switch (type == null ? "FACT" : type.toUpperCase(Locale.ROOT)) {
            case "PREFERENCE" -> "PREFERENCE";
            case "SUMMARY" -> "SUMMARY";
            case "PROFILE" -> "PROFILE";
            default -> "FACT";
        };
    }

    /** 将文本规范化为大小写不敏感的词元，用于词法召回。 */
    private Set<String> tokens(String value) {
        String normalized = value.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{Nd}]+", " ");
        return Arrays.stream(normalized.split("\\s+")).filter(token -> token.length() > 1).collect(Collectors.toSet());
    }

    /** 返回记忆正文中命中的查询词元占比。 */
    private double score(Set<String> queryTokens, String content) {
        if (queryTokens.isEmpty()) {
            return 0;
        }
        Set<String> contentTokens = tokens(content);
        long overlap = queryTokens.stream().filter(contentTokens::contains).count();
        return (double) overlap / queryTokens.size();
    }
}
