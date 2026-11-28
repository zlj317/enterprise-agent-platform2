package com.railway.agent.mcp.vo;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.Map;

/** 公开调试和 Agent 内部运行共用的工具调用请求。 */
public record ToolInvokeVO(
        /** 必填工具代码，不允许通过名称模糊匹配。 */
        @NotBlank @Size(max = 128) String toolCode,
        /** 必填参数对象； Schema 校验会拒绝未知字段和错误类型。 */
        @NotNull Map<String, Object> arguments,
        /** Agent 运行 ID；公开调试可为空。 */
        Long runId,
        /** Agent 应用 ID；大于零时强制校验应用绑定。 */
        Long appId,
        /** 公开调试幂等键；Agent 内部调用使用 runId 天然去重。 */
        @Size(max = 128) String idempotencyKey) {
}
