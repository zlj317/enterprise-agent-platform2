package com.railway.agent.scheduler.config;

import com.railway.agent.common.ResourceCatalog;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.http.HttpClient;
import java.time.Duration;

/** 调度领域 Bean；资源目录严格限定任务、策略、Webhook 和归档证据表。 */
@Configuration
@EnableConfigurationProperties(SchedulerProperties.class)
public class SchedulerConfiguration {
    /** 注册调度服务独占的资源白名单。 */
    @Bean
    public ResourceCatalog resourceCatalog() {
        return new ResourceCatalog()
                .register("workflow-tasks", "agt_workflow_task", "task_id", false)
                .register("lifecycle-policies", "sys_lifecycle_policy", "policy_id", false)
                .register("webhooks", "sys_webhook", "webhook_id", false)
                // 归档证据只允许调度服务写入，通用管理端只能读取。
                .register("archive-logs", "kb_archive_log", "archive_id", true);
    }

    /** 创建支持连接超时且不自动跟随重定向的 Webhook 客户端。 */
    @Bean
    public HttpClient webhookHttpClient(SchedulerProperties properties) {
        return HttpClient.newBuilder()
                .connectTimeout(properties.getConnectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }
}
