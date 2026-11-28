package com.railway.agent.mcp.service;

import com.railway.agent.contract.CallContext;
import com.railway.agent.mcp.vo.McpHealthVO;
import com.railway.agent.mcp.vo.ToolCandidateVO;
import com.railway.agent.mcp.vo.ToolInvokeVO;
import com.railway.agent.mcp.vo.ToolResultVO;

import java.util.List;
import java.util.Map;

/** MCP 工具总线领域接口；控制器只处理 HTTP 边界和参数校验。 */
public interface McpToolService {
    /** 返回应用已绑定、已发布且当前用户有权限使用的工具目录。 */
    List<ToolCandidateVO> tools(CallContext context, long appId);

    /** 完成授权、Schema、限流、幂等、重试、熔断和审计后执行工具。 */
    ToolResultVO invoke(CallContext context, ToolInvokeVO request);

    /** 探测服务端点并更新健康状态。 */
    McpHealthVO health(CallContext context, long serverId);

    /** 返回服务已注册工具，并刷新服务工具数量。 */
    List<Map<String, Object>> discover(CallContext context, long serverId);
}
