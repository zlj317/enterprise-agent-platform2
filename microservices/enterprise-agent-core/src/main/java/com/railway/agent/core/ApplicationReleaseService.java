package com.railway.agent.core;

import com.railway.agent.common.AccessControl;
import com.railway.agent.common.event.OutboxRepository;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.contract.IdGenerator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Agent 应用发布与回滚服务；快照、发布指针和审计事件在同一本地事务提交。 */
@Service
public class ApplicationReleaseService {
    /** 回滚允许恢复的业务列白名单，绝不接受快照中的任意 SQL 列名。 */
    private static final List<String> RESTORABLE_COLUMNS = List.of(
            "app_code", "app_name", "app_type", "icon", "category", "description", "welcome_message",
            "system_prompt", "prompt_version_id", "model_config_id", "kb_dataset_ids", "memory_policy",
            "memory_window", "max_iterations", "token_budget", "timeout_ms", "concurrency_limit",
            "temperature", "max_tokens", "status", "config_json");
    /** 应用、版本和审计持久化。 */
    private final JdbcTemplate jdbc;
    /** 快照 JSON 序列化。 */
    private final ObjectMapper mapper;
    /** 跨域审计 Outbox。 */
    private final OutboxRepository outbox;

    /** 注入发布依赖。 */
    public ApplicationReleaseService(JdbcTemplate jdbc, ObjectMapper mapper, OutboxRepository outbox) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.outbox = outbox;
    }

    /** 为当前应用创建不可变快照，并原子更新发布状态和版本号。 */
    @Transactional
    public Map<String, Object> publish(CallContext context, long appId, String changeNote) {
        AccessControl.require(context, "agent:app:publish");
        // 先锁应用行再计算版本号，避免并发发布生成相同 version_no 并触发唯一键冲突。
        Map<String, Object> app = lockApp(appId, context.tenantId());
        Integer maxVersion = jdbc.queryForObject("SELECT COALESCE(MAX(version_no),0) FROM agt_app_version " +
                "WHERE app_id=? AND tenant_id=? AND del_flag=0", Integer.class, appId, context.tenantId());
        int version = (maxVersion == null ? 0 : maxVersion) + 1;
        long versionId = IdGenerator.next();
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("INSERT INTO agt_app_version(version_id,tenant_id,app_id,version_no,snapshot,change_note," +
                        "operator_id,create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,?,?,?,?,?,?,0)",
                versionId, context.tenantId(), appId, version, writeSnapshot(app), changeNote,
                context.userId(), now, now, context.userId());
        jdbc.update("UPDATE agt_app SET status=1,published_version=?,update_time=? " +
                "WHERE app_id=? AND tenant_id=? AND del_flag=0", version, now, appId, context.tenantId());
        appendAudit(context, "APP_PUBLISH", appId, Map.of("versionId", versionId, "version", version));
        return app(appId, context.tenantId());
    }

    /** 从租户拥有的快照恢复业务配置，但保留归属、审计和当前发布指针。 */
    @Transactional
    public Map<String, Object> rollback(CallContext context, long appId, long versionId) {
        AccessControl.require(context, "agent:app:publish");
        // 回滚与发布共用应用行锁，保证版本指针和业务配置不会被交叉覆盖。
        lockApp(appId, context.tenantId());
        Map<String, Object> version = requireVersion(appId, versionId, context.tenantId());
        Map<String, Object> snapshot = readSnapshot(version.get("snapshot"));
        MapSqlParameterSource parameters = new MapSqlParameterSource();
        StringBuilder assignments = new StringBuilder();
        for (String column : RESTORABLE_COLUMNS) {
            if (!snapshot.containsKey(column)) {
                continue;
            }
            if (!assignments.isEmpty()) {
                assignments.append(',');
            }
            assignments.append(column).append("=:").append(column);
            parameters.addValue(column, snapshot.get(column));
        }
        if (assignments.isEmpty()) {
            throw ApiException.badRequest("Application snapshot contains no restorable fields");
        }
        parameters.addValue("appId", appId);
        parameters.addValue("tenantId", context.tenantId());
        parameters.addValue("updateTime", LocalDateTime.now());
        assignments.append(",update_time=:updateTime");
        int updated = new NamedParameterJdbcTemplate(jdbc).update("UPDATE agt_app SET " + assignments +
                " WHERE app_id=:appId AND tenant_id=:tenantId AND del_flag=0", parameters);
        if (updated != 1) {
            throw ApiException.notFound("Agent application not found");
        }
        appendAudit(context, "APP_ROLLBACK", appId, Map.of("versionId", versionId));
        return app(appId, context.tenantId());
    }

    /** 读取未删除应用，不泄露其他租户资源是否存在。 */
    private Map<String, Object> app(long appId, long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_app WHERE app_id=? " +
                "AND tenant_id=? AND del_flag=0", appId, tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("Agent application not found");
        }
        return rows.get(0);
    }

    /** 锁定租户拥有的应用行，串行化同一应用的发布与回滚。 */
    private Map<String, Object> lockApp(long appId, long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_app WHERE app_id=? " +
                "AND tenant_id=? AND del_flag=0 FOR UPDATE", appId, tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("Agent application not found");
        }
        return rows.get(0);
    }

    /** 读取同时匹配应用和租户的版本快照。 */
    private Map<String, Object> requireVersion(long appId, long versionId, long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_app_version WHERE version_id=? " +
                "AND app_id=? AND tenant_id=? AND del_flag=0", versionId, appId, tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("Agent application version not found");
        }
        return rows.get(0);
    }

    /** 将完整应用行序列化为不可变快照。 */
    private String writeSnapshot(Map<String, Object> app) {
        try {
            return mapper.writeValueAsString(app);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to serialize application snapshot", ex);
        }
    }

    /** 解析快照并拒绝非对象 JSON，防止回滚注入任意结构。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> readSnapshot(Object value) {
        try {
            Map<String, Object> snapshot = mapper.readValue(String.valueOf(value), Map.class);
            if (snapshot == null) {
                throw new IllegalStateException("Snapshot is empty");
            }
            return snapshot;
        } catch (Exception ex) {
            throw new ApiException(409, "Stored application snapshot is invalid");
        }
    }

    /** 通过 Outbox 记录发布或回滚审计。 */
    private void appendAudit(CallContext context, String action, long appId, Map<String, Object> detail) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("action", action);
        payload.put("resourceType", "APP");
        payload.put("resourceId", String.valueOf(appId));
        payload.put("detail", detail);
        payload.put("source", "enterprise-agent-core");
        payload.put("userId", context.userId());
        outbox.append(DomainEvent.of("audit.record.requested.v1", String.valueOf(appId),
                context.tenantId(), payload));
    }
}
