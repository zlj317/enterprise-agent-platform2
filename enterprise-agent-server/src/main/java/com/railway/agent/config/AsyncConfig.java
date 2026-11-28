package com.railway.agent.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 定义 SSE 流式响应和后台领域任务共享的有界线程池。 */
@Configuration
public class AsyncConfig {
    /**
     * 创建快速失败线程池：16 个核心线程、最多 64 个工作线程、200 个排队任务。
     * AbortPolicy 会直接拒绝超载任务，避免无界队列耗尽内存。
     */
    @Bean(destroyMethod = "shutdown")
    public ExecutorService platformExecutor() {
        return new ThreadPoolExecutor(16, 64, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(200), new ThreadPoolExecutor.AbortPolicy());
    }
}
