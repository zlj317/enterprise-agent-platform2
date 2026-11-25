package com.railway.agent.common;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/** 创建有界执行器，供 SSE 和后台运行使用。 */
@Configuration
public class AsyncConfiguration {
    /** 限制线程数量，避免模型或工具等待拖垮服务。 */
    @Bean
    public ThreadPoolTaskExecutor agentExecutor(ContextTaskDecorator decorator) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(16);
        executor.setQueueCapacity(64);
        executor.setThreadNamePrefix("agent-run-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setTaskDecorator(decorator);
        executor.initialize();
        return executor;
    }
}
