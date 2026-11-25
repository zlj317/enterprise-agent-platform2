package com.railway.agent.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 独立 OpenAPI 网关启动入口；不加载任何 Servlet 业务服务包。 */
@SpringBootApplication
public class GatewayApplication {
    /** 启动响应式网关。 */
    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
