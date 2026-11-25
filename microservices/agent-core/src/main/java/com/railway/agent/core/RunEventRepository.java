package com.railway.agent.core;

import com.railway.agent.contract.IdGenerator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** 持久化运行事件仓库；序号是 SSE Last-Event-ID 的续收游标。 */
@Repository
public class RunEventRepository {
    /** JDBC 数据源。 */
    private final JdbcTemplate jdbc;
    /** 事件载荷 JSON 序列化器。 */
    private final ObjectMapper mapper;

    /** 注入数据库和序列化器。 */
    public RunEventRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** 在独立事务内锁定运行行并分配下一个序号，保证多实例下也不会重复。 */
    @Transactional
    public Map<String, Object> append(long runId, long tenantId, String type, Map<String, Object> payload) {
        Long owner = jdbc.queryForObject("SELECT run_id FROM agt_run WHERE run_id=? AND tenant_id=? FOR UPDATE",
                Long.class, runId, tenantId);
        if (owner == null) {
            throw new IllegalStateException("Cannot append an event to a missing run");
        }
        Long max = jdbc.queryForObject("SELECT MAX(seq) FROM agt_run_event WHERE run_id=?", Long.class, runId);
        long seq = (max == null ? 0 : max) + 1;
        long eventId = IdGenerator.next();
        jdbc.update("""
                INSERT INTO agt_run_event(event_id,run_id,tenant_id,seq,event_type,payload,create_time)
                VALUES(?,?,?,?,?,?,?)
                """, eventId, runId, tenantId, seq, type, mapper.writeValueAsString(payload), LocalDateTime.now());
        return Map.of("id", seq, "eventId", eventId, "seq", seq, "type", type, "data", payload);
    }

    /** 按序号游标读取事件，保证断线重连不会重复或遗漏已提交阶段。 */
    public List<Map<String, Object>> after(long runId, long tenantId, long lastSeq) {
        return jdbc.query("""
                SELECT seq,event_type,payload FROM agt_run_event
                WHERE run_id=? AND tenant_id=? AND seq>? ORDER BY seq
                """, (rs, rowNum) -> map(rs), runId, tenantId, lastSeq);
    }

    /** 将数据库事件转换为 SSE 帧契约。 */
    private Map<String, Object> map(ResultSet rs) throws SQLException {
        try {
            long seq = rs.getLong("seq");
            return Map.of("id", seq, "seq", seq, "type", rs.getString("event_type"),
                    "data", mapper.readValue(rs.getString("payload"), Map.class));
        } catch (Exception ex) {
            throw new IllegalStateException("Stored run event is invalid", ex);
        }
    }
}
