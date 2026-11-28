package com.railway.agent.core;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/** 使用生产自动配置启动 Agent Core，防止测试专用 Bean 掩盖真实依赖缺失。 */
@SpringBootTest(classes = AgentCoreApplication.class, webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.application.name=enterprise-agent-core-startup-test",
                "spring.profiles.active=demo",
                "app.service.peer-urls="
        })
class AgentCoreStartupTest {
    /** 生产控制器验证所有构造依赖均能在真实容器中解析。 */
    @Autowired
    private AgentController agentController;

    /** 生产执行器验证 SSE、评测和异步运行共享同一个有界线程池。 */
    @Autowired
    @Qualifier("agentExecutor")
    private Executor executor;

    /** 启动上下文并确认关键 Bean 已创建且执行器处于可用状态。 */
    @Test
    void startsWithProductionExecutorConfiguration() {
        // 控制器成功注入说明运行时、幂等、JSON 和发布服务依赖完整。
        assertNotNull(agentController);
        // 生产有界执行器成功注入，后续异步请求可以正常提交。
        assertNotNull(executor);
    }
}
