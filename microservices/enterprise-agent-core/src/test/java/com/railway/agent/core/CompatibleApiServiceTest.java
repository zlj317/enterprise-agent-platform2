package com.railway.agent.core;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Agent Core 兼容接口集成测试；覆盖 Prompt、应用版本、异步评测、幂等和租户隔离。 */
@SpringBootTest(classes = {AgentCoreApplication.class, CompatibleApiServiceTest.TestConfig.class},
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.application.name=enterprise-agent-core-compatible-test",
                "spring.profiles.active=demo",
                "spring.main.allow-bean-definition-overriding=true",
                "app.service.peer-urls="
        })
class CompatibleApiServiceTest {
    /** Prompt 兼容服务。 */
    @Autowired
    private PromptService prompts;
    /** Prompt 兼容控制器，用于验证持久化幂等。 */
    @Autowired
    private PromptController promptController;
    /** 应用发布与回滚服务。 */
    @Autowired
    private ApplicationReleaseService releases;
    /** 评测兼容控制器，用于验证创建和标注幂等。 */
    @Autowired
    private EvaluationController evaluationController;
    /** 模拟真实 Agent 运行时，避免兼容接口测试访问外部服务。 */
    @Autowired
    private AgentRuntimeService runtime;
    /** 测试数据库。 */
    @Autowired
    private JdbcTemplate jdbc;
    /** 快照 JSON 工具。 */
    @Autowired
    private ObjectMapper mapper;
    /** 具备全部兼容接口权限的测试用户。 */
    private final CallContext context = new CallContext(4001, 1001, "core-tester", "Core Tester",
            List.of("USER"), List.of("prompt:manage", "agent:app:publish", "eval:run:create", "eval:view"),
            "core-compatible-test", "zh-CN", null);

    /** 清理测试领域事实并恢复调用上下文。 */
    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM agt_eval_result WHERE create_by=4001");
        jdbc.update("DELETE FROM agt_eval_run WHERE create_by=4001");
        jdbc.update("DELETE FROM agt_app_version WHERE app_id=990301");
        jdbc.update("DELETE FROM agt_app WHERE app_id=990301");
        jdbc.update("DELETE FROM agt_prompt_abtest WHERE experiment_id=990104");
        jdbc.update("DELETE FROM agt_prompt_fragment WHERE fragment_id=990103");
        jdbc.update("DELETE FROM agt_prompt_version WHERE version_id=990102");
        jdbc.update("DELETE FROM agt_prompt_template WHERE template_id=990101");
        jdbc.update("DELETE FROM agt_eval_case WHERE case_id=990401");
        jdbc.update("DELETE FROM ms_request_dedup WHERE request_key LIKE '4001:%'");
        jdbc.update("DELETE FROM ms_outbox_event WHERE event_type='audit.record.requested.v1' " +
                "AND payload LIKE '%\"userId\":4001%'");
        CallContextHolder.set(context);
    }

    /** 清理线程上下文，避免污染同一 JVM 中的其他测试。 */
    @AfterEach
    void clearContext() {
        CallContextHolder.clear();
    }

    /** Prompt 编译、发布、实验结论和片段渲染均保持租户隔离与幂等。 */
    @Test
    void supportsPromptStudioLifecycle() {
        jdbc.update("""
                INSERT INTO agt_prompt_template(template_id,tenant_id,template_code,name,content,create_by)
                VALUES(990101,1001,'COMPAT_TEST','兼容测试','你好 {{name}}，{{missing}}',4001)
                """);
        jdbc.update("""
                INSERT INTO agt_prompt_version(version_id,tenant_id,template_id,version_no,content,state,create_by)
                VALUES(990102,1001,990101,'v1','你好 {{name}}，{{missing}}','DRAFT',4001)
                """);
        jdbc.update("""
                INSERT INTO agt_prompt_fragment(fragment_id,tenant_id,fragment_code,name,content,usage_count,create_by)
                VALUES(990103,1001,'COMPAT_FRAGMENT','兼容片段','{{role}} 回答',0,4001)
                """);
        jdbc.update("""
                INSERT INTO agt_prompt_abtest(experiment_id,tenant_id,name,app_id,variant_a,variant_b,
                    variant_a_score,variant_b_score,state,create_by)
                VALUES(990104,1001,'兼容实验',8001,9301,9302,0.91,0.82,'RUNNING',4001)
                """);

        Map<String, Object> compiled = prompts.compile(context, 990101L, null,
                Map.of("name", "学员"), null);
        assertEquals("你好 学员，{{missing}}", compiled.get("content"));
        assertEquals(List.of("missing"), compiled.get("missingVariables"));
        assertFalse((Boolean) compiled.get("ready"));

        // H2 可能把历史模板中的双花括号保留为单花括号，两种写法都必须可编译。
        Map<String, Object> mixed = prompts.compile(context, null, null,
                Map.of("name", "学员", "other", "兼容"), "单花括号 {name}，双花括号 {{other}}");
        assertEquals("单花括号 学员，双花括号 兼容", mixed.get("content"));
        assertEquals(Set.of("name", "other"), mixed.get("variables"));
        assertTrue((Boolean) mixed.get("ready"));

        PromptController.PublishRequest publish = new PromptController.PublishRequest("兼容测试发布");
        promptController.publish(context, 990102L, publish, "prompt-publish-compat");
        promptController.publish(context, 990102L, publish, "prompt-publish-compat");
        assertEquals("PUBLISHED", jdbc.queryForObject("SELECT state FROM agt_prompt_version WHERE version_id=990102",
                String.class));
        assertEquals(1, auditCount("PROMPT_PUBLISH"));

        Map<String, Object> concluded = promptController.conclude(context, 990104L, "prompt-conclude-compat").data();
        assertEquals("A", concluded.get("winner"));
        assertEquals("ENDED", jdbc.queryForObject("SELECT state FROM agt_prompt_abtest WHERE experiment_id=990104",
                String.class));

        PromptController.RenderRequest render = new PromptController.RenderRequest(Map.<String, Object>of("role", "安全员"));
        Map<String, Object> rendered = promptController.render(context, 990103L, render, "prompt-render-compat").data();
        assertEquals("安全员 回答", rendered.get("content"));
        promptController.render(context, 990103L, render, "prompt-render-compat");
        assertEquals(1, jdbc.queryForObject("SELECT usage_count FROM agt_prompt_fragment WHERE fragment_id=990103",
                Integer.class));

        CallContext other = new CallContext(4002, 1002, "other", "Other", List.of("USER"),
                List.of("prompt:manage"), "core-other", "en", null);
        ApiException missing = assertThrows(ApiException.class,
                () -> prompts.compile(other, 990101L, null, Map.of(), null));
        assertEquals(404, missing.getCode());
    }

    /** 应用发布生成完整快照，回滚只恢复白名单业务列且不修改归属字段。 */
    @Test
    void publishesAndRollsBackApplicationSnapshotsSafely() throws Exception {
        jdbc.update("""
                INSERT INTO agt_app(app_id,tenant_id,app_code,app_name,app_type,status,published_version,
                    create_time,update_time,create_by,del_flag)
                VALUES(990301,1001,'COMPAT_APP','兼容应用','ASSISTANT',0,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4001,0)
                """);
        Map<String, Object> published = releases.publish(context, 990301L, "首次发布");
        assertEquals(1, ((Number) published.get("published_version")).intValue());
        long versionId = jdbc.queryForObject("SELECT MAX(version_id) FROM agt_app_version WHERE app_id=990301",
                Long.class);

        // 即使存储快照被加入归属和删除字段，回滚也不能修改它们。
        String snapshot = jdbc.queryForObject("SELECT snapshot FROM agt_app_version WHERE version_id=?",
                String.class, versionId);
        ObjectNode tampered = (ObjectNode) mapper.readTree(snapshot);
        tampered.put("tenant_id", 1002);
        tampered.put("del_flag", 1);
        jdbc.update("UPDATE agt_app_version SET snapshot=? WHERE version_id=?", tampered.toString(), versionId);
        jdbc.update("UPDATE agt_app SET app_name='已修改',status=0 WHERE app_id=990301");

        Map<String, Object> rolledBack = releases.rollback(context, 990301L, versionId);
        assertEquals("兼容应用", rolledBack.get("app_name"));
        assertEquals(1001L, ((Number) rolledBack.get("tenant_id")).longValue());
        assertEquals(0, ((Number) rolledBack.get("del_flag")).intValue());
        assertEquals(1, ((Number) rolledBack.get("published_version")).intValue());
        assertEquals(1, auditCount("APP_PUBLISH"));
        assertEquals(1, auditCount("APP_ROLLBACK"));

        CallContext other = new CallContext(4002, 1002, "other", "Other", List.of("USER"),
                List.of("agent:app:publish"), "core-other", "en", null);
        ApiException missing = assertThrows(ApiException.class,
                () -> releases.rollback(other, 990301L, versionId));
        assertEquals(404, missing.getCode());
    }

    /** 异步评测执行真实运行时契约、保存结果和人工标签，并拒绝跨租户读取。 */
    @Test
    void runsEvaluationAndLabelsResultsIdempotently() {
        jdbc.update("""
                INSERT INTO agt_eval_case(case_id,tenant_id,dataset_name,question,expected_answer,expected_tools,create_by)
                VALUES(990401,1001,'兼容回归集','确认断电了吗？','确认断电并验电。','[]',4001)
                """);
        AgentRuntimeService.RunResult answer = new AgentRuntimeService.RunResult(990499L, null, "SUCCESS",
                "确认断电并验电。", List.of(), List.of(), 10, 5, "demo", 12, "eval-trace");
        when(runtime.execute(any(CallContext.class), any(AgentRuntimeService.RunRequest.class), anyString(), isNull()))
                .thenReturn(answer);

        EvaluationService.StartRequest request = new EvaluationService.StartRequest("兼容评测", 8001L,
                List.of(990401L), null, null, "demo", 17001L);
        Map<String, Object> started = evaluationController.start(context, request, "evaluation-start-compat").data();
        long evalRunId = ((Number) started.get("eval_run_id")).longValue();
        // 创建接口先返回 CREATED；事务提交后同步执行器完成评测，再通过详情接口验证终态。
        Map<String, Object> finished = evaluationController.detail(context, evalRunId).data();
        assertEquals("SUCCESS", finished.get("state"));
        assertEquals(1, ((Number) finished.get("done_cases")).intValue());
        assertTrue(((Number) finished.get("avg_score")).doubleValue() >= 0.99D);
        assertTrue((Boolean) ((Map<?, ?>) finished.get("baselineComparison")).get("available"));

        evaluationController.start(context, request, "evaluation-start-compat");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agt_eval_run WHERE eval_run_id=?",
                Long.class, evalRunId));
        long resultId = jdbc.queryForObject("SELECT result_id FROM agt_eval_result WHERE eval_run_id=?",
                Long.class, evalRunId);
        EvaluationController.LabelRequest label = new EvaluationController.LabelRequest("PASS", "人工复核通过");
        evaluationController.label(context, resultId, label, "evaluation-label-compat");
        evaluationController.label(context, resultId, label, "evaluation-label-compat");
        assertEquals("PASS", jdbc.queryForObject("SELECT human_label FROM agt_eval_result WHERE result_id=?",
                String.class, resultId));
        assertEquals(1, auditCount("EVAL_LABEL"));

        CallContext other = new CallContext(4002, 1002, "other", "Other", List.of("USER"),
                List.of("eval:view"), "core-other", "en", null);
        ApiException missing = assertThrows(ApiException.class,
                () -> evaluationController.detail(other, evalRunId).data());
        assertEquals(404, missing.getCode());
    }

    /** 幂等运行句柄经过安全 Long JSON 往返后，所有 Snowflake ID 仍精确恢复。 */
    @Test
    void restoresUnsafeRunIdsFromIdempotentJson() throws Exception {
        long runId = 5_811_349_164_979_012_829L;
        long sessionId = 5_811_349_164_979_012_830L;
        long appId = 5_811_349_164_979_012_831L;
        AgentRuntimeService.PreparedRun original = new AgentRuntimeService.PreparedRun(runId, sessionId, appId,
                "幂等 ID 回归", false, "core-safe-long", 1_700_000_000_000L);

        String json = mapper.writeValueAsString(original.toMap());
        Map<String, Object> restored = mapper.readValue(json, Map.class);
        AgentRuntimeService.PreparedRun recovered = AgentRuntimeService.PreparedRun.fromMap(restored);

        assertEquals(runId, recovered.runId());
        assertEquals(sessionId, recovered.sessionId());
        assertEquals(appId, recovered.appId());
        assertEquals(original.question(), recovered.question());
        assertEquals(original.startedAt(), recovered.startedAt());
    }

    /** 统计当前测试用户产生的指定审计 Outbox 事件。 */
    private long auditCount(String action) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM ms_outbox_event WHERE event_type='audit.record.requested.v1' " +
                "AND payload LIKE ? AND payload LIKE ?", Long.class, "%\"userId\":4001%", "%\"" + action + "\"%");
        return count == null ? 0L : count;
    }

    /** 测试配置直接执行评测任务，并隔离所有跨域 HTTP 依赖。 */
    @TestConfiguration
    static class TestConfig {
        /** 模拟 Agent 运行时，评测测试只验证本域编排和评分。 */
        @Bean
        @Primary
        AgentRuntimeService mockRuntime() {
            return mock(AgentRuntimeService.class);
        }

        /** 在当前线程执行后台任务，使事务提交后的评测结果可确定性断言。 */
        @Bean(name = "agentExecutor")
        @Primary
        ExecutorService directExecutor() {
            return new AbstractExecutorService() {
                /** 同步执行任务。 */
                @Override
                public void execute(Runnable command) {
                    command.run();
                }

                /** 直接执行器无需单独关闭。 */
                @Override
                public void shutdown() {
                }

                /** 直接执行器没有排队任务。 */
                @Override
                public List<Runnable> shutdownNow() {
                    return List.of();
                }

                /** 直接执行器始终可用。 */
                @Override
                public boolean isShutdown() {
                    return false;
                }

                /** 直接执行器没有终止过程。 */
                @Override
                public boolean isTerminated() {
                    return false;
                }

                /** 满足ExecutorService契约并立即返回。 */
                @Override
                public boolean awaitTermination(long timeout, TimeUnit unit) {
                    return true;
                }
            };
        }
    }
}
