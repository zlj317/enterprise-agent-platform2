package com.railway.agent.api;

import com.railway.agent.common.ApiException;
import com.railway.agent.common.ApiResponse;
import com.railway.agent.common.IdempotencyService;
import com.railway.agent.security.AuthUser;
import com.railway.agent.service.EvaluationService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** 评测运行创建、轮询、结果和人工标注的 HTTP 边界。 */
@RestController
@RequestMapping("/api/v1/evaluations")
public class EvaluationController {
    /** 异步执行 case，并负责租户级评测持久化。 */
    private final EvaluationService evaluations;
    /** 对携带相同 Idempotency-Key 的写重试返回原响应。 */
    private final IdempotencyService idempotency;

    /** 注入评测行为和幂等写保护。 */
    public EvaluationController(EvaluationService evaluations, IdempotencyService idempotency) {
        this.evaluations = evaluations;
        this.idempotency = idempotency;
    }

    /** 创建评测运行；相同用户/应用/key 的重试返回原响应。 */
    @PostMapping("/runs")
    public ApiResponse<Map<String, Object>> start(@AuthenticationPrincipal AuthUser user,
            @RequestBody EvaluationService.StartRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        // 命名空间包含操作人和应用，防止一个用户的 key 重放另一个用户操作。
        return ApiResponse.ok(idempotency.execute(user.userId() + ":evaluation:start:" + request.appId() + ":" + key,
                () -> evaluations.start(user, request)));
    }

    /** 轮询租户拥有的评测运行及持久化进度/汇总评分。 */
    @GetMapping("/runs/{evalRunId}")
    public ApiResponse<Map<String, Object>> detail(@AuthenticationPrincipal AuthUser user, @PathVariable long evalRunId) {
        return ApiResponse.ok(evaluations.detail(user, evalRunId));
    }

    /** 列出单次运行中各 case 的评分、延迟、工具准确率和审核标签。 */
    @GetMapping("/runs/{evalRunId}/results")
    public ApiResponse<List<Map<String, Object>>> results(@AuthenticationPrincipal AuthUser user, @PathVariable long evalRunId) {
        return ApiResponse.ok(evaluations.results(user, evalRunId));
    }

    /** 保存人工质量标签，不修改机器计算评分。 */
    @PutMapping("/results/{resultId}/label")
    public ApiResponse<Void> label(@AuthenticationPrincipal AuthUser user, @PathVariable long resultId,
            @RequestBody LabelRequest request, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        // 按操作人和结果隔离命名空间，防止重试覆盖其他用户标注。
        idempotency.execute(user.userId() + ":evaluation:label:" + resultId + ":" + key,
                () -> {
                    evaluations.label(user, resultId, request.label(), request.comment());
                    return null;
                });
        return ApiResponse.ok("Label saved", null);
    }

    /** 在任何评测变更前强制校验幂等 key。 */
    private void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
    }

    /** 审核人控制的分类和可选说明。 */
    public record LabelRequest(String label, String comment) {}
}
