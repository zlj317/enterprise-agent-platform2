package com.railway.agent.mcp.event;

import com.railway.agent.common.JsonNumbers;
import com.railway.agent.common.event.DomainEventHandler;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.mcp.repository.McpRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Map;

/** MCP 消费审批通过事件并物化临时工具授权，避免 IAM 跨域写授权表。 */
@Component
public class ApprovalGrantHandler implements DomainEventHandler {
    /** MCP 工具与授权仓库。 */
    private final McpRepository repository;

    /** 注入 MCP 仓库。 */
    public ApprovalGrantHandler(McpRepository repository) {
        this.repository = repository;
    }

    /** 仅消费审批决定事件。 */
    @Override
    public String eventType() {
        return "approval.decided.v1";
    }

    /** 只有工具授权类型的 APPROVED 决定才创建 24 小时临时授权。 */
    @Override
    public void handle(DomainEvent event) {
        Map<String, Object> payload = event.payload() == null ? Map.of() : event.payload();
        if (!"TOOL_GRANT".equals(text(payload.get("bizType")))
                || !"APPROVED".equals(text(payload.get("state")))) {
            return;
        }
        long approvalId = number(payload.get("approvalId"));
        if (approvalId <= 0 || repository.toolGrantExists(event.tenantId(), approvalId)) {
            return;
        }
        String toolCode = text(payload.get("targetId"));
        long userId = number(payload.get("applicantId"));
        if (toolCode.isBlank() || userId <= 0) {
            return;
        }
        try {
            // 工具必须仍存在于同一租户，防止已删除工具的审批事件重新激活授权。
            repository.tool(toolCode, event.tenantId());
        } catch (ApiException notFound) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        repository.insertToolGrant(event.tenantId(), userId, toolCode, approvalId, now, now.plusHours(24));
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
