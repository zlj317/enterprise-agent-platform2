package com.railway.agent.scheduler.controller;

import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.ServiceHeaders;
import com.railway.agent.scheduler.service.SchedulerService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 调度域内部接口；只允许持有平台服务令牌的领域服务创建文档工作流。 */
@RestController
@RequestMapping("/internal/workflows")
public class InternalSchedulerController {
    /** 调度领域服务。 */
    private final SchedulerService scheduler;

    /** 注入调度领域服务。 */
    public InternalSchedulerController(SchedulerService scheduler) {
        this.scheduler = scheduler;
    }

    /** 创建文档批次任务，RAG 仅保存返回的 taskId，不直接写工作流表。 */
    @PostMapping("/document-batches")
    public ApiResponse<Map<String, Object>> createDocumentBatch(
            @Valid @RequestBody DocumentBatchRequest request,
            @RequestHeader(ServiceHeaders.IDEMPOTENCY_KEY) String idempotencyKey) {
        return ApiResponse.ok(scheduler.createDocumentBatch(CallContextHolder.current(),
                request.datasetId(), request.totalItems(), idempotencyKey));
    }

    /** RAG 在解析前后读取权威任务状态，不直接查询调度表。 */
    @GetMapping("/{taskId}/state")
    public ApiResponse<Map<String, Object>> taskState(@PathVariable long taskId) {
        return ApiResponse.ok(scheduler.taskState(CallContextHolder.current(), taskId));
    }

    /** RAG 文档写入失败时补偿取消空批次；重复调用安全返回 false。 */
    @PostMapping("/document-batches/{taskId}/cancel")
    public ApiResponse<Map<String, Object>> cancelDocumentBatch(@PathVariable long taskId) {
        boolean cancelled = scheduler.cancelDocumentBatch(CallContextHolder.current(), taskId);
        return ApiResponse.ok(Map.of("taskId", taskId, "cancelled", cancelled));
    }

    /**
     * 文档批次创建参数。
     *
     * @param datasetId 当前租户知识集 ID
     * @param totalItems 本批次文件数量
     */
    public record DocumentBatchRequest(@Min(1) long datasetId,
                                       @Min(1) @Max(500) int totalItems) {
    }
}
