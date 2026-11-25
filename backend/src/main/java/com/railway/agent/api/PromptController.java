package com.railway.agent.api;

import com.railway.agent.common.ApiException;
import com.railway.agent.common.ApiResponse;
import com.railway.agent.common.IdempotencyService;
import com.railway.agent.security.AuthUser;
import com.railway.agent.service.PromptService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Prompt Studio API：安全预览编译、版本发布、A/B 实验结论和提示词片段。 */
@RestController
@RequestMapping("/api/v1/prompts")
public class PromptController {
    /** 解析提示词版本、校验变量，并持久化发布和实验状态流转。 */
    private final PromptService prompts;
    /** 网络重试时防止重复发布、结束实验或渲染片段产生副作用。 */
    private final IdempotencyService idempotency;

    /** 注入提示词业务和幂等写入支持。 */
    public PromptController(PromptService prompts, IdempotencyService idempotency) {
        this.prompts = prompts;
        this.idempotency = idempotency;
    }

    /** 渲染草稿或已存储内容，但不发布版本，也不增加使用计数。 */
    @PostMapping("/compile")
    public ApiResponse<Map<String, Object>> compile(@AuthenticationPrincipal AuthUser user,
                                                    @RequestBody CompileRequest request) {
        return ApiResponse.ok(prompts.compile(user, request.templateId(), request.versionId(), request.variables(), request.content()));
    }

    /** 发布一个租户所有的提示词版本，并记录变更说明。 */
    @PostMapping("/versions/{versionId}/publish")
    public ApiResponse<Map<String, Object>> publish(@AuthenticationPrincipal AuthUser user, @PathVariable long versionId,
                                                    @RequestBody PublishRequest request,
                                                    @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":prompt:publish:" + versionId + ":" + key,
                () -> prompts.publishVersion(user, versionId, request.changeNote())));
    }

    /** 结束 A/B 实验，并根据已持久化指标选出获胜版本。 */
    @PostMapping("/experiments/{experimentId}/conclude")
    public ApiResponse<Map<String, Object>> conclude(@AuthenticationPrincipal AuthUser user, @PathVariable long experimentId,
                                                     @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":prompt:conclude:" + experimentId + ":" + key,
                () -> prompts.concludeExperiment(user, experimentId)));
    }

    /** 列出可复用提示词片段，可按片段类型过滤。 */
    @GetMapping("/fragments")
    public ApiResponse<List<Map<String, Object>>> fragments(@AuthenticationPrincipal AuthUser user,
                                                           @RequestParam(required = false) String type) {
        return ApiResponse.ok(prompts.fragments(user, type));
    }

    /** 使用传入变量渲染片段，供编辑器预览。 */
    @PostMapping("/fragments/{fragmentId}/render")
    public ApiResponse<Map<String, Object>> render(@AuthenticationPrincipal AuthUser user, @PathVariable long fragmentId,
                                                   @RequestBody RenderRequest request,
                                                   @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        requireKey(key);
        return ApiResponse.ok(idempotency.execute(user.userId() + ":prompt:render:" + fragmentId + ":" + key,
                () -> prompts.renderFragment(user, fragmentId, request.variables())));
    }

    /** 强制提示词变更及会更新使用量的预览操作具备重试保护。 */
    private void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
    }

    /** 通过版本或模板 ID 读取已存储正文；未保存草稿优先使用直接传入的 content。 */
    public record CompileRequest(Long templateId, Long versionId, Map<String, Object> variables, String content) {}
    /** 发布版本时附加的可选变更说明。 */
    public record PublishRequest(String changeNote) {}
    /** 应用到可复用片段中的占位符变量值。 */
    public record RenderRequest(Map<String, Object> variables) {}
}
