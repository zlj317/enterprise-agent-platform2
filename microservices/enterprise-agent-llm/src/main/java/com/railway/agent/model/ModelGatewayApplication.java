package com.railway.agent.model;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 模型网关启动入口；只扫描模型域和微服务公共运行时。 */
@SpringBootApplication(scanBasePackages = {"com.railway.agent.model", "com.railway.agent.common"})
public class ModelGatewayApplication {
    /** 启动模型路由、供应商调用和 Token 用量服务。 */
    public static void main(String[] args) {
        SpringApplication.run(ModelGatewayApplication.class, args);
    }
}
