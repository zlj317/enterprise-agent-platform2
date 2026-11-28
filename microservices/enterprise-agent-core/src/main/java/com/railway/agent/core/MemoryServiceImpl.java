package com.railway.agent.core;

import com.railway.agent.common.AccessControl;
import com.railway.agent.common.event.OutboxRepository;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.contract.IdGenerator;
import com.railway.agent.contract.PageResult;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** 用户记忆领域实现；记忆表由 Agent Core 独占写入，审计通过同事务 Outbox 发布。 */
@Service
public class MemoryServiceImpl implements MemoryService {
    /** 词法召回最多扫描二百条候选，避免无界读取放大内存占用。 */
    private static final int SEARCH_CANDIDATES = 200;
    /** 数据库和审计 Outbox。 */
    private final JdbcTemplate jdbc;
    /** 跨域审计事件仓库。 */
    private final OutboxRepository outbox;

    /** 注入数据库和 Outbox。 */
    public MemoryServiceImpl(JdbcTemplate jdbc, OutboxRepository outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    /** 统计当前用户类型分布；总数量沿用单体版包含已过期记录的既有口径。 */
    @Override
    public Map<String, Object> summary(CallContext context) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "memory:view");
        List<Map<String, Object>> byType = jdbc.queryForList("""
                SELECT memory_type,COUNT(*) count FROM agt_memory
                WHERE tenant_id=? AND user_id=? AND del_flag=0
                  AND (expire_time IS NULL OR expire_time>CURRENT_TIMESTAMP)
                GROUP BY memory_type ORDER BY memory_type
                """, context.tenantId(), context.userId());
        Long total = jdbc.queryForObject("""
                SELECT COUNT(*) FROM agt_memory
                WHERE tenant_id=? AND user_id=? AND del_flag=0
                """, Long.class, context.tenantId(), context.userId());
        return Map.of("total", total == null ? 0L : total, "byType", byType);
    }

    /** 构造租户、用户、应用和类型条件，过期记录即使尚未清理也不可见。 */
    @Override
    public PageResult<Map<String, Object>> page(CallContext context, Long appId, String type,
                                                int page, int size) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "memory:view");
        int safePage = Math.max(1, page);
        int safeSize = Math.min(200, Math.max(1, size));
        boolean allUsers = context.hasPermission("memory:clear");
        StringBuilder where = new StringBuilder("tenant_id=? AND del_flag=0 " +
                "AND (expire_time IS NULL OR expire_time>CURRENT_TIMESTAMP)");
        List<Object> params = new ArrayList<>();
        params.add(context.tenantId());
        if (!allUsers) {
            // 自助身份只能翻页查看自己的记忆，清理权限才扩展为租户管理员范围。
            where.append(" AND user_id=?");
            params.add(context.userId());
        }
        if (appId != null) {
            // 全局记忆同样适用于指定应用，保持单体版既有筛选语义。
            where.append(" AND (app_id=? OR app_id IS NULL)");
            params.add(appId);
        }
        if (type != null && !type.isBlank()) {
            where.append(" AND memory_type=?");
            params.add(normalizeType(type));
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM agt_memory WHERE " + where,
                Long.class, params.toArray());
        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(safeSize);
        pageParams.add((safePage - 1) * safeSize);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_memory WHERE " + where
                + " ORDER BY importance DESC,last_hit_time DESC,create_time DESC LIMIT ? OFFSET ?",
                pageParams.toArray());
        return PageResult.of(rows, total == null ? 0L : total, safePage, safeSize);
    }

    /** 通过词元重叠评分召回当前用户记忆，Top-K 被限制在一至二十条。 */
    @Override
    public List<Map<String, Object>> search(CallContext context, String query, Long appId, int topK) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "memory:view");
        if (query == null || query.isBlank()) {
            throw ApiException.badRequest("Memory query is required");
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT * FROM agt_memory
                WHERE tenant_id=? AND user_id=? AND del_flag=0 AND status=1
                  AND (expire_time IS NULL OR expire_time>CURRENT_TIMESTAMP)
                  AND (? IS NULL OR app_id=? OR app_id IS NULL)
                ORDER BY importance DESC,create_time DESC LIMIT ?
                """, context.tenantId(), context.userId(), appId, appId, SEARCH_CANDIDATES);
        Set<String> queryTokens = tokens(query);
        return rows.stream()
                .map(row -> Map.of("memory", row, "score", score(queryTokens, text(row.get("content")))))
                .sorted(Comparator.comparingDouble(
                        (Map<String, Object> item) -> ((Number) item.get("score")).doubleValue()).reversed())
                .limit(Math.max(1, Math.min(topK, 20)))
                .map(item -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> row = new LinkedHashMap<>((Map<String, Object>) item.get("memory"));
                    row.put("score", item.get("score"));
                    return row;
                }).toList();
    }

    /** 新建记忆并同事务写入审计，正文本身不进入审计载荷。 */
    @Override
    @Transactional
    public Map<String, Object> create(CallContext context, Long appId, String type, String content,
                                     double importance, Integer expiresInDays) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "memory:clear");
        String normalizedContent = requireContent(content);
        double normalizedImportance = normalizeImportance(importance);
        long id = IdGenerator.next();
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO agt_memory(memory_id,tenant_id,user_id,app_id,memory_type,content,vector_id,
                    importance,source_run_id,hit_count,last_hit_time,expire_time,status,create_time,update_time,
                    create_by,del_flag)
                VALUES(?,?,?,?,?,?,?,?,NULL,0,NULL,?,1,?,?,?,0)
                """, id, context.tenantId(), context.userId(), appId, normalizeType(type), normalizedContent,
                "mem_" + id, normalizedImportance,
                expiresInDays == null ? null : now.plusDays(Math.max(1, expiresInDays)),
                now, now, context.userId());
        appendAudit(context, "MEMORY_CREATE", String.valueOf(id), Map.of("type", normalizeType(type)));
        return requireRow(id, context.tenantId());
    }

    /** 更新记忆；未提供的重要度保留原值，管理员范围由独立用户管理权限决定。 */
    @Override
    @Transactional
    public Map<String, Object> update(CallContext context, long id, Long appId, String type,
                                      String content, Double importance) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "memory:clear");
        String normalizedContent = requireContent(content);
        Double normalizedImportance = importance == null ? null : normalizeImportance(importance);
        int updated = jdbc.update("""
                UPDATE agt_memory SET app_id=?,memory_type=?,content=?,importance=COALESCE(?,importance),
                    update_time=? WHERE memory_id=? AND tenant_id=? AND (?=1 OR user_id=?)
                """, appId, normalizeType(type), normalizedContent, normalizedImportance, LocalDateTime.now(),
                id, context.tenantId(), context.hasPermission("sys:user:manage") ? 1 : 0, context.userId());
        if (updated == 0) {
            throw ApiException.notFound("Memory not found");
        }
        appendAudit(context, "MEMORY_UPDATE", String.valueOf(id), Map.of("type", normalizeType(type)));
        return requireRow(id, context.tenantId());
    }

    /** 软删除记忆；普通用户只能删除自己的记录，用户管理员可删除租户内记录。 */
    @Override
    @Transactional
    public Map<String, Object> delete(CallContext context, long id) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "memory:clear");
        int updated = jdbc.update("""
                UPDATE agt_memory SET del_flag=1,update_time=?
                WHERE memory_id=? AND tenant_id=? AND (?=1 OR user_id=?)
                """, LocalDateTime.now(), id, context.tenantId(),
                context.hasPermission("sys:user:manage") ? 1 : 0, context.userId());
        if (updated == 0) {
            throw ApiException.notFound("Memory not found");
        }
        appendAudit(context, "MEMORY_DELETE", String.valueOf(id), Map.of());
        return Map.of("memoryId", id, "deleted", true);
    }

    /** 清空当前用户记忆；即使拥有管理员权限也不越界清空其他用户数据。 */
    @Override
    @Transactional
    public Map<String, Object> clear(CallContext context, Long appId) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "memory:clear");
        int cleared;
        if (appId == null) {
            cleared = jdbc.update("""
                    UPDATE agt_memory SET del_flag=1,update_time=?
                    WHERE tenant_id=? AND user_id=? AND del_flag=0
                    """, LocalDateTime.now(), context.tenantId(), context.userId());
        } else {
            cleared = jdbc.update("""
                    UPDATE agt_memory SET del_flag=1,update_time=?
                    WHERE tenant_id=? AND user_id=? AND del_flag=0 AND (app_id=? OR app_id IS NULL)
                    """, LocalDateTime.now(), context.tenantId(), context.userId(), appId);
        }
        appendAudit(context, "MEMORY_CLEAR", appId == null ? "all" : String.valueOf(appId),
                Map.of("count", cleared));
        return Map.of("cleared", cleared);
    }

    /** 查询租户内指定记忆，跨租户与不存在统一返回四零四。 */
    private Map<String, Object> requireRow(long id, long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM agt_memory WHERE memory_id=? AND tenant_id=? AND del_flag=0", id, tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("Memory not found");
        }
        return rows.get(0);
    }

    /** 校验正文非空并去除首尾空白，避免无意义记忆进入检索上下文。 */
    private String requireContent(String content) {
        if (content == null || content.isBlank()) {
            throw ApiException.badRequest("Memory content is required");
        }
        return content.trim();
    }

    /** 将重要度限制在零至一，并拒绝 NaN 和无穷大等非法数值。 */
    private double normalizeImportance(double importance) {
        if (!Double.isFinite(importance)) {
            throw ApiException.badRequest("Memory importance must be finite");
        }
        return Math.max(0D, Math.min(1D, importance));
    }

    /** 将外部类型名映射为数据库支持的四种稳定取值。 */
    private String normalizeType(String type) {
        return switch (type == null ? "FACT" : type.toUpperCase(Locale.ROOT)) {
            case "PREFERENCE" -> "PREFERENCE";
            case "SUMMARY" -> "SUMMARY";
            case "PROFILE" -> "PROFILE";
            default -> "FACT";
        };
    }

    /** 规范化为大小写不敏感的词元，兼容中英文词法召回。 */
    private Set<String> tokens(String value) {
        String normalized = value.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{Nd}]+", " ");
        return Arrays.stream(normalized.split("\\s+"))
                .filter(token -> token.length() > 1).collect(Collectors.toSet());
    }

    /** 返回查询词元在记忆正文中的命中占比。 */
    private double score(Set<String> queryTokens, String content) {
        if (queryTokens.isEmpty()) {
            return 0D;
        }
        Set<String> contentTokens = tokens(content);
        long overlap = queryTokens.stream().filter(contentTokens::contains).count();
        return (double) overlap / queryTokens.size();
    }

    /** 通过 Outbox 发布记忆审计，不把可能敏感的正文复制到事件中。 */
    private void appendAudit(CallContext context, String action, String resourceId,
                             Map<String, Object> detail) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("action", action);
        payload.put("resourceType", "MEMORY");
        payload.put("resourceId", resourceId);
        payload.put("detail", detail);
        payload.put("source", "enterprise-agent-core");
        payload.put("userId", context.userId());
        outbox.append(DomainEvent.of("audit.record.requested.v1", resourceId,
                context.tenantId(), payload));
    }

    /** 空值安全文本转换。 */
    private String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
