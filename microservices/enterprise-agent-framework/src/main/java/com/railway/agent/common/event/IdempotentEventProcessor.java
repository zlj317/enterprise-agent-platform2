package com.railway.agent.common.event;

import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.DomainEvent;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/** 使用 Inbox 唯一键和本地事务保证事件处理恰好生效一次。 */
@Service
public class IdempotentEventProcessor {
    /** 当前服务名，作为 Inbox 消费者标识。 */
    private final String consumer;
    /** JDBC 模板。 */
    private final JdbcTemplate jdbc;
    /** 事务模板。 */
    private final TransactionTemplate transactions;
    /** 当前服务注册的全部领域处理器。 */
    private final List<DomainEventHandler> handlers;

    /** 注入消费者标识、事务和处理器集合。 */
    public IdempotentEventProcessor(ServicePropertiesLocator locator, JdbcTemplate jdbc,
                                    TransactionTemplate transactions, List<DomainEventHandler> handlers) {
        this.consumer = locator.name();
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.handlers = handlers;
    }

    /** 首次事件写入 Inbox 后执行处理；重复事件直接返回 false。 */
    public boolean process(DomainEvent event) {
        CallContext previous = CallContextHolder.current();
        CallContextHolder.set(CallContext.system(event.tenantId(), event.traceId()));
        try {
            return transactions.execute(status -> {
                jdbc.update("INSERT INTO ms_inbox_event(consumer,event_id,event_type) VALUES(?,?,?)",
                        consumer, event.eventId(), event.eventType());
                for (DomainEventHandler handler : handlers) {
                    if (handler.supports(event.eventType())) {
                        handler.handle(event);
                    }
                }
                return true;
            });
        } catch (DuplicateKeyException duplicate) {
            // 唯一键冲突说明其他实例已经处理或正在处理同一事件。
            return false;
        } finally {
            CallContextHolder.set(previous);
        }
    }
}
