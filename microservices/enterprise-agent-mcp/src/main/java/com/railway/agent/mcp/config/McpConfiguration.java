package com.railway.agent.mcp.config;

import com.railway.agent.common.ResourceCatalog;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** MCP 域资源目录；工具调用日志只读，防止通用 CRUD 篡改审计轨迹。 */
@Configuration
public class McpConfiguration {
    /** 注册网关已经路由的五个 MCP 资源键。 */
    @Bean
    public ResourceCatalog resourceCatalog() {
        return new ResourceCatalog()
                // 服务注册表允许管理员维护端点、协议和健康配置。
                .register("mcp-servers", "agt_mcp_server", "server_id", false)
                // 工具定义允许维护 Schema、权限、限流和发布状态。
                .register("tools", "agt_tool", "tool_id", false)
                // 应用绑定决定工具是否出现在 Agent 的可执行目录。
                .register("app-tools", "agt_app_tool", "id", false)
                // 用户临时授权必须由审批或授权流程写入。
                .register("tool-grants", "sys_tool_grant", "grant_id", false)
                // 调用日志只允许查询和导出，禁止修改或删除。
                .register("tool-logs", "agt_tool_invoke_log", "log_id", true);
    }
}
