package com.railway.agent.rag.event;

import com.railway.agent.common.JsonNumbers;
import com.railway.agent.common.event.DomainEventHandler;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.rag.service.DocumentService;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** RAG 消费工作流恢复和取消请求，只修改本域文档与切片，不直写调度任务表。 */
@Component
public class WorkflowControlHandler implements DomainEventHandler {
    /** 支持的控制事件类型。 */
    private static final Set<String> TYPES = Set.of(
            "workflow.resume.requested.v1", "workflow.cancel.requested.v1");
    /** 文档领域服务。 */
    private final DocumentService documents;

    /** 注入文档领域服务。 */
    public WorkflowControlHandler(DocumentService documents) {
        this.documents = documents;
    }

    /** 主事件类型仅用于日志标识，实际匹配由 supports 完成。 */
    @Override
    public String eventType() {
        return "workflow.resume.requested.v1";
    }

    /** 精确匹配恢复与取消事件。 */
    @Override
    public boolean supports(String type) {
        return TYPES.contains(type);
    }

    /** 按任务类型分派文档批次控制动作。 */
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
        CallContext context = new CallContext(operatorId, event.tenantId(), "workflow-control", "Workflow Control",
                List.of("SYSTEM"), List.of(), event.traceId(), "en", null);
        if ("workflow.resume.requested.v1".equals(event.eventType())) {
            documents.queueResume(context, taskId);
        } else {
            documents.cancelTaskDocuments(context, taskId);
        }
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
