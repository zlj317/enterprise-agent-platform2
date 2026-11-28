package com.railway.agent.mcp.vo;

/** MCP 服务健康检查回执。 */
public record McpHealthVO(
        /** 被探测的服务注册 ID。 */
        long serverId,
        /** HEALTHY 或 UNHEALTHY。 */
        String health,
        /** 本次探测真实耗时。 */
        long latencyMs,
        /** DEMO 使用本地模拟，LIVE 使用真实 HTTP 探测。 */
        String mode) {
}
