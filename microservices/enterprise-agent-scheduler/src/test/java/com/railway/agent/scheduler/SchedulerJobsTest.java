package com.railway.agent.scheduler;

import com.railway.agent.scheduler.jobs.SchedulerJobs;
import com.railway.agent.scheduler.service.SchedulerService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 验证后台任务在 Spring 7 调度处理器中能够完成注册，避免仅关闭调度的服务测试漏报启动错误。 */
class SchedulerJobsTest {
    /** 使用最小 Spring 上下文，不连接数据库或启动完整应用。 */
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            // 最小配置显式开启调度，从而真正执行 @Scheduled 注解校验。
            .withUserConfiguration(SchedulingConfiguration.class);

    /** cron 与 fixedDelay 注解必须同时满足 Spring 7 的触发器约束。 */
    @Test
    void registersJobsWithSpringSevenSchedulingRules() {
        // 上下文启动失败会直接让测试失败，并保留原始 IllegalStateException。
        runner.run(context -> assertThat(context).hasSingleBean(SchedulerJobs.class));
    }

    /** 只装配调度器和模拟领域服务，避免后台任务访问外部系统。 */
    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class SchedulingConfiguration {
        /** 提供模拟服务，后台线程不会触发真实数据库或 Webhook 调用。 */
        @Bean
        SchedulerService schedulerService() {
            // Mockito 返回零值，定时任务即使提前执行也不会影响其他测试。
            return mock(SchedulerService.class);
        }

        /** 将真实 SchedulerJobs 放入容器，使注解由 Spring 统一解析。 */
        @Bean
        SchedulerJobs schedulerJobs(SchedulerService schedulerService) {
            // 使用生产构造函数，确保测试覆盖实际 Bean 定义。
            return new SchedulerJobs(schedulerService);
        }
    }
}
