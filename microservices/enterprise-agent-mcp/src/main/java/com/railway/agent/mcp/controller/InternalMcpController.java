package com.railway.agent.mcp.controller;

import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.mcp.service.McpToolService;
import com.railway.agent.mcp.vo.ToolCandidateVO;
import com.railway.agent.mcp.vo.ToolInvokeVO;
import com.railway.agent.mcp.vo.ToolResultVO;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Agent Core 专用 MCP 内部接口；身份由公共服务签名过滤器恢复。 */
@RestController
@RequestMapping("/internal/mcp")
public class InternalMcpController {
    /** 工具治理领域服务。 */
    private final McpToolService tools;

    /** 注入领域服务。 */
    public InternalMcpController(McpToolService tools) {
        this.tools = tools;
    }

    /** 返回当前用户在该应用下可执行的工具目录。 */
    @GetMapping("/apps/{appId}/tools")
    public List<ToolCandidateVO> appTools(@PathVariable long appId) {
        // 直接返回领域 DTO，便于 InternalServiceClient 统一解包。
        return tools.tools(CallContextHolder.current(), appId);
    }

    /** 为一次 Agent 运行执行工具。 */
    @PostMapping("/invoke")
    public ToolResultVO invoke(@Valid @RequestBody ToolInvokeVO request) {
        // MCP 域再次执行授权、Schema、限流、幂等和熔断，不信任 Agent 预判。
        return tools.invoke(CallContextHolder.current(), request);
    }
}
