package com.railway.agent.scheduler;

import com.railway.agent.common.InternalServiceClient;
import com.railway.agent.common.event.IdempotentEventProcessor;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.scheduler.service.SchedulerService;
import com.railway.agent.scheduler.vo.SchedulerRunVO;
import com.railway.agent.scheduler.vo.WebhookDeliveryVO;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 调度领域集成测试；验证本地事务、Outbox、Inbox 与 Webhook 安全投递。 */
@SpringBootTest(classes = {JobSchedulerApplication.class, SchedulerServiceTest.MockConfiguration.class},
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.application.name=enterprise-agent-scheduler-test",
                "spring.profiles.active=demo",
                "app.scheduler.enabled=false",
                "app.scheduler.allow-private-webhooks=true",
                "app.service.peer-urls="
        })
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SchedulerServiceTest {
    /** 被测调度服务。 */
    @Autowired
    private SchedulerService scheduler;
    /** 用于构造任务和核对持久化结果的 JDBC 模板。 */
    @Autowired
    private JdbcTemplate jdbc;
    /** 用于验证事件重复投递幂等性的处理器。 */
    @Autowired
    private IdempotentEventProcessor eventProcessor;
    /** 用于读取 Outbox 事件载荷的 JSON 工具。 */
    @Autowired
    private ObjectMapper mapper;
    /** 模拟 RAG 内部只读客户端，避免工作流测试启动外部 Java 进程。 */
    @Autowired
    private InternalServiceClient internal;
    /** 当前测试用户的完整调用上下文。 */
    private final CallContext context = new CallContext(4001, 1001, "tester", "Tester", List.of("USER"),
            List.of("dashboard:view", "report:view", "usage:view", "integration:manage",
                    "lifecycle:manage", "kb:manage"),
            "scheduler-test", "zh-CN", null);

    /** 每个用例前清理调度测试事实并恢复上下文。 */
    @BeforeEach
    void reset() {
        // 先清理投递和指标，再清理任务、策略执行证据与幂等记录。
        jdbc.update("DELETE FROM ms_webhook_delivery WHERE webhook_id=990001");
        jdbc.update("DELETE FROM ms_dashboard_metric WHERE tenant_id=1001 AND dimension_key='scheduler-test'");
        jdbc.update("DELETE FROM ms_dashboard_metric WHERE dimension_key IN ('8001','8002','999999')");
        jdbc.update("DELETE FROM kb_archive_log WHERE resource_id=990001");
        jdbc.update("DELETE FROM agt_workflow_task WHERE task_id IN (990001,990002,5811349164979012829) OR (create_by=4001 AND task_type='DOCUMENT_BATCH')");
        jdbc.update("DELETE FROM ms_workflow_retry WHERE task_id IN (990001,5811349164979012829) OR task_id NOT IN (SELECT task_id FROM agt_workflow_task)");
        jdbc.update("DELETE FROM sys_webhook WHERE webhook_id=990001");
        jdbc.update("DELETE FROM ms_request_dedup WHERE request_key LIKE '4001:%'");
        jdbc.update("DELETE FROM ms_outbox_event WHERE aggregate_id IN ('990001','5811349164979012829','scheduler-test')");
        jdbc.update("DELETE FROM ms_inbox_event WHERE event_id IN " +
                "('scheduler-event-1','paused-document-receipt-1','paused-document-receipt-2','unsafe-document-receipt')");
        jdbc.update("DELETE FROM sys_lifecycle_policy WHERE policy_id=990001");
        // 工作流控制测试默认没有文档事实，RAG 投影返回空列表。
        org.mockito.Mockito.reset(internal);
        when(internal.get(eq("enterprise-agent-rag"), anyString(), eq(List.class))).thenReturn(List.of());
        CallContextHolder.set(context);
    }

    /** 每个用例后清除线程上下文，避免污染同一测试线程上的其他服务。 */
    @AfterEach
    void clearContext() {
        CallContextHolder.clear();
    }

    /** 失败工作流重试只更新一次并生成一条 Outbox 事件。 */
    @Test
    void retriesFailedTaskIdempotently() {
        // 构造一个已失败但尚未结束的测试任务。
        jdbc.update("""
                INSERT INTO agt_workflow_task(task_id,tenant_id,task_type,biz_ref,total_items,done_items,
                    failed_items,state,progress,operator_id,create_time,update_time,create_by,del_flag)
                VALUES(990001,1001,'DOCUMENT_BATCH','10001',2,1,1,'FAILED',50,4001,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4001,0)
                """);
        // 首次重试恢复运行并清空失败计数。
        SchedulerRunVO first = scheduler.retryTask(context, 990001L, "retry-1");
        assertEquals("SUCCESS", first.state());
        // 同一幂等键重试返回首次回执，不产生第二条事件。
        scheduler.retryTask(context, 990001L, "retry-1");
        assertEquals("RUNNING", jdbc.queryForObject("SELECT state FROM agt_workflow_task WHERE task_id=990001", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT failed_items FROM agt_workflow_task WHERE task_id=990001", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM ms_outbox_event WHERE event_type='workflow.retry.requested.v1' AND aggregate_id='990001'", Long.class));
    }

    /** 重试后的旧文档回执被拒绝，只有当前代次可以完成任务。 */
    @Test
    void rejectsStaleDocumentCompletionAfterRetry() throws Exception {
        jdbc.update("""
                INSERT INTO agt_workflow_task(task_id,tenant_id,task_type,biz_ref,total_items,done_items,
                    failed_items,state,progress,operator_id,create_time,update_time,create_by,del_flag)
                VALUES(990001,1001,'DOCUMENT_BATCH','10001',2,1,1,'FAILED',50,4001,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4001,0)
                """);
        scheduler.retryTask(context, 990001L, "retry-generation-test");
        String payload = jdbc.queryForObject("""
                SELECT payload FROM ms_outbox_event
                WHERE event_type='workflow.retry.requested.v1' AND aggregate_id='990001'
                """, String.class);
        String generation = mapper.readTree(payload).get("payload").get("retryEventId").asString();
        DomainEvent stale = new DomainEvent("stale-document-receipt", "document.task.completed.v1", "990001",
                1001, "scheduler-test", Instant.now(), Map.of("taskId", 990001L, "succeeded", 1, "failed", 0));
        assertTrue(eventProcessor.process(stale));
        assertEquals("RUNNING", jdbc.queryForObject("SELECT state FROM agt_workflow_task WHERE task_id=990001", String.class));
        assertEquals(1, jdbc.queryForObject("SELECT done_items FROM agt_workflow_task WHERE task_id=990001", Integer.class));
        DomainEvent current = new DomainEvent("current-document-receipt", "document.task.completed.v1", "990001",
                1001, "scheduler-test", Instant.now(), Map.of("taskId", 990001L, "succeeded", 1, "failed", 0,
                "retryEventId", generation));
        assertTrue(eventProcessor.process(current));
        assertEquals("SUCCESS", jdbc.queryForObject("SELECT state FROM agt_workflow_task WHERE task_id=990001", String.class));
        assertEquals(2, jdbc.queryForObject("SELECT done_items FROM agt_workflow_task WHERE task_id=990001", Integer.class));
    }

    /** unsafe taskId 经 Outbox JSON 往返后仍能精确匹配任务，且重复回执不会重复计数。 */
    @Test
    void completesUnsafeTaskFromSerializedDocumentReceipt() throws Exception {
        long taskId = 5_811_349_164_979_012_829L;
        jdbc.update("""
                INSERT INTO agt_workflow_task(task_id,tenant_id,task_type,biz_ref,total_items,done_items,
                    failed_items,state,progress,operator_id,start_time,create_time,update_time,create_by,del_flag)
                VALUES(?,1001,'DOCUMENT_BATCH','10001',1,0,0,'RUNNING',0,4001,
                    CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4001,0)
                """, taskId);
        DomainEvent receipt = new DomainEvent("unsafe-document-receipt", "document.task.completed.v1",
                Long.toString(taskId), 1001, "scheduler-test", Instant.now(),
                Map.of("taskId", taskId, "succeeded", 1, "failed", 0));

        // 使用生产 ObjectMapper 模拟 Outbox 持久化前后的真实类型变化。
        DomainEvent restored = mapper.readValue(mapper.writeValueAsString(receipt), DomainEvent.class);
        assertTrue(restored.payload().get("taskId") instanceof String);
        assertEquals(Long.toString(taskId), restored.payload().get("taskId"));
        assertTrue(eventProcessor.process(restored));
        assertFalse(eventProcessor.process(restored));

        assertEquals("SUCCESS", jdbc.queryForObject("SELECT state FROM agt_workflow_task WHERE task_id=?",
                String.class, taskId));
        assertEquals(1, jdbc.queryForObject("SELECT done_items FROM agt_workflow_task WHERE task_id=?",
                Integer.class, taskId));
        assertEquals(0, jdbc.queryForObject("SELECT failed_items FROM agt_workflow_task WHERE task_id=?",
                Integer.class, taskId));
        assertNotNull(jdbc.queryForObject("SELECT end_time FROM agt_workflow_task WHERE task_id=?",
                LocalDateTime.class, taskId));
    }

    /** RAG 写入失败后的补偿取消是幂等的，且不会覆盖已有处理进度。 */
    @Test
    void cancelsOnlyEmptyDocumentBatch() {
        Map<String, Object> created = scheduler.createDocumentBatch(context, 10001L, 1, "document-cancel-test");
        long taskId = ((Number) created.get("taskId")).longValue();
        assertTrue(scheduler.cancelDocumentBatch(context, taskId));
        assertFalse(scheduler.cancelDocumentBatch(context, taskId));
        assertEquals("CANCELLED", jdbc.queryForObject("SELECT state FROM agt_workflow_task WHERE task_id=?", String.class, taskId));
        jdbc.update("UPDATE agt_workflow_task SET state='RUNNING',end_time=NULL,done_items=1 WHERE task_id=?", taskId);
        assertFalse(scheduler.cancelDocumentBatch(context, taskId));
        assertEquals("RUNNING", jdbc.queryForObject("SELECT state FROM agt_workflow_task WHERE task_id=?", String.class, taskId));
    }

    /** 任务控制接口保持幂等，并依次发布暂停、恢复和取消事件。 */
    @Test
    void controlsWorkflowIdempotently() {
        Map<String, Object> created = scheduler.createDocumentBatch(context, 10001L, 2, "workflow-controls");
        long taskId = ((Number) created.get("taskId")).longValue();
        assertEquals(taskId, ((Number) scheduler.task(context, taskId).get("task_id")).longValue());

        scheduler.pauseTask(context, taskId, "pause-control-1");
        scheduler.pauseTask(context, taskId, "pause-control-1");
        assertEquals("PAUSED", jdbc.queryForObject("SELECT state FROM agt_workflow_task WHERE task_id=?",
                String.class, taskId));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM ms_outbox_event WHERE event_type='workflow.paused.v1' " +
                "AND aggregate_id=?", Long.class, String.valueOf(taskId)));

        scheduler.resumeTask(context, taskId, "resume-control-1");
        scheduler.resumeTask(context, taskId, "resume-control-1");
        assertEquals("RUNNING", jdbc.queryForObject("SELECT state FROM agt_workflow_task WHERE task_id=?",
                String.class, taskId));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM ms_outbox_event WHERE event_type='workflow.resume.requested.v1' " +
                "AND aggregate_id=?", Long.class, String.valueOf(taskId)));

        scheduler.cancelTask(context, taskId, "cancel-control-1");
        scheduler.cancelTask(context, taskId, "cancel-control-1");
        assertEquals("CANCELLED", jdbc.queryForObject("SELECT state FROM agt_workflow_task WHERE task_id=?",
                String.class, taskId));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM ms_outbox_event WHERE event_type='workflow.cancel.requested.v1' " +
                "AND aggregate_id=?", Long.class, String.valueOf(taskId)));
    }

    /** 文档批次详情聚合 RAG 投影，传播调用身份并过滤所有非白名单字段。 */
    @Test
    void aggregatesDocumentProjectionWithoutSensitiveFields() {
        Map<String, Object> created = scheduler.createDocumentBatch(context, 10001L, 1, "workflow-documents");
        long taskId = ((Number) created.get("taskId")).longValue();
        String path = "/internal/rag/workflows/" + taskId + "/documents";
        CallContext previous = new CallContext(4999, 1999, "previous", "Previous", List.of("USER"),
                List.of("report:view"), "previous-trace", "en", null);
        CallContextHolder.set(previous);
        when(internal.get("enterprise-agent-rag", path, List.class)).thenAnswer(invocation -> {
            // 内部客户端必须使用本次请求身份，而不是线程上遗留的其他租户身份。
            assertEquals(context, CallContextHolder.current());
            // parse_msg 为 null 时会被 RAG 的 non_null 序列化省略，调度侧必须兼容。
            return List.of(Map.of("doc_id", 880001L, "file_name", "安全规程.txt", "file_type", "txt",
                    "parse_status", "READY", "chunk_count", 3,
                    "create_time", "2026-11-26T10:00:00", "update_time", "2026-11-26T10:01:00",
                    "minio_path", "1001/10001/private-object-key"));
        });

        Map<String, Object> detail = scheduler.task(context, taskId);

        assertEquals(previous, CallContextHolder.current());
        List<?> documents = (List<?>) detail.get("documents");
        assertEquals(1, documents.size());
        Map<?, ?> document = (Map<?, ?>) documents.get(0);
        assertEquals(Set.of("doc_id", "file_name", "file_type", "parse_status", "parse_msg",
                "chunk_count", "create_time", "update_time"), document.keySet());
        assertEquals("安全规程.txt", document.get("file_name"));
        assertEquals("READY", document.get("parse_status"));
        assertTrue(document.containsKey("parse_msg"));
        assertEquals(null, document.get("parse_msg"));
        assertFalse(document.containsKey("minio_path"));
        verify(internal).get("enterprise-agent-rag", path, List.class);
    }

    /** 非文档批次保持 documents 空列表，不产生无意义的跨域请求。 */
    @Test
    void doesNotQueryRagForNonDocumentWorkflow() {
        Map<String, Object> created = scheduler.createDocumentBatch(context, 10001L, 1, "workflow-non-document");
        long taskId = ((Number) created.get("taskId")).longValue();
        jdbc.update("UPDATE agt_workflow_task SET task_type='AUDIT_ARCHIVE' WHERE task_id=?", taskId);

        Map<String, Object> detail = scheduler.task(context, taskId);

        assertEquals(List.of(), detail.get("documents"));
        verify(internal, never()).get(eq("enterprise-agent-rag"), anyString(), eq(List.class));
    }

    /** RAG 不可用时返回受控 503，不把缺失投影伪装成空文档列表。 */
    @Test
    void returnsControlledErrorWhenRagProjectionIsUnavailable() {
        Map<String, Object> created = scheduler.createDocumentBatch(context, 10001L, 1, "workflow-rag-down");
        long taskId = ((Number) created.get("taskId")).longValue();
        when(internal.get(eq("enterprise-agent-rag"), anyString(), eq(List.class)))
                .thenThrow(new ApiException(503, "RAG unavailable", "INTERNAL_ERROR", "DEPENDENCY_UNAVAILABLE"));

        ApiException error = assertThrows(ApiException.class, () -> scheduler.task(context, taskId));

        assertEquals(503, error.getCode());
        assertEquals("DEPENDENCY_UNAVAILABLE", error.getErrorCode());
    }

    /** 空响应或非法文档行均返回受控 503，避免不完整详情进入前端。 */
    @Test
    void rejectsInvalidRagProjectionShapes() {
        Map<String, Object> created = scheduler.createDocumentBatch(context, 10001L, 1, "workflow-rag-shape");
        long taskId = ((Number) created.get("taskId")).longValue();
        when(internal.get(eq("enterprise-agent-rag"), anyString(), eq(List.class)))
                .thenReturn(null, List.of(Map.of("doc_id", 880002L)));

        ApiException missing = assertThrows(ApiException.class, () -> scheduler.task(context, taskId));
        ApiException malformed = assertThrows(ApiException.class, () -> scheduler.task(context, taskId));

        assertEquals(503, missing.getCode());
        assertEquals(503, malformed.getCode());
        assertEquals("DEPENDENCY_UNAVAILABLE", malformed.getErrorCode());
    }

    /** 暂停期间已开始的文档可以完成，但全部完成前任务始终保持 PAUSED。 */
    @Test
    void acceptsPausedDocumentReceiptsUntilBatchCompletes() {
        Map<String, Object> created = scheduler.createDocumentBatch(context, 10001L, 2, "paused-receipts");
        long taskId = ((Number) created.get("taskId")).longValue();
        scheduler.pauseTask(context, taskId, "pause-receipts");
        DomainEvent first = new DomainEvent("paused-document-receipt-1", "document.task.completed.v1",
                String.valueOf(taskId), 1001, "scheduler-test", Instant.now(),
                Map.of("taskId", taskId, "succeeded", 1, "failed", 0));
        assertTrue(eventProcessor.process(first));
        assertEquals("PAUSED", jdbc.queryForObject("SELECT state FROM agt_workflow_task WHERE task_id=?",
                String.class, taskId));
        assertEquals(1, jdbc.queryForObject("SELECT done_items FROM agt_workflow_task WHERE task_id=?",
                Integer.class, taskId));
        assertTrue(jdbc.queryForObject("SELECT end_time FROM agt_workflow_task WHERE task_id=?",
                LocalDateTime.class, taskId) == null);

        DomainEvent second = new DomainEvent("paused-document-receipt-2", "document.task.completed.v1",
                String.valueOf(taskId), 1001, "scheduler-test", Instant.now(),
                Map.of("taskId", taskId, "succeeded", 1, "failed", 0));
        assertTrue(eventProcessor.process(second));
        assertEquals("SUCCESS", jdbc.queryForObject("SELECT state FROM agt_workflow_task WHERE task_id=?",
                String.class, taskId));
        assertEquals(2, jdbc.queryForObject("SELECT done_items FROM agt_workflow_task WHERE task_id=?",
                Integer.class, taskId));
        assertNotNull(jdbc.queryForObject("SELECT end_time FROM agt_workflow_task WHERE task_id=?",
                LocalDateTime.class, taskId));
    }

    /** 跨租户任务查询和控制统一返回 404，不泄露资源是否存在。 */
    @Test
    void hidesWorkflowTasksFromOtherTenants() {
        Map<String, Object> created = scheduler.createDocumentBatch(context, 10001L, 1, "cross-tenant-control");
        long taskId = ((Number) created.get("taskId")).longValue();
        CallContext other = new CallContext(4002, 1002, "other", "Other", List.of("USER"),
                List.of("kb:manage"), "scheduler-other", "en", null);
        CallContextHolder.set(other);
        ApiException missing = assertThrows(ApiException.class, () -> scheduler.task(other, taskId));
        assertEquals(404, missing.getCode());
        ApiException denied = assertThrows(ApiException.class,
                () -> scheduler.pauseTask(other, taskId, "cross-tenant-pause"));
        assertEquals(404, denied.getCode());
        // 任务不存在时必须在本地终止，不能向 RAG 泄露跨租户 taskId。
        verify(internal, never()).get(eq("enterprise-agent-rag"), anyString(), eq(List.class));
        CallContextHolder.set(context);
    }

    /** 手动生命周期策略只发布一次请求，并写入策略级归档证据。 */
    @Test
    void runsLifecyclePolicyWithOutbox() {
        // 使用测试策略，避免修改演示策略的历史统计。
        jdbc.update("""
                INSERT INTO sys_lifecycle_policy(policy_id,tenant_id,resource_type,retention_days,archive_after_days,
                    action,status,affected_count,create_time,update_time,create_by,del_flag)
                VALUES(990001,1001,'SESSION',90,60,'ARCHIVE',1,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4001,0)
                """);
        scheduler.runPolicy(context, 990001L, "policy-1");
        scheduler.runPolicy(context, 990001L, "policy-1");
        assertNotNull(jdbc.queryForObject("SELECT last_run_time FROM sys_lifecycle_policy WHERE policy_id=990001", LocalDateTime.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM ms_outbox_event WHERE event_type='lifecycle.action.requested.v1' AND aggregate_id='990001'", Long.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM kb_archive_log WHERE resource_id=990001", Long.class));
    }

    /** 同一运行事件重复到达时只累加一次看板指标。 */
    @Test
    void projectsRunEventExactlyOnce() {
        // 构造带应用维度的成功运行事件。
        DomainEvent event = new DomainEvent("scheduler-event-1", "agent.run.completed.v1", "run-1", 1001,
                "scheduler-trace", Instant.now(), Map.of("appId", "scheduler-test", "state", "SUCCESS"));
        assertTrue(eventProcessor.process(event));
        assertEquals(false, eventProcessor.process(event));
        Map<String, Object> metric = jdbc.queryForMap("SELECT * FROM ms_dashboard_metric WHERE tenant_id=1001 AND metric_type='AGENT_RUN' AND dimension_key='scheduler-test'");
        assertEquals(1L, ((Number) metric.get("run_count")).longValue());
        assertEquals(1L, ((Number) metric.get("success_count")).longValue());
    }

    /** 兼容看板返回完整前端契约，并隔离其他租户、旧日期和非应用维度。 */
    @Test
    void returnsCompatibleDashboardWithTenantScopedMetrics() {
        LocalDate today = LocalDate.now();
        stubDashboardSummaries();
        when(internal.get("enterprise-agent-core", "/internal/resources/apps/first?field=app_id&value=8001", Map.class))
                .thenAnswer(invocation -> {
                    // 应用名称查询同样必须携带本次请求身份。
                    assertEquals(context, CallContextHolder.current());
                    return Map.of("app_id", 8001L, "app_name", "安全实训 Agent");
                });
        when(internal.get("enterprise-agent-core", "/internal/resources/apps/first?field=app_id&value=8002", Map.class))
                .thenThrow(new ApiException(404, "Application was deleted"));
        insertMetric(880001L, 1001L, today, "AGENT_RUN", "8001", 3, 0, 0);
        insertMetric(880002L, 1001L, today, "TOKEN_USAGE", "8001", 0, 100, 0.5);
        insertMetric(880003L, 1001L, today.minusDays(1), "AGENT_RUN", "8002", 1, 0, 0);
        insertMetric(880004L, 1001L, today.minusDays(1), "TOKEN_USAGE", "8002", 0, 50, 0.25);
        // 旧运行只进入全量排行，不能进入最近七日趋势。
        insertMetric(880005L, 1001L, today.minusDays(7), "AGENT_RUN", "8001", 50, 0, 0);
        // 其他租户和数字形式的非应用维度都不能进入当前租户排行。
        insertMetric(880006L, 1002L, today, "AGENT_RUN", "999999", 99, 0, 0);
        insertMetric(880007L, 1001L, today, "APPROVAL", "999999", 999, 0, 0);
        // 演示库可能已有运行任务，告警断言使用插入前的基线增量。
        long baselineRunningTasks = jdbc.queryForObject("""
                SELECT COUNT(*) FROM agt_workflow_task
                WHERE tenant_id=1001 AND state='RUNNING' AND del_flag=0
                """, Long.class);
        jdbc.update("""
                INSERT INTO agt_workflow_task(task_id,tenant_id,task_type,biz_ref,total_items,done_items,
                    failed_items,state,progress,operator_id,start_time,create_time,update_time,create_by,del_flag)
                VALUES(990002,1001,'AUDIT_ARCHIVE','dashboard-test',1,0,0,'RUNNING',0,4001,
                    CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4001,0)
                """);
        CallContext previous = new CallContext(4999, 1999, "previous", "Previous", List.of("USER"),
                List.of("dashboard:view"), "previous-trace", "en", null);
        CallContextHolder.set(previous);

        Map<String, Object> dashboard = scheduler.compatibleDashboard(context);

        // 成功路径也必须恢复线程池复用前的原上下文。
        assertEquals(previous, CallContextHolder.current());
        assertEquals(Set.of("stats", "trend", "ranking", "alerts", "quota", "systemHealth"), dashboard.keySet());
        Map<?, ?> stats = (Map<?, ?>) dashboard.get("stats");
        assertEquals(3L, ((Number) stats.get("publishedApps")).longValue());
        assertEquals(8L, ((Number) stats.get("sessions")).longValue());
        assertEquals(10L, ((Number) stats.get("runs")).longValue());
        assertEquals(70.0, ((Number) stats.get("successRate")).doubleValue());
        assertEquals(1500L, ((Number) stats.get("tokens")).longValue());
        assertEquals(1.25, ((Number) stats.get("cost")).doubleValue());
        assertEquals(5L, ((Number) stats.get("activeUsers")).longValue());
        assertEquals(2L, ((Number) stats.get("pendingApprovals")).longValue());
        assertEquals(4L, ((Number) stats.get("riskHits")).longValue());

        List<?> trend = (List<?>) dashboard.get("trend");
        assertEquals(7, trend.size());
        Map<?, ?> first = (Map<?, ?>) trend.get(0);
        Map<?, ?> yesterday = (Map<?, ?>) trend.get(5);
        Map<?, ?> current = (Map<?, ?>) trend.get(6);
        assertEquals(today.minusDays(6).toString(), first.get("date"));
        assertEquals(0L, ((Number) first.get("tokens")).longValue());
        assertEquals(0L, ((Number) first.get("runs")).longValue());
        assertEquals(50L, ((Number) yesterday.get("tokens")).longValue());
        assertEquals(1L, ((Number) yesterday.get("runs")).longValue());
        assertEquals(100L, ((Number) current.get("tokens")).longValue());
        assertEquals(3L, ((Number) current.get("runs")).longValue());

        List<?> ranking = (List<?>) dashboard.get("ranking");
        assertEquals(2, ranking.size());
        Map<?, ?> top = (Map<?, ?>) ranking.get(0);
        Map<?, ?> second = (Map<?, ?>) ranking.get(1);
        assertEquals(8001L, ((Number) top.get("app_id")).longValue());
        assertEquals("安全实训 Agent", top.get("app_name"));
        assertEquals(53L, ((Number) top.get("runs")).longValue());
        assertEquals(100L, ((Number) top.get("tokens")).longValue());
        assertEquals(8002L, ((Number) second.get("app_id")).longValue());
        assertEquals("应用 #8002", second.get("app_name"));
        assertEquals(1L, ((Number) second.get("runs")).longValue());

        List<?> alerts = (List<?>) dashboard.get("alerts");
        assertEquals(List.of("approval", "risk", "task"), alerts.stream()
                .map(alert -> ((Map<?, ?>) alert).get("type")).toList());
        assertEquals(List.of("2", "4", Long.toString(baselineRunningTasks + 1)), alerts.stream()
                .map(alert -> ((Map<?, ?>) alert).get("metric_value")).toList());
        Map<?, ?> quota = (Map<?, ?>) dashboard.get("quota");
        assertEquals(100000L, ((Number) quota.get("monthly_token_limit")).longValue());
        assertEquals(1500L, ((Number) quota.get("used_tokens")).longValue());
        assertEquals(20L, ((Number) quota.get("qps_limit")).longValue());
        assertEquals(10L, ((Number) quota.get("concurrent_run_limit")).longValue());
        assertEquals("DEGRADED", ((Map<?, ?>) dashboard.get("systemHealth")).get("rag"));
    }

    /** 历史应用已删除时返回稳定标签，不让单条名称查询阻断整个看板。 */
    @Test
    void usesStableFallbackWhenRankedApplicationWasDeleted() {
        stubDashboardSummaries();
        when(internal.get("enterprise-agent-core", "/internal/resources/apps/first?field=app_id&value=8002", Map.class))
                .thenReturn(Map.of());
        insertMetric(880008L, 1001L, LocalDate.now(), "AGENT_RUN", "8002", 1, 0, 0);

        Map<String, Object> dashboard = scheduler.compatibleDashboard(context);

        List<?> ranking = (List<?>) dashboard.get("ranking");
        assertEquals(1, ranking.size());
        assertEquals("应用 #8002", ((Map<?, ?>) ranking.get(0)).get("app_name"));
    }

    /** 没有运行记录时成功率保持单体口径的 100%。 */
    @Test
    void reportsFullSuccessRateWhenTenantHasNoRuns() {
        stubDashboardSummaries();
        when(internal.get("enterprise-agent-core", "/internal/resources/runs/summary", Map.class)).thenReturn(summary(0));
        when(internal.get("enterprise-agent-core", "/internal/resources/runs/summary?field=state&value=SUCCESS", Map.class))
                .thenReturn(summary(0));

        Map<String, Object> dashboard = scheduler.compatibleDashboard(context);

        assertEquals(100.0, ((Number) ((Map<?, ?>) dashboard.get("stats")).get("successRate")).doubleValue());
    }

    /** 缺少看板权限时必须在本地拒绝，不能触发任何跨域调用。 */
    @Test
    void rejectsDashboardWithoutDedicatedPermission() {
        CallContext denied = new CallContext(4002, 1001, "denied", "Denied", List.of("USER"),
                List.of("report:view"), "dashboard-denied", "zh-CN", null);
        CallContext previous = new CallContext(4999, 1999, "previous", "Previous", List.of("USER"),
                List.of(), "previous-trace", "en", null);
        CallContextHolder.set(previous);

        ApiException error = assertThrows(ApiException.class, () -> scheduler.compatibleDashboard(denied));

        assertEquals(403, error.getCode());
        assertEquals(previous, CallContextHolder.current());
        verify(internal, never()).get(anyString(), anyString(), eq(Map.class));
    }

    /** 核心摘要依赖不可用时返回受控 503，并恢复原线程上下文。 */
    @Test
    void returnsControlledErrorWhenDashboardDependencyIsUnavailable() {
        stubDashboardSummaries();
        when(internal.get("enterprise-agent-core", "/internal/resources/apps/summary?field=status&value=1", Map.class))
                .thenThrow(new ApiException(503, "Agent Core unavailable"));
        CallContext previous = new CallContext(4999, 1999, "previous", "Previous", List.of("USER"),
                List.of(), "previous-trace", "en", null);
        CallContextHolder.set(previous);

        ApiException error = assertThrows(ApiException.class, () -> scheduler.compatibleDashboard(context));

        assertEquals(503, error.getCode());
        assertEquals("DEPENDENCY_UNAVAILABLE", error.getErrorCode());
        assertEquals(previous, CallContextHolder.current());
    }

    /** 下游缺少合计字段时返回受控 503，不能把契约损坏伪装成零 Token。 */
    @Test
    void rejectsMalformedDashboardSummaryShape() {
        stubDashboardSummaries();
        when(internal.get("enterprise-agent-llm",
                "/internal/resources/token-usage/summary?sums=prompt_tokens,completion_tokens,cost_amount", Map.class))
                .thenReturn(Map.of("count", 4L, "sums", Map.of("prompt_tokens", 1000L)));
        CallContext previous = new CallContext(4999, 1999, "previous", "Previous", List.of("USER"),
                List.of(), "previous-trace", "en", null);
        CallContextHolder.set(previous);

        ApiException error = assertThrows(ApiException.class, () -> scheduler.compatibleDashboard(context));

        assertEquals(503, error.getCode());
        assertEquals("DEPENDENCY_UNAVAILABLE", error.getErrorCode());
        assertEquals(previous, CallContextHolder.current());
    }

    /** 治理总览聚合全部领域投影，补齐应用名称并保持单体字段形状。 */
    @Test
    void returnsCompatibleGovernanceReport() {
        stubGovernanceProjections();
        CallContext previous = new CallContext(4999, 1999, "previous", "Previous", List.of("USER"),
                List.of(), "previous-trace", "en", null);
        CallContextHolder.set(previous);

        Map<String, Object> report = scheduler.governanceReport(context);

        assertEquals(previous, CallContextHolder.current());
        assertEquals(Set.of("counts", "compliance", "disasterRecovery", "usage"), report.keySet());
        Map<?, ?> counts = (Map<?, ?>) report.get("counts");
        assertEquals(2L, ((Number) counts.get("apps")).longValue());
        assertEquals(3L, ((Number) counts.get("runs")).longValue());
        assertEquals(4L, ((Number) counts.get("users")).longValue());
        assertEquals(1L, ((Number) counts.get("pendingApprovals")).longValue());
        assertEquals(5L, ((Number) counts.get("riskHits")).longValue());
        assertEquals(88.75, ((Number) counts.get("evalScore")).doubleValue());
        assertEquals(1, ((List<?>) report.get("compliance")).size());
        assertEquals(1, ((List<?>) report.get("disasterRecovery")).size());
        Map<?, ?> usage = (Map<?, ?>) report.get("usage");
        List<?> byApp = (List<?>) usage.get("byApp");
        assertEquals(5_811_349_164_979_012_829L, ((Number) ((Map<?, ?>) byApp.get(0)).get("app_id")).longValue());
        assertEquals("安全实训 Agent", ((Map<?, ?>) byApp.get(0)).get("app_name"));
        verify(internal).get("enterprise-agent-llm", "/internal/model/usage?days=30", Map.class);
    }

    /** 总览内嵌用量，因此缺少 usage:view 时必须在本地返回 403 而不是依赖 503。 */
    @Test
    void rejectsGovernanceReportWithoutUsagePermission() {
        CallContext denied = new CallContext(4002, 1001, "denied", "Denied", List.of("USER"),
                List.of("report:view"), "governance-denied", "zh-CN", null);
        CallContext previous = new CallContext(4999, 1999, "previous", "Previous", List.of("USER"),
                List.of(), "previous-trace", "en", null);
        CallContextHolder.set(previous);

        ApiException error = assertThrows(ApiException.class, () -> scheduler.governanceReport(denied));

        assertEquals(403, error.getCode());
        assertEquals(previous, CallContextHolder.current());
        verify(internal, never()).get(anyString(), anyString(), eq(Map.class));
    }

    /** 任一核心治理投影不可用时返回受控 503，并恢复线程池复用前的身份。 */
    @Test
    void returnsControlledErrorWhenGovernanceDependencyIsUnavailable() {
        stubGovernanceProjections();
        when(internal.get("enterprise-agent-llm", "/internal/model/usage?days=30", Map.class))
                .thenThrow(new ApiException(503, "Model gateway unavailable"));
        CallContext previous = new CallContext(4999, 1999, "previous", "Previous", List.of("USER"),
                List.of(), "previous-trace", "en", null);
        CallContextHolder.set(previous);

        ApiException error = assertThrows(ApiException.class, () -> scheduler.governanceReport(context));

        assertEquals(503, error.getCode());
        assertEquals("DEPENDENCY_UNAVAILABLE", error.getErrorCode());
        assertEquals(previous, CallContextHolder.current());
    }

    /** 批量生命周期只发布启用策略请求，响应明确披露异步语义且幂等重试不重复发布。 */
    @Test
    void runsEnabledLifecyclePoliciesAsynchronouslyAndIdempotently() {
        List<Map<String, Object>> baseline = jdbc.queryForList("""
                SELECT policy_id,status FROM sys_lifecycle_policy
                WHERE tenant_id=1001 AND del_flag=0 AND policy_id<>990001
                """);
        jdbc.update("UPDATE sys_lifecycle_policy SET status=0 WHERE tenant_id=1001 AND del_flag=0");
        jdbc.update("""
                INSERT INTO sys_lifecycle_policy(policy_id,tenant_id,resource_type,retention_days,archive_after_days,
                    action,status,affected_count,create_time,update_time,create_by,del_flag)
                VALUES(990001,1001,'SESSION',90,60,'ARCHIVE',1,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4001,0)
                """);
        try {
            Map<String, Object> first = scheduler.runLifecycle(context, "governance-lifecycle-1");
            Map<String, Object> retry = scheduler.runLifecycle(context, "governance-lifecycle-1");

            assertEquals(0, first.get("affected"));
            assertEquals(1, first.get("policies"));
            assertEquals("ASYNC_REQUESTED", first.get("mode"));
            assertEquals(first, retry);
            assertEquals(1, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM ms_outbox_event
                    WHERE event_type='lifecycle.action.requested.v1' AND aggregate_id='990001'
                    """, Long.class));
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM kb_archive_log WHERE resource_id=990001", Long.class));
        } finally {
            // 恢复演示策略状态，避免批量用例影响后续调度测试。
            for (Map<String, Object> policy : baseline) {
                jdbc.update("UPDATE sys_lifecycle_policy SET status=? WHERE policy_id=?",
                        ((Number) policy.get("status")).intValue(), ((Number) policy.get("policy_id")).longValue());
            }
        }
    }

    /** 同步治理 Webhook 返回真实 2xx 状态，同一幂等键重试不会再次发送。 */
    @Test
    void returnsRealWebhookSuccessStatusAndReusesIdempotentResult() throws Exception {
        // 本地接收端记录请求次数和签名材料，用于确认同步路径确实只投递一次。
        AtomicInteger requests = new AtomicInteger();
        AtomicReference<String> receivedSignature = new AtomicReference<>();
        AtomicReference<String> receivedTimestamp = new AtomicReference<>();
        AtomicReference<String> receivedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            requests.incrementAndGet();
            receivedSignature.set(exchange.getRequestHeaders().getFirst("X-Webhook-Signature"));
            receivedTimestamp.set(exchange.getRequestHeaders().getFirst("X-Webhook-Timestamp"));
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(201, -1);
            exchange.close();
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
            insertCompatibleWebhook(endpoint);

            Map<String, Object> first = scheduler.testGovernanceWebhook(context, 990001L, "webhook-compatible-success");
            Map<String, Object> retry = scheduler.testGovernanceWebhook(context, 990001L, "webhook-compatible-success");

            assertEquals(Set.of("success", "status", "webhookId"), first.keySet());
            assertEquals(true, first.get("success"));
            assertEquals(201L, first.get("status"));
            assertEquals(990001L, first.get("webhookId"));
            assertEquals(first, retry);
            assertEquals(1, requests.get());
            String expected = "sha256=" + hmac("scheduler-secret", receivedTimestamp.get(), receivedBody.get());
            assertEquals(expected, receivedSignature.get());
            assertEquals("SUCCESS", jdbc.queryForObject("""
                    SELECT state FROM ms_webhook_delivery
                    WHERE event_type='webhook.test.v1' AND webhook_id=990001
                    """, String.class));
            assertEquals(1, jdbc.queryForObject("SELECT success_count FROM sys_webhook WHERE webhook_id=990001", Integer.class));
            assertTrue(jdbc.queryForObject("""
                    SELECT response_json FROM ms_request_dedup
                    WHERE request_key='4001:webhook-compatible-test:webhook-compatible-success'
                    """, String.class).contains("\"status\":201"));
        } finally {
            // 无论断言是否成功都释放本地端口，避免测试进程残留。
            server.stop(0);
        }
    }

    /** 同步治理 Webhook 保留首次 5xx 失败状态，同一幂等键重试不重复发送或改写结果。 */
    @Test
    void returnsWebhookRetryStatusWithoutResendingIdempotentRequest() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
            insertCompatibleWebhook(endpoint);

            Map<String, Object> first = scheduler.testGovernanceWebhook(context, 990001L, "webhook-compatible-retry");
            Map<String, Object> retry = scheduler.testGovernanceWebhook(context, 990001L, "webhook-compatible-retry");

            assertEquals(false, first.get("success"));
            assertEquals(500L, first.get("status"));
            assertEquals(990001L, first.get("webhookId"));
            assertEquals(first, retry);
            assertEquals(1, requests.get());
            assertEquals("RETRY", jdbc.queryForObject("""
                    SELECT state FROM ms_webhook_delivery
                    WHERE event_type='webhook.test.v1' AND webhook_id=990001
                    """, String.class));
            assertEquals(1, jdbc.queryForObject("SELECT failed_count FROM sys_webhook WHERE webhook_id=990001", Integer.class));
            assertTrue(jdbc.queryForObject("""
                    SELECT response_json FROM ms_request_dedup
                    WHERE request_key='4001:webhook-compatible-test:webhook-compatible-retry'
                    """, String.class).contains("\"state\":\"RETRY\""));
        } finally {
            // 无论断言是否成功都释放本地端口，避免测试进程残留。
            server.stop(0);
        }
    }

    /** Webhook 使用 HMAC-SHA256 签名并持久化成功回执。 */
    @Test
    void deliversSignedWebhookAndStoresReceipt() throws Exception {
        // 本地接收端记录请求头和原始载荷，供测试复核签名。
        AtomicReference<String> receivedSignature = new AtomicReference<>();
        AtomicReference<String> receivedTimestamp = new AtomicReference<>();
        AtomicReference<String> receivedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            receivedSignature.set(exchange.getRequestHeaders().getFirst("X-Webhook-Signature"));
            receivedTimestamp.set(exchange.getRequestHeaders().getFirst("X-Webhook-Timestamp"));
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
            jdbc.update("""
                    INSERT INTO sys_webhook(webhook_id,tenant_id,name,url,events,secret,status,retry_count,
                        success_count,failed_count,create_time,update_time,create_by,del_flag)
                    VALUES(990001,1001,'调度测试 Webhook',?,'webhook.test.v1','scheduler-secret',1,3,0,0,
                        CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4001,0)
                    """, endpoint);
            // 手动测试只入队，实际网络发送由独立投递方法完成。
            WebhookDeliveryVO delivery = scheduler.testWebhook(context, 990001L, "webhook-1");
            assertNotNull(delivery.deliveryId());
            // 显式设置到期时间，避免 H2 毫秒舍入让同毫秒内的立即投递测试偶发失败。
            jdbc.update("UPDATE ms_webhook_delivery SET next_retry_time=? WHERE delivery_id=?",
                    LocalDateTime.now().minusSeconds(1), delivery.deliveryId());
            assertEquals(1, scheduler.deliverPending());
            // 签名必须等于服务端对时间戳和原始载荷的 HMAC-SHA256。
            String expected = "sha256=" + hmac("scheduler-secret", receivedTimestamp.get(), receivedBody.get());
            assertEquals(expected, receivedSignature.get());
            assertEquals("SUCCESS", jdbc.queryForObject("SELECT state FROM ms_webhook_delivery WHERE delivery_id=?", String.class, delivery.deliveryId()));
            assertEquals(1, jdbc.queryForObject("SELECT success_count FROM sys_webhook WHERE webhook_id=990001", Integer.class));
        } finally {
            // 无论断言是否成功都释放本地端口，避免测试进程残留。
            server.stop(0);
        }
    }

    /** 进程崩溃留下的过期 PROCESSING 租约可以被重新领取并成功投递。 */
    @Test
    void reclaimsExpiredWebhookLease() throws Exception {
        AtomicReference<String> receivedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
            jdbc.update("""
                    INSERT INTO sys_webhook(webhook_id,tenant_id,name,url,events,secret,status,retry_count,
                        success_count,failed_count,create_time,update_time,create_by,del_flag)
                    VALUES(990001,1001,'租约恢复测试',?,'webhook.test.v1','scheduler-secret',1,3,0,0,
                        CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4001,0)
                    """, endpoint);
            WebhookDeliveryVO delivery = scheduler.testWebhook(context, 990001L, "webhook-lease-1");
            jdbc.update("""
                    UPDATE ms_webhook_delivery SET state='PROCESSING',attempts=1,
                        lease_until=?,next_retry_time=? WHERE delivery_id=?
                    """, LocalDateTime.now().minusMinutes(1), LocalDateTime.now().minusMinutes(1), delivery.deliveryId());
            assertEquals(1, scheduler.deliverPending());
            assertTrue(receivedBody.get().contains("webhook.test.v1"));
            assertEquals("SUCCESS", jdbc.queryForObject("SELECT state FROM ms_webhook_delivery WHERE delivery_id=?",
                    String.class, delivery.deliveryId()));
        } finally {
            server.stop(0);
        }
    }

    /** 用 Mockito 替换 RAG 内部客户端，使调度集成测试完全本地化。 */
    @TestConfiguration(proxyBeanMethods = false)
    static class MockConfiguration {
        /** 提供可验证调用次数和参数的主内部客户端。 */
        @Bean
        @Primary
        InternalServiceClient mockInternalServiceClient() {
            return mock(InternalServiceClient.class);
        }
    }

    /** 为兼容看板准备各领域摘要，并在每次调用时断言当前线程身份。 */
    private void stubDashboardSummaries() {
        stubSummary("enterprise-agent-core", "/internal/resources/apps/summary?field=status&value=1", 3);
        stubSummary("enterprise-agent-core", "/internal/resources/sessions/summary", 8);
        stubSummary("enterprise-agent-core", "/internal/resources/runs/summary", 10);
        stubSummary("enterprise-agent-core", "/internal/resources/runs/summary?field=state&value=SUCCESS", 7);
        stubSummary("enterprise-agent-iam", "/internal/resources/users/summary?field=status&value=1", 5);
        stubSummary("enterprise-agent-iam", "/internal/resources/approvals/summary?field=state&value=PENDING", 2);
        stubSummary("enterprise-agent-audit", "/internal/resources/risk-hits/summary", 4);
        when(internal.get("enterprise-agent-llm",
                "/internal/resources/token-usage/summary?sums=prompt_tokens,completion_tokens,cost_amount", Map.class))
                .thenAnswer(invocation -> {
                    // Token 与成本合计必须来自模型网关，并使用当前测试租户身份。
                    assertEquals(context, CallContextHolder.current());
                    return Map.of("count", 4L, "sums", Map.of("prompt_tokens", 1000L,
                            "completion_tokens", 500L, "cost_amount", 1.25));
                });
        when(internal.get("enterprise-agent-quota", "/internal/resources/quotas/first?field=scope_level&value=TENANT", Map.class))
                .thenAnswer(invocation -> {
                    // 租户配额由配额领域提供，调度服务只投影前端需要的四个字段。
                    assertEquals(context, CallContextHolder.current());
                    return Map.of("monthly_token_limit", 100000L, "used_tokens", 1500L,
                            "qps_limit", 20L, "concurrent_run_limit", 10L);
                });
    }

    /** 为治理总览准备全部跨域只读投影，并验证每次调用都使用当前请求身份。 */
    private void stubGovernanceProjections() {
        stubSummary("enterprise-agent-core", "/internal/resources/apps/summary", 2);
        stubSummary("enterprise-agent-core", "/internal/resources/runs/summary", 3);
        stubSummary("enterprise-agent-iam", "/internal/resources/users/summary", 4);
        stubSummary("enterprise-agent-iam", "/internal/resources/approvals/summary?field=state&value=PENDING", 1);
        stubSummary("enterprise-agent-audit", "/internal/resources/risk-hits/summary", 5);
        when(internal.get("enterprise-agent-core",
                "/internal/resources/eval-results/summary?sums=final_score", Map.class))
                .thenAnswer(invocation -> {
                    // 平均分由合计除以数量计算，测试数据对应 355 / 4 = 88.75。
                    assertEquals(context, CallContextHolder.current());
                    return Map.of("count", 4L, "sums", Map.of("final_score", 355.0));
                });
        when(internal.get("enterprise-agent-audit", "/internal/audit/governance-summary", Map.class))
                .thenAnswer(invocation -> {
                    // 合规与灾备状态必须来自安全域，调度测试不直接读取其业务表。
                    assertEquals(context, CallContextHolder.current());
                    return Map.of("compliance", List.of(Map.of("status", "COMPLIANT", "count", 2L)),
                            "disasterRecovery", List.of(Map.of("status", "READY",
                                    "drill_result", "PASSED", "count", 1L)));
                });
        when(internal.get("enterprise-agent-llm", "/internal/model/usage?days=30", Map.class))
                .thenAnswer(invocation -> {
                    // 不安全 Long 以十进制字符串进入聚合层，验证治理用量不会丢失精度。
                    assertEquals(context, CallContextHolder.current());
                    return Map.of(
                            "daily", List.of(Map.of("stat_date", LocalDate.now().toString(),
                                    "prompt_tokens", 120L, "completion_tokens", 30L, "cost", 0.75)),
                            "byModel", List.of(Map.of("model_code", "compat-model",
                                    "tokens", 150L, "cost", 0.75, "runs", 2L)),
                            "byApp", List.of(Map.of("app_id", "5811349164979012829",
                                    "tokens", 150L, "cost", 0.75)));
                });
        when(internal.get("enterprise-agent-quota",
                "/internal/resources/quotas/first?field=scope_level&value=TENANT", Map.class))
                .thenAnswer(invocation -> {
                    // 租户配额只从配额域读取，保持看板和治理页口径一致。
                    assertEquals(context, CallContextHolder.current());
                    return Map.of("monthly_token_limit", 100000L, "used_tokens", 150L,
                            "qps_limit", 20L, "concurrent_run_limit", 10L);
                });
        when(internal.get("enterprise-agent-core",
                "/internal/resources/apps/first?field=app_id&value=5811349164979012829", Map.class))
                .thenAnswer(invocation -> {
                    // 应用名称由应用所属域补齐，不跨域 JOIN 模型用量表。
                    assertEquals(context, CallContextHolder.current());
                    return Map.of("app_id", 5_811_349_164_979_012_829L, "app_name", "安全实训 Agent");
                });
    }

    /** 为指定内部摘要路径设置计数，并验证调用方没有泄漏其他线程的身份。 */
    private void stubSummary(String service, String path, long count) {
        when(internal.get(service, path, Map.class)).thenAnswer(invocation -> {
            assertEquals(context, CallContextHolder.current());
            return summary(count);
        });
    }

    /** 构造符合内部资源契约的空合计摘要。 */
    private Map<String, Object> summary(long count) {
        return Map.of("count", count, "sums", Map.of());
    }

    /** 写入同步治理 Webhook 测试配置，秘密只用于服务端签名。 */
    private void insertCompatibleWebhook(String endpoint) {
        jdbc.update("""
                INSERT INTO sys_webhook(webhook_id,tenant_id,name,url,events,secret,status,retry_count,
                    success_count,failed_count,create_time,update_time,create_by,del_flag)
                VALUES(990001,1001,'治理兼容 Webhook',?,'webhook.test.v1','scheduler-secret',1,3,0,0,
                    CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4001,0)
                """, endpoint);
    }

    /** 直接写入调度投影事实，避免测试依赖事件总线的投递时序。 */
    private void insertMetric(long metricId, long tenantId, LocalDate date, String type,
                              String dimension, long runs, long tokens, double cost) {
        jdbc.update("""
                INSERT INTO ms_dashboard_metric(metric_id,tenant_id,stat_date,metric_type,dimension_key,
                    run_count,success_count,failed_count,item_count,token_count,cost_amount,update_time)
                VALUES(?,?,?,?,?,?,0,0,0,?,?,CURRENT_TIMESTAMP)
                """, metricId, tenantId, date.toString(), type, dimension, runs, tokens, cost);
    }

    /** 计算测试期望的 HMAC-SHA256 十六进制签名。 */
    private String hmac(String secret, String timestamp, String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal((timestamp + "." + payload).getBytes(StandardCharsets.UTF_8)));
    }
}
