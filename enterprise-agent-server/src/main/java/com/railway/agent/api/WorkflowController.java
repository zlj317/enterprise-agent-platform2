package com.railway.agent.api;

import com.railway.agent.common.ApiException;
import com.railway.agent.common.ApiResponse;
import com.railway.agent.common.IdempotencyService;
import com.railway.agent.security.AuthUser;
import com.railway.agent.service.WorkflowService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** 长时文档处理任务的控制 API：提供轮询和协作式状态控制。 */
@RestController
@RequestMapping("/api/v1/workflows")
public class WorkflowController {
    /** 校验任务租户归属以及每次状态流转的合法性。 */
    private final WorkflowService workflows;
    /** 让暂停、恢复和取消操作的重试返回原始状态流转结果。 */
    private final IdempotencyService idempotency;

    /** 注入工作流状态管理和重试保护。 */
    public WorkflowController(WorkflowService workflows, IdempotencyService idempotency) {
        this.workflows = workflows;
        this.idempotency = idempotency;
    }

    /** 返回任务状态、计数器、耗时以及文档级进度。 */
    @GetMapping("/{taskId}")
    public ApiResponse<Map<String, Object>> detail(@AuthenticationPrincipal AuthUser user, @PathVariable long taskId) {
        return ApiResponse.ok(workflows.detail(user, taskId));
    }

    /** 将 RUNNING 转为 PAUSED；工作线程在下一个检查点观察到该状态。 */
    @PostMapping("/{taskId}/pause")
    public ApiResponse<Map<String, Object>> pause(@AuthenticationPrincipal AuthUser user, @PathVariable long taskId,
                                                  @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":workflow:pause:" + taskId + ":" + key,
                () -> workflows.pause(user, taskId)));
    }

    /** 将 PAUSED 恢复为 RUNNING；重试时可跳过已就绪的文档。 */
    @PostMapping("/{taskId}/resume")
    public ApiResponse<Map<String, Object>> resume(@AuthenticationPrincipal AuthUser user, @PathVariable long taskId,
                                                   @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":workflow:resume:" + taskId + ":" + key,
                () -> workflows.resume(user, taskId)));
    }

    /** 将 RUNNING/PAUSED 转为 CANCELLED，并清理未完成文档的切片。 */
    @PostMapping("/{taskId}/cancel")
    public ApiResponse<Map<String, Object>> cancel(@AuthenticationPrincipal AuthUser user, @PathVariable long taskId,
                                                   @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":workflow:cancel:" + taskId + ":" + key,
                () -> workflows.cancel(user, taskId)));
    }

    /** 在改变工作流状态前必须提供幂等键。 */
    private void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
    }
}
