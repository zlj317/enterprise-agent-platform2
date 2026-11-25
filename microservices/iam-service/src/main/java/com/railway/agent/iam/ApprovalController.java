package com.railway.agent.iam;

import com.railway.agent.contract.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.Map;

/** 兼容单体治理路径的审批创建与决定接口。 */
@RestController
@RequestMapping("/api/v1/governance")
public class ApprovalController {
    /** 审批领域服务。 */
    private final ApprovalService approvals;

    /** 注入审批服务。 */
    public ApprovalController(ApprovalService approvals) {
        this.approvals = approvals;
    }

    /** 创建工具授权或其他受控变更审批。 */
    @PostMapping("/approvals")
    public ApiResponse<Map<String, Object>> create(@Valid @RequestBody CreateApprovalRequest request) {
        return ApiResponse.ok(approvals.create(request.bizType(), request.bizRef(), request.targetId(),
                request.reason(), request.priority(), request.expireTime()));
    }

    /** 批准或拒绝待处理审批。 */
    @PostMapping("/approvals/{approvalId}/decision")
    public ApiResponse<Map<String, Object>> decide(@PathVariable long approvalId,
                                                    @Valid @RequestBody DecisionRequest request) {
        return ApiResponse.ok(approvals.decide(approvalId, request.action(), request.comment()));
    }

    /** 创建审批的输入契约。 */
    public record CreateApprovalRequest(String bizType, String bizRef, String targetId, String reason,
                                        String priority,
                                        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime expireTime) {
    }

    /** 审批决定输入契约。 */
    public record DecisionRequest(String action, String comment) {
    }
}
