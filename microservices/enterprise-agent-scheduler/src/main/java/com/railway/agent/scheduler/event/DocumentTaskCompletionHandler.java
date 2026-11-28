package com.railway.agent.scheduler.event;

import com.railway.agent.common.JsonNumbers;
import com.railway.agent.common.event.DomainEventHandler;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.scheduler.repository.SchedulerRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Map;

/** 消费 RAG 文档任务回执；任务表只由调度服务更新，并通过重试代次拒绝过期结果。 */
@Component
public class DocumentTaskCompletionHandler implements DomainEventHandler {
    /** 调度仓库。 */
    private final SchedulerRepository repository;

    /** 注入调度仓库。 */
    public DocumentTaskCompletionHandler(SchedulerRepository repository) {
        this.repository = repository;
    }

    /** 仅消费文档任务完成事件。 */
    @Override
    public String eventType() {
        return "document.task.completed.v1";
    }

    /** 校验代次后原子推进任务计数和终态。 */
    @Override
    public void handle(DomainEvent event) {
        Map<String, Object> payload = event.payload() == null ? Map.of() : event.payload();
        long taskId = number(payload.get("taskId"));
        if (taskId <= 0) {
            return;
        }
        String activeGeneration = repository.retryGeneration(event.tenantId(), taskId);
        String resultGeneration = text(payload.get("retryEventId"));
        // 已进入重试代次后，初次上传或上一轮解析的迟到回执必须被忽略。
        if (!activeGeneration.isBlank() && !activeGeneration.equals(resultGeneration)) {
            return;
        }
        int succeeded = (int) Math.min(Integer.MAX_VALUE, Math.max(0, number(payload.get("succeeded"))));
        int failed = (int) Math.min(Integer.MAX_VALUE, Math.max(0, number(payload.get("failed"))));
        if (succeeded + failed <= 0) {
            if (Boolean.TRUE.equals(payload.get("noDocuments")) && !activeGeneration.isBlank()
                    && activeGeneration.equals(resultGeneration)) {
                repository.completeEmptyDocumentRetry(event.tenantId(), taskId, LocalDateTime.now());
            }
            return;
        }
        repository.applyDocumentCompletion(event.tenantId(), taskId, succeeded, failed, LocalDateTime.now());
    }

    /** 空值安全地读取长整数，并兼容安全 Long 序列化产生的字符串。 */
    private long number(Object value) {
        return JsonNumbers.longValue(value);
    }

    /** 空值安全地读取文本。 */
    private String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
