package com.railway.agent.scheduler;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 调度服务独立启动入口；只扫描调度领域和微服务公共运行时。 */
@SpringBootApplication(scanBasePackages = {"com.railway.agent.scheduler", "com.railway.agent.common"})
public class JobSchedulerApplication {
    /** 启动定时任务、事件聚合、生命周期编排和 Webhook 投递。 */
    public static void main(String[] args) {
        // 公共运行时负责加载数据库、Nacos、Redis、RocketMQ 和服务签名配置。
        SpringApplication.run(JobSchedulerApplication.class, args);
    }
}
