package com.railway.agent.core;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Agent Core 启动入口；只扫描编排域和微服务公共运行时。 */
@SpringBootApplication(scanBasePackages = {"com.railway.agent.core", "com.railway.agent.common"})
public class AgentCoreApplication {
    /** 启动 Agent 编排、会话、运行事件和评测服务。 */
    public static void main(String[] args) {
        SpringApplication.run(AgentCoreApplication.class, args);
    }
}
