package com.railway.agent.mcp.vo;

import java.util.Map;

/** Agent Core 使用的稳定工具目录契约。 */
public record ToolCandidateVO(
        /** 工具主键，供绑定和审计关联。 */
        long toolId,
        /** 全局工具代码，也是 JSON-RPC 调用名。 */
        String toolCode,
        /** 展示给用户的工具名称。 */
        String toolName,
        /** READ/HIGH 等风险级别，供前端二次确认。 */
        String riskLevel,
        /** 工具输入 JSON Schema，必须原样传递给模型。 */
        Map<String, Object> inputSchema,
        /** 单次调用超时毫秒数。 */
        int timeoutMs) {
}
