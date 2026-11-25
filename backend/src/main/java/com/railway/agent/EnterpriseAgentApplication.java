package com.railway.agent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 可运行的企业级 Agent 模块化单体应用入口。
 * 组件扫描、自动配置、属性绑定和内嵌服务器启动均从这里开始；生产可直接打成可执行 JAR。
 */
@SpringBootApplication
public class EnterpriseAgentApplication {
    /** 启动 Spring，可传入 --server.port、--spring.profiles.active 等命令行参数。 */
    public static void main(String[] args) {
        SpringApplication.run(EnterpriseAgentApplication.class, args);
    }
}
