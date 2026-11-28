package com.railway.agent.core;

import com.railway.agent.common.IdempotencyService;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Prompt Studio 兼容 HTTP 边界；所有写操作强制使用持久化幂等键。 */
@RestController
@RequestMapping("/api/v1/prompts")
public class PromptController {
    /** Prompt 领域服务。 */
    private final PromptService prompts;
    /** 数据库持久化幂等。 */
    private final IdempotencyService idempotency;

    /** 注入 Prompt 服务和幂等组件。 */
    public PromptController(PromptService prompts, IdempotencyService idempotency) {
        this.prompts = prompts;
        this.idempotency = idempotency;
    }

    /** 编译草稿或已存储正文，不产生持久化副作用。 */
    @PostMapping("/compile")
    public ApiResponse<Map<String, Object>> compile(@RequestAttribute("callContext") CallContext context,
                                                    @RequestBody CompileRequest request) {
        return ApiResponse.ok(prompts.compile(context, request.templateId(), request.versionId(),
                request.variables(), request.content()));
    }

    /** 发布一个 Prompt 版本并记录变更说明。 */
    @PostMapping("/versions/{versionId}/publish")
    public ApiResponse<Map<String, Object>> publish(@RequestAttribute("callContext") CallContext context,
            @PathVariable long versionId, @RequestBody PublishRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        Map<String, Object> saved = idempotency.execute("prompt:publish:" + versionId, key, request,
                () -> prompts.publishVersion(context, versionId, request.changeNote()));
        return ApiResponse.ok(saved);
    }

    /** 结束 A/B 实验并返回服务端选出的获胜版本。 */
    @PostMapping("/experiments/{experimentId}/conclude")
    public ApiResponse<Map<String, Object>> conclude(@RequestAttribute("callContext") CallContext context,
            @PathVariable long experimentId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        Map<String, Object> saved = idempotency.execute("prompt:conclude:" + experimentId, key,
                Map.of("experimentId", experimentId), () -> prompts.concludeExperiment(context, experimentId));
        return ApiResponse.ok(saved);
    }

    /** 列出可复用片段。 */
    @GetMapping("/fragments")
    public ApiResponse<List<Map<String, Object>>> fragments(@RequestAttribute("callContext") CallContext context,
            @RequestParam(required = false) String type) {
        return ApiResponse.ok(prompts.fragments(context, type));
    }

    /** 渲染片段并增加使用次数。 */
    @PostMapping("/fragments/{fragmentId}/render")
    public ApiResponse<Map<String, Object>> render(@RequestAttribute("callContext") CallContext context,
            @PathVariable long fragmentId, @RequestBody RenderRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        Map<String, Object> saved = idempotency.execute("prompt:render:" + fragmentId, key, request,
                () -> prompts.renderFragment(context, fragmentId, request.variables()));
        return ApiResponse.ok(saved);
    }

    /** 拒绝缺少幂等键的发布、实验和渲染请求。 */
    private void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
    }

    /** 草稿编译请求；content 优先于 versionId 和 templateId。 */
    public record CompileRequest(Long templateId, Long versionId, Map<String, Object> variables, String content) {
    }

    /** 版本发布变更说明。 */
    public record PublishRequest(String changeNote) {
    }

    /** 片段渲染变量映射。 */
    public record RenderRequest(Map<String, Object> variables) {
    }
}
