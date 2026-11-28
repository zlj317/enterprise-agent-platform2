package com.railway.agent.mcp.controller;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.mcp.service.McpToolService;
import com.railway.agent.mcp.vo.McpHealthVO;
import com.railway.agent.mcp.vo.ToolInvokeVO;
import com.railway.agent.mcp.vo.ToolResultVO;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** MCP 公开 HTTP 边界，保持单体版工具调试和管理端点兼容。 */
@RestController
@RequestMapping("/api/v1")
public class McpController {
    /** 工具治理领域服务。 */
    private final McpToolService tools;

    /** 注入领域服务。 */
    public McpController(McpToolService tools) {
        this.tools = tools;
    }

    /** 通过统一治理路径调试一个工具。 */
    @PostMapping("/tools/invoke")
    public ApiResponse<ToolResultVO> invoke(@Valid @RequestBody ToolInvokeVO request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        // 公开写操作必须显式携带幂等键，避免用户重复点击产生副作用。
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
        ToolInvokeVO command = new ToolInvokeVO(request.toolCode(), request.arguments(),
                request.runId(), request.appId(), key);
        return ApiResponse.ok(tools.invoke(CallContextHolder.current(), command));
    }

    /** 探测一个 MCP 服务的健康端点。 */
    @PostMapping("/mcp/servers/{serverId}/health")
    public ApiResponse<McpHealthVO> health(@PathVariable long serverId) {
        // 管理操作由领域服务校验 tool:manage 权限和租户归属。
        return ApiResponse.ok(tools.health(CallContextHolder.current(), serverId));
    }

    /** 实时发现服务工具元数据并返回受治理的本地注册目录。 */
    @PostMapping("/mcp/servers/{serverId}/discover")
    public ApiResponse<List<Map<String, Object>>> discover(@PathVariable long serverId) {
        // demo 模式读取确定性注册表；live 模式调用远端 tools/list，新工具仍需管理员审批。
        return ApiResponse.ok(tools.discover(CallContextHolder.current(), serverId));
    }
}
