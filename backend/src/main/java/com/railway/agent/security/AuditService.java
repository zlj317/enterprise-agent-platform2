package com.railway.agent.security;

import com.railway.agent.common.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 租户级仅追加审计日志，使用 SHA-256 哈希链并支持完整性校验。
 * 每条记录提交上一哈希以及操作人、动作、资源、明细和毫秒级时间。
 *
 * <p>基线版本的锁和追加串行化都在进程内。集群部署需要数据库/Redis 串行化，
 * 并优先采用异步持久化投递。</p>
 */
@Service
public class AuditService {
    /** 追加和校验共用的规范化毫秒时间格式。 */
    private static final DateTimeFormatter AUDIT_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    /** 读取上一条链记录并插入新审计行。 */
    private final JdbcTemplate jdbc;
    /** 每个租户一把锁，避免并发线程选中同一个前驱哈希。 */
    private final Map<Long, Object> locks = new ConcurrentHashMap<>();

    /** 注入持久化组件。 */
    public AuditService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 记录已认证控制台/API 操作；调用方必须先脱敏明细。 */
    public void record(AuthUser user, String action, String resourceType, String resourceId, Map<String, Object> detail) {
        append(user.tenantId(), user.userId(), action, resourceType, resourceId, detail, "web");
    }

    /** 记录系统或后台操作，用户 ID 使用 0。 */
    public void recordSystem(long tenantId, String action, String resourceType, String resourceId, Map<String, Object> detail) {
        append(tenantId, 0L, action, resourceType, resourceId, detail, "system");
    }

    private synchronized void append(long tenantId, long userId, String action, String resourceType,
                                     String resourceId, Map<String, Object> detail, String source) {
        Object lock = locks.computeIfAbsent(tenantId, key -> new Object());
        synchronized (lock) {
            String genesis = "0".repeat(64);
            List<Map<String, Object>> latest = jdbc.queryForList("SELECT cur_hash FROM agt_audit_log WHERE tenant_id=? ORDER BY create_time DESC, log_id DESC LIMIT 1", tenantId);
            String prevHash = latest.isEmpty() ? genesis : String.valueOf(latest.get(0).get("cur_hash"));
            long id = com.railway.agent.common.SnowflakeId.next();
            var now = java.time.LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            String safeDetail = new tools.jackson.databind.ObjectMapper().writeValueAsString(detail);
            // 分隔符顺序属于已持久化的校验契约，不可随意调整。
            String payload = prevHash + "|" + tenantId + "|" + userId + "|" + action + "|" + resourceType + "|" + resourceId + "|" + safeDetail + "|" + AUDIT_TIME.format(now);
            String hash = sha256(payload);
            jdbc.update("INSERT INTO agt_audit_log(log_id,tenant_id,user_id,action,resource_type,resource_id,detail,source,ip,user_agent,prev_hash,cur_hash,create_time,update_time,del_flag) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,0)",
                    id, tenantId, userId, action, resourceType, resourceId, safeDetail, source, "127.0.0.1", "platform-console", prevHash, hash, now, now);
        }
    }

    /** 按插入顺序重算租户内全部哈希，并报告第一条断裂记录。 */
    public Map<String, Object> verify(long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_audit_log WHERE tenant_id=? AND del_flag=0 ORDER BY create_time, log_id", tenantId);
        String previous = "0".repeat(64);
        int checked = 0;
        for (Map<String, Object> row : rows) {
            String payload = previous + "|" + row.get("tenant_id") + "|" + row.get("user_id") + "|" + row.get("action") + "|" + row.get("resource_type") + "|" + row.get("resource_id") + "|" + row.get("detail") + "|" + auditTime(row.get("create_time"));
            String expected = sha256(payload);
            if (!expected.equals(row.get("cur_hash")) || !previous.equals(row.get("prev_hash"))) {
                // 载荷/哈希被修改，或前驱被重排、删除，都会破坏信任链。
                return Map.of("valid", false, "checked", checked, "failedLogId", row.get("log_id"), "message", "Hash chain mismatch detected");
            }
            previous = expected;
            checked++;
        }
        return Map.of("valid", true, "checked", checked, "message", "All audit records are intact");
    }

    /** 将 JDBC 返回的时间戳统一规范为追加时的字符串格式。 */
    private String auditTime(Object value) {
        if (value instanceof LocalDateTime dateTime) {
            return AUDIT_TIME.format(dateTime);
        }
        if (value instanceof java.sql.Timestamp timestamp) {
            return AUDIT_TIME.format(timestamp.toLocalDateTime());
        }
        return AUDIT_TIME.format(LocalDateTime.parse(String.valueOf(value).replace('T', ' ')));
    }

    /** 对 UTF-8 文本计算小写十六进制 SHA-256 摘要。 */
    private String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
