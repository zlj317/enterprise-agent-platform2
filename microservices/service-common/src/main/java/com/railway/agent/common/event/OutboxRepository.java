package com.railway.agent.common.event;

import com.railway.agent.contract.DomainEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

/** 领域事件 Outbox 仓库；写入必须与业务变更处于同一个本地事务。 */
@Repository
public class OutboxRepository {
    /** 一批最多投递 100 条，避免长事务和消息队列堵塞。 */
    private static final int BATCH_SIZE = 100;
    /** JDBC 模板。 */
    private final JdbcTemplate jdbc;
    /** JSON 序列化器。 */
    private final ObjectMapper mapper;

    /** 注入数据库和序列化依赖。 */
    public OutboxRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** 在业务事务内写入待投递事件。 */
    public void append(DomainEvent event) {
        try {
            jdbc.update("""
                    INSERT INTO ms_outbox_event(event_id,event_type,aggregate_id,tenant_id,trace_id,payload,
                    status,retry_count,create_time,update_time) VALUES(?,?,?,?,?,?,'PENDING',0,?,?)
                    """, event.eventId(), event.eventType(), event.aggregateId(), event.tenantId(),
                    event.traceId(), mapper.writeValueAsString(event), Timestamp.from(Instant.now()),
                    Timestamp.from(Instant.now()));
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to append domain event to outbox", ex);
        }
    }

    /** 按创建顺序读取待投递或可重试事件。 */
    public List<DomainEvent> pending() {
        return jdbc.query("""
                SELECT * FROM ms_outbox_event WHERE status='PENDING' OR (status='FAILED' AND retry_count<10)
                ORDER BY create_time LIMIT ?
                """, (rs, rowNum) -> map(rs, rowNum), BATCH_SIZE);
    }

    /** 投递成功后更新状态；重复投递不会产生额外业务副作用，由 Inbox 保证幂等。 */
    public void markPublished(String eventId) {
        jdbc.update("UPDATE ms_outbox_event SET status='PUBLISHED',published_time=?,update_time=? WHERE event_id=?",
                Timestamp.from(Instant.now()), Timestamp.from(Instant.now()), eventId);
    }

    /** 投递失败时保留事件并递增重试次数。 */
    public void markFailed(String eventId, String error) {
        jdbc.update("UPDATE ms_outbox_event SET status='FAILED',retry_count=retry_count+1,last_error=?,update_time=? WHERE event_id=?",
                truncate(error), Timestamp.from(Instant.now()), eventId);
    }

    /** 将 Outbox 行反序列化为统一领域事件。 */
    private DomainEvent map(ResultSet rs, int rowNum) throws SQLException {
        try {
            return mapper.readValue(rs.getString("payload"), DomainEvent.class);
        } catch (Exception ex) {
            throw new IllegalStateException("Stored outbox event is invalid", ex);
        }
    }

    /** 限制错误文本长度，避免数据库字段溢出。 */
    private String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 1000 ? value : value.substring(0, 1000);
    }
}
