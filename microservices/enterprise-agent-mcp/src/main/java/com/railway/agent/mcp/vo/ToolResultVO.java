package com.railway.agent.mcp.vo;

import java.util.Map;

/** 工具执行结果；字段与 Agent Core 的 ToolResult 契约严格一致。 */
public record ToolResultVO(
        /** 工具返回的结构化输出，不直接信任上游额外元数据。 */
        Map<String, Object> output,
        /** 首次执行耗时；幂等命中固定为零。 */
        long costMs,
        /** 是否从持久化幂等记录返回首次结果。 */
        boolean idempotentHit) {
}
