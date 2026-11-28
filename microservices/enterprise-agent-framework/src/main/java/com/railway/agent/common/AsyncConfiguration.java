package com.railway.agent.common;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/** 创建有界执行器，供 SSE 和后台运行使用。 */
@Configuration
public class AsyncConfiguration {
    /** 暴露有界 TaskExecutor，确保 SSE、评测和 v2 异步运行都能按 Executor 类型注入。 */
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
