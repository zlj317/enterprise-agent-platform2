package com.railway.agent.mcp;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** MCP 工具总线启动入口；承载工具注册、授权、治理和调用审计。 */
@SpringBootApplication(scanBasePackages = {"com.railway.agent.mcp", "com.railway.agent.common"})
public class McpBusApplication {
    /** Spring Boot 可执行 JAR 的固定入口。 */
    public static void main(String[] args) {
        // 启动过程中由公共配置加载 H2/MySQL、Redis、Nacos 和服务签名密钥。
        SpringApplication.run(McpBusApplication.class, args);
    }
}
