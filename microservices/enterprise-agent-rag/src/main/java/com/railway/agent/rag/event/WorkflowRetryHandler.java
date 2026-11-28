package com.railway.agent.rag.event;

import com.railway.agent.common.JsonNumbers;
import com.railway.agent.common.event.DomainEventHandler;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.rag.service.DocumentService;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** RAG 消费工作流重试请求，只重新处理本域失败文档，不直接修改调度任务表。 */
@Component
public class WorkflowRetryHandler implements DomainEventHandler {
    /** 文档领域服务。 */
    private final DocumentService documents;

    /** 注入文档领域服务。 */
    public WorkflowRetryHandler(DocumentService documents) {
        this.documents = documents;
    }

    /** 仅消费工作流重试请求。 */
    @Override
    public String eventType() {
        return "workflow.retry.requested.v1";
    }

    /** 文档批次按失败文档重新入队，并回传当前重试代次。 */
    @Override
    public void handle(DomainEvent event) {
        Map<String, Object> payload = event.payload() == null ? Map.of() : event.payload();
        if (!"DOCUMENT_BATCH".equals(text(payload.get("taskType")))) {
            return;
        }
        long taskId = number(payload.get("taskId"));
        if (taskId <= 0) {
            return;
        }
        long operatorId = number(payload.get("operatorId"));
        // 后台身份不伪造管理员权限，只保留租户、操作者和追踪信息供文档持久化使用。
        CallContext context = new CallContext(operatorId, event.tenantId(), "workflow-retry", "Workflow Retry",
                List.of("SYSTEM"), List.of(), event.traceId(), "en", null);
        documents.queueRetry(context, taskId, text(payload.get("retryEventId")));
    }

    /** 空值安全地读取整数，并兼容安全 Long 序列化产生的字符串。 */
    private long number(Object value) {
        return JsonNumbers.longValue(value);
    }

    /** 空值安全地读取文本。 */
    private String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
