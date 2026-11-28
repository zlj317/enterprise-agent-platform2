package com.railway.agent.core;

import com.railway.agent.common.IdempotencyService;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 评测运行创建、轮询、结果和人工标注的兼容 HTTP 边界。 */
@RestController
@RequestMapping("/api/v1/evaluations")
public class EvaluationController {
    /** 评测领域服务。 */
    private final EvaluationService evaluations;
    /** 持久化幂等组件。 */
    private final IdempotencyService idempotency;

    /** 注入评测服务和幂等组件。 */
    public EvaluationController(EvaluationService evaluations, IdempotencyService idempotency) {
        this.evaluations = evaluations;
        this.idempotency = idempotency;
    }

    /** 创建异步评测运行，重复请求返回首次运行 ID。 */
    @PostMapping("/runs")
    public ApiResponse<Map<String, Object>> start(@RequestAttribute("callContext") CallContext context,
            @RequestBody EvaluationService.StartRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        Map<String, Object> saved = idempotency.execute("evaluation:start:" + request.appId(), key, request,
                () -> evaluations.start(context, request));
        return ApiResponse.ok(saved);
    }

    /** 轮询评测详情和汇总指标。 */
    @GetMapping("/runs/{evalRunId}")
    public ApiResponse<Map<String, Object>> detail(@RequestAttribute("callContext") CallContext context,
                                                   @PathVariable long evalRunId) {
        return ApiResponse.ok(evaluations.detail(context, evalRunId));
    }

    /** 列出逐 case 评分结果。 */
    @GetMapping("/runs/{evalRunId}/results")
    public ApiResponse<List<Map<String, Object>>> results(@RequestAttribute("callContext") CallContext context,
            @PathVariable long evalRunId) {
        return ApiResponse.ok(evaluations.results(context, evalRunId));
    }

    /** 保存人工标签，不覆盖机器评分。 */
    @PutMapping("/results/{resultId}/label")
    public ApiResponse<Void> label(@RequestAttribute("callContext") CallContext context,
            @PathVariable long resultId, @RequestBody LabelRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        idempotency.execute("evaluation:label:" + resultId, key, request, () -> {
            evaluations.label(context, resultId, request.label(), request.comment());
            return Map.of("saved", true);
        });
        return ApiResponse.ok("Label saved", null);
    }

    /** 校验评测写操作幂等键。 */
    private void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
    }

    /** 人工复核标签和备注。 */
    public record LabelRequest(String label, String comment) {
    }
}
