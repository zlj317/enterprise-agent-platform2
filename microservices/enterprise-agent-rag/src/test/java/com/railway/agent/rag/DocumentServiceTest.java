package com.railway.agent.rag;

import com.railway.agent.common.InternalServiceClient;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.rag.service.DocumentService;
import com.railway.agent.rag.storage.DocumentStorageService;
import com.railway.agent.rag.storage.PreviewSignatureService;
import com.railway.agent.rag.vo.DocumentDownloadVO;
import com.railway.agent.rag.vo.DocumentUploadVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** RAG 文档领域集成测试；覆盖上传幂等、解析、重试排队和本地签名预览。 */
@SpringBootTest(classes = {RagServiceApplication.class, DocumentServiceTest.MockConfiguration.class},
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.application.name=enterprise-agent-rag-test",
                "spring.profiles.active=demo",
                "app.service.peer-urls=",
                "app.rag.local-dir=./target/rag-document-test"
        })
class DocumentServiceTest {
    /** 被测文档领域服务。 */
    @Autowired
    private DocumentService documents;
    /** 文档对象存储，用于复核内容摘要对应的真实对象。 */
    @Autowired
    private DocumentStorageService storage;
    /** 本地预览签名器。 */
    @Autowired
    private PreviewSignatureService previewSigner;
    /** 测试数据库。 */
    @Autowired
    private JdbcTemplate jdbc;
    /** 测试 JSON 工具。 */
    @Autowired
    private ObjectMapper mapper;
    /** 模拟调度服务，避免文档领域测试依赖外部 Java 进程。 */
    @Autowired
    private InternalServiceClient internal;
    /** 模拟后台执行器，使测试可同步调用解析方法。 */
    @Autowired
    private ThreadPoolTaskExecutor executor;
    /** 带知识库管理权限的测试用户。 */
    private final CallContext context = new CallContext(4001, 1001, "rag-tester", "RAG Tester",
            List.of("USER"), List.of("kb:doc:upload", "kb:manage", "kb:doc:preview"),
            "rag-document-test", "zh-CN", null);

    /** 隔离测试文档、事件和幂等记录，并恢复演示知识集计数。 */
    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM kb_chunk WHERE doc_id IN (SELECT doc_id FROM kb_document WHERE file_name LIKE 'rag-test-%')");
        jdbc.update("DELETE FROM kb_chunk WHERE dataset_id=990099");
        jdbc.update("DELETE FROM kb_document WHERE file_name LIKE 'rag-test-%'");
        jdbc.update("DELETE FROM kb_document WHERE dataset_id=990099");
        jdbc.update("DELETE FROM kb_dataset WHERE dataset_id=990099");
        jdbc.update("UPDATE kb_dataset SET doc_count=3,chunk_count=36,update_time=CURRENT_TIMESTAMP WHERE dataset_id=10001");
        jdbc.update("DELETE FROM ms_request_dedup WHERE request_key LIKE '4001:%'");
        jdbc.update("DELETE FROM ms_outbox_event WHERE aggregate_id IN ('990001','990099')");
        clearInvocations(internal, executor);
        // 所有上传测试使用固定任务 ID，调度域行为由独立测试覆盖。
        when(internal.post(anyString(), anyString(), any(), any(), eq(Map.class)))
                .thenReturn(Map.of("taskId", 990001L, "state", "RUNNING", "totalItems", 1));
        // 文档解析前后读取调度权威状态，默认允许测试文档完成。
        when(internal.get(eq("enterprise-agent-scheduler"), contains("/internal/workflows/990001/state"), eq(Map.class)))
                .thenReturn(Map.of("taskId", 990001L, "state", "RUNNING"));
        CallContextHolder.set(context);
    }

    /** 清除线程身份，避免同一线程上的其他测试继承权限。 */
    @AfterEach
    void clearContext() {
        CallContextHolder.clear();
    }

    /** 同一幂等键只创建一条文档，内容 SHA-256 与对象实际字节一致。 */
    @Test
    void uploadsIdempotentlyAndParsesTextIntoChunks() throws Exception {
        byte[] content = "受电弓升弓前必须验电。\n制动系统巡检应先检查风源压力。".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile file = new MockMultipartFile("files", "rag-test-safety.txt", "text/plain", content);
        DocumentUploadVO first = documents.upload(context, 10001L, List.of(file), "rag-upload-1");
        assertEquals(1, first.documents().size());
        long docId = first.documents().get(0).docId();
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM kb_document WHERE doc_id=?", docId);
        String expectedHash = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
        assertEquals(expectedHash, row.get("hash_md5"));
        assertEquals("PENDING", row.get("parse_status"));
        // 幂等重试返回首次文档 ID，不重复插入文档或再次创建调度任务。
        DocumentUploadVO repeated = documents.upload(context, 10001L, List.of(
                new MockMultipartFile("files", "rag-test-safety.txt", "text/plain", content)), "rag-upload-1");
        assertEquals(docId, repeated.documents().get(0).docId());
        verify(internal, times(1)).post(eq("enterprise-agent-scheduler"), anyString(), anyMap(), eq("rag-upload-1"), eq(Map.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM kb_document WHERE file_name='rag-test-safety.txt'", Long.class));
        // 首次上传对象在幂等重试清理后仍存在，并且字节与摘要一致。
        try (InputStream input = storage.open(String.valueOf(row.get("minio_path")))) {
            assertEquals(new String(content, StandardCharsets.UTF_8), new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        assertEquals(1, documents.processDocument(context, docId, null));
        assertEquals("READY", jdbc.queryForObject("SELECT parse_status FROM kb_document WHERE doc_id=?", String.class, docId));
        assertTrue(jdbc.queryForObject("SELECT chunk_count FROM kb_document WHERE doc_id=?", Integer.class, docId) > 0);
        JsonNode event = latestCompletionEvent();
        assertEquals(1, event.get("succeeded").asInt());
        assertEquals(0, event.get("failed").asInt());
    }

    /** 调度任务 ID 以安全 Long 字符串返回时仍精确落库，幂等重试也不丢失文档 ID。 */
    @Test
    void acceptsUnsafeSchedulerTaskIdAndReplaysIdempotentResponse() {
        long taskId = 5_811_349_164_979_012_829L;
        when(internal.post(anyString(), anyString(), any(), any(), eq(Map.class)))
                .thenReturn(Map.of("taskId", Long.toString(taskId), "state", "RUNNING", "totalItems", 1));
        byte[] content = "安全 Long 字符串任务 ID 回归".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile file = new MockMultipartFile("files", "rag-test-unsafe-task.txt", "text/plain", content);

        DocumentUploadVO first = documents.upload(context, 10001L, List.of(file), "rag-upload-unsafe-task");
        DocumentUploadVO repeated = documents.upload(context, 10001L, List.of(
                new MockMultipartFile("files", "rag-test-unsafe-task.txt", "text/plain", content)),
                "rag-upload-unsafe-task");

        assertEquals(taskId, first.taskId());
        assertEquals(taskId, repeated.taskId());
        assertEquals(first.documents().get(0).docId(), repeated.documents().get(0).docId());
        assertEquals(taskId, jdbc.queryForObject("SELECT task_id FROM kb_document WHERE doc_id=?",
                Long.class, first.documents().get(0).docId()));
        verify(internal, times(1)).post(eq("enterprise-agent-scheduler"), anyString(), anyMap(),
                eq("rag-upload-unsafe-task"), eq(Map.class));
    }

    /** 调度返回非法任务 ID 时终止上传，并保留受控依赖错误契约。 */
    @Test
    void rejectsMalformedSchedulerTaskIdWithControlledError() {
        when(internal.post(anyString(), anyString(), any(), any(), eq(Map.class)))
                .thenReturn(Map.of("taskId", "not-a-number"));

        ApiException error = assertThrows(ApiException.class, () -> documents.upload(context, 10001L,
                List.of(new MockMultipartFile("files", "rag-test-invalid-task.txt", "text/plain",
                        "非法任务 ID".getBytes(StandardCharsets.UTF_8))), "rag-upload-invalid-task"));

        assertEquals(502, error.getCode());
        assertEquals("DEPENDENCY_ERROR", error.getErrorCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM kb_document WHERE file_name='rag-test-invalid-task.txt'",
                Long.class));
    }

    /** 工作流文档投影只返回八个公开字段，绝不泄露对象存储路径。 */
    @Test
    void projectsTaskDocumentsWithPublicFieldsOnly() {
        DocumentUploadVO upload = documents.upload(context, 10001L, List.of(
                new MockMultipartFile("files", "rag-test-projection.txt", "text/plain",
                        "工作流投影测试".getBytes(StandardCharsets.UTF_8))), "rag-upload-projection");
        long docId = upload.documents().get(0).docId();
        jdbc.update("UPDATE kb_document SET parse_status='READY',parse_msg='解析完成',chunk_count=2 WHERE doc_id=?",
                docId);

        List<Map<String, Object>> projection = documents.taskDocuments(context, 990001L);

        assertEquals(1, projection.size());
        Map<String, Object> row = projection.get(0);
        assertEquals(Set.of("doc_id", "file_name", "file_type", "parse_status", "parse_msg",
                "chunk_count", "create_time", "update_time"), row.keySet());
        assertEquals(docId, ((Number) row.get("doc_id")).longValue());
        assertEquals("rag-test-projection.txt", row.get("file_name"));
        assertEquals("READY", row.get("parse_status"));
        assertEquals(2, ((Number) row.get("chunk_count")).intValue());
        assertFalse(row.containsKey("minio_path"));
    }

    /** 分块兼容接口只返回前端公开字段，并严格限制最多二百条。 */
    @Test
    void returnsBoundedPublicChunkProjection() {
        jdbc.update("""
                INSERT INTO kb_dataset(dataset_id,tenant_id,dataset_code,name,create_by)
                VALUES(990099,1001,'rag-test-chunks','分块投影测试',4001)
                """);
        DocumentUploadVO upload = documents.upload(context, 990099L, List.of(
                new MockMultipartFile("files", "rag-test-chunks.txt", "text/plain",
                        "分块接口公开字段测试".getBytes(StandardCharsets.UTF_8))), "rag-upload-chunks");
        long docId = upload.documents().get(0).docId();
        // 直接构造超过上限的切片，验证仓库 LIMIT 而不是仅检查演示数据恰好少于二百条。
        for (int index = 0; index < 205; index++) {
            jdbc.update("""
                    INSERT INTO kb_chunk(chunk_id,tenant_id,doc_id,dataset_id,content,token_count,vector_id,
                        page_no,section,status,create_time,update_time,create_by,del_flag)
                    VALUES(?,?,?,?,?,1,?,1,'测试',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,4001,0)
                    """, 9_000_000_000L + index, 1001L, docId, 990099L, "公开切片 " + index,
                    "vec_" + index);
        }

        List<Map<String, Object>> chunks = documents.chunks(context, 990099L);

        assertEquals(200, chunks.size());
        assertEquals(Set.of("chunk_id", "doc_id", "dataset_id", "content", "token_count", "vector_id",
                "page_no", "section", "status", "create_time", "update_time"), chunks.get(0).keySet());
        assertFalse(chunks.get(0).containsKey("minio_path"));
        assertFalse(chunks.get(0).containsKey("meta_json"));
    }

    /** 分块和删除都要求知识库管理权限，跨租户知识集统一返回不存在。 */
    @Test
    void validatesChunkAndDeleteAccess() {
        CallContext denied = new CallContext(4003, 1001, "denied", "Denied", List.of("USER"),
                List.of("kb:doc:preview"), "rag-denied-chunks", "zh-CN", null);
        CallContext other = new CallContext(4002, 1002, "other", "Other", List.of("USER"),
                List.of("kb:manage"), "rag-other-chunks", "en", null);

        ApiException forbidden = assertThrows(ApiException.class, () -> documents.chunks(denied, 10001L));
        ApiException crossTenant = assertThrows(ApiException.class, () -> documents.chunks(other, 10001L));
        ApiException missingKey = assertThrows(ApiException.class,
                () -> documents.deleteDataset(context, 10001L, ""));

        assertEquals(403, forbidden.getCode());
        assertEquals(404, crossTenant.getCode());
        assertEquals(400, missingKey.getCode());
    }

    /** 删除知识集会软删除全部层级数据、清零计数，并只产生一次审计事件。 */
    @Test
    void deletesDatasetIdempotentlyWithCascadeAudit() {
        jdbc.update("""
                INSERT INTO kb_dataset(dataset_id,tenant_id,dataset_code,name,create_by)
                VALUES(990099,1001,'rag-test-delete','删除知识集测试',4001)
                """);
        DocumentUploadVO upload = documents.upload(context, 990099L, List.of(
                new MockMultipartFile("files", "rag-test-delete.txt", "text/plain",
                        "删除知识集级联测试".getBytes(StandardCharsets.UTF_8))), "rag-upload-delete");
        long docId = upload.documents().get(0).docId();
        assertEquals(1, documents.processDocument(context, docId, null));

        Map<String, Object> first = documents.deleteDataset(context, 990099L, "rag-delete-dataset");
        Map<String, Object> repeated = documents.deleteDataset(context, 990099L, "rag-delete-dataset");

        assertEquals(true, first.get("deleted"));
        assertEquals(true, repeated.get("deleted"));
        assertEquals(990099L, com.railway.agent.common.JsonNumbers.longValue(repeated.get("datasetId")));
        assertEquals(1, jdbc.queryForObject("SELECT del_flag FROM kb_dataset WHERE dataset_id=990099",
                Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT del_flag FROM kb_document WHERE doc_id=?", Integer.class, docId));
        assertEquals(1, jdbc.queryForObject("SELECT del_flag FROM kb_chunk WHERE doc_id=? LIMIT 1",
                Integer.class, docId));
        assertEquals(0, jdbc.queryForObject("SELECT doc_count FROM kb_dataset WHERE dataset_id=990099",
                Integer.class));
        assertEquals(0L, jdbc.queryForObject("SELECT chunk_count FROM kb_dataset WHERE dataset_id=990099",
                Long.class));
        assertEquals(1L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM ms_outbox_event
                WHERE event_type='audit.record.requested.v1' AND aggregate_id='990099'
                """, Long.class));
        assertThrows(ApiException.class, () -> documents.chunks(context, 990099L));
    }

    /** 文档投影同时使用调用上下文和 SQL 租户条件，跨租户查询返回空列表。 */
    @Test
    void isolatesTaskDocumentsByTenant() {
        documents.upload(context, 10001L, List.of(
                new MockMultipartFile("files", "rag-test-tenant.txt", "text/plain",
                        "租户隔离测试".getBytes(StandardCharsets.UTF_8))), "rag-upload-tenant");
        CallContext other = new CallContext(4002, 1002, "other", "Other", List.of("USER"),
                List.of("kb:manage"), "rag-other", "en", null);

        assertEquals(List.of(), documents.taskDocuments(other, 990001L));
    }

    /** 工作流投影拒绝非法任务 ID 和缺少知识库管理权限的调用。 */
    @Test
    void validatesTaskProjectionRequest() {
        CallContext denied = new CallContext(4003, 1001, "denied", "Denied", List.of("USER"),
                List.of("kb:doc:upload"), "rag-denied", "zh-CN", null);

        ApiException invalid = assertThrows(ApiException.class, () -> documents.taskDocuments(context, 0L));
        ApiException forbidden = assertThrows(ApiException.class, () -> documents.taskDocuments(denied, 990001L));

        assertEquals(400, invalid.getCode());
        assertEquals(403, forbidden.getCode());
    }

    /** 损坏 PDF 写入 FAILED，并生成可由调度服务消费的失败回执。 */
    @Test
    void recordsFailedParsingAndQueuesRetry() {
        MockMultipartFile broken = new MockMultipartFile("files", "rag-test-broken.pdf",
                "application/pdf", "not-a-pdf".getBytes(StandardCharsets.UTF_8));
        DocumentUploadVO upload = documents.upload(context, 10001L, List.of(broken), "rag-upload-broken");
        long docId = upload.documents().get(0).docId();
        assertEquals(0, documents.processDocument(context, docId, null));
        assertEquals("FAILED", jdbc.queryForObject("SELECT parse_status FROM kb_document WHERE doc_id=?", String.class, docId));
        JsonNode event = latestCompletionEvent();
        assertEquals(0, event.get("succeeded").asInt());
        assertEquals(1, event.get("failed").asInt());
        // 重试事件只投递有界执行器，不阻塞消息消费线程。
        assertEquals(1, documents.queueRetry(context, 990001L, "retry-generation-1"));
        verify(executor, times(2)).execute(any(Runnable.class));
    }

    /** 没有失败文档时发送核对回执，避免任务因丢失首次回执而卡在 RUNNING。 */
    @Test
    void completesRetryWhenNoFailedDocumentsRemain() {
        assertEquals(0, documents.queueRetry(context, 990001L, "retry-generation-2"));
        JsonNode event = latestCompletionEvent();
        assertTrue(event.get("noDocuments").asBoolean());
        assertEquals("retry-generation-2", event.get("retryEventId").asString());
        assertEquals(0, event.get("succeeded").asInt());
        assertEquals(0, event.get("failed").asInt());
    }

    /** 本地预览 URL 绑定租户、文档和过期时间，篡改或过期签名均被拒绝。 */
    @Test
    void signsPreviewUrlsAndStreamsOriginalContent() throws Exception {
        byte[] content = "预览签名测试内容".getBytes(StandardCharsets.UTF_8);
        DocumentUploadVO upload = documents.upload(context, 10001L, List.of(
                new MockMultipartFile("files", "rag-test-preview.txt", "text/plain", content)), "rag-upload-preview");
        long docId = upload.documents().get(0).docId();
        DocumentDownloadVO download = documents.preview(context, docId);
        URI uri = URI.create(download.url());
        Map<String, String> query = java.util.Arrays.stream(uri.getRawQuery().split("&"))
                .map(part -> part.split("=", 2))
                .collect(java.util.stream.Collectors.toMap(key -> key[0], value -> URLDecoder.decode(value[1], StandardCharsets.UTF_8)));
        long tenantId = Long.parseLong(query.get("tenantId"));
        long expires = Long.parseLong(query.get("expires"));
        String signature = query.get("signature");
        assertTrue(previewSigner.valid(tenantId, docId, expires, signature));
        assertFalse(previewSigner.valid(tenantId, docId, expires, signature + "00"));
        assertFalse(previewSigner.valid(tenantId + 1, docId, expires, signature));
        assertFalse(previewSigner.valid(tenantId, docId, Instant.now().getEpochSecond() - 1, signature));
        var body = documents.content(context, docId);
        try (InputStream input = body.input()) {
            assertEquals(new String(content, StandardCharsets.UTF_8), new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        assertNotNull(body.fileName());
    }

    /** 暂停任务尚未开始的文档保持 PENDING，不写入切片或完成回执。 */
    @Test
    void doesNotStartDocumentWhileWorkflowIsPaused() {
        DocumentUploadVO upload = documents.upload(context, 10001L, List.of(
                new MockMultipartFile("files", "rag-test-paused.txt", "text/plain",
                        "暂停期间不得开始解析".getBytes(StandardCharsets.UTF_8))), "rag-upload-paused");
        long docId = upload.documents().get(0).docId();
        when(internal.get(eq("enterprise-agent-scheduler"), contains("/state"), eq(Map.class)))
                .thenReturn(Map.of("taskId", 990001L, "state", "PAUSED"));
        assertEquals(0, documents.processDocument(context, docId, null));
        assertEquals("PENDING", jdbc.queryForObject("SELECT parse_status FROM kb_document WHERE doc_id=?",
                String.class, docId));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM kb_chunk WHERE doc_id=?", Long.class, docId));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM ms_outbox_event WHERE event_type=" +
                "'document.task.completed.v1' AND aggregate_id='990001'", Long.class));
    }

    /** 解析期间任务被取消时，完成内容不得进入检索索引。 */
    @Test
    void preventsChunkWriteWhenWorkflowIsCancelledDuringParsing() {
        DocumentUploadVO upload = documents.upload(context, 10001L, List.of(
                new MockMultipartFile("files", "rag-test-cancelled.txt", "text/plain",
                        "取消后不得写入切片".getBytes(StandardCharsets.UTF_8))), "rag-upload-cancelled");
        long docId = upload.documents().get(0).docId();
        when(internal.get(eq("enterprise-agent-scheduler"), contains("/state"), eq(Map.class)))
                .thenReturn(Map.of("taskId", 990001L, "state", "RUNNING"),
                        Map.of("taskId", 990001L, "state", "CANCELLED"));
        assertEquals(0, documents.processDocument(context, docId, null));
        assertEquals("FAILED", jdbc.queryForObject("SELECT parse_status FROM kb_document WHERE doc_id=?",
                String.class, docId));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM kb_chunk WHERE doc_id=?", Long.class, docId));
    }

    /** 调度状态在解析后不可用时退回 PENDING，且不能伪造解析失败回执。 */
    @Test
    void requeuesWithoutFailureReceiptWhenWorkflowStateIsUnavailable() {
        DocumentUploadVO upload = documents.upload(context, 10001L, List.of(
                new MockMultipartFile("files", "rag-test-deferred.txt", "text/plain",
                        "调度依赖恢复后可以再次处理".getBytes(StandardCharsets.UTF_8))), "rag-upload-deferred");
        long docId = upload.documents().get(0).docId();
        when(internal.get(eq("enterprise-agent-scheduler"), contains("/state"), eq(Map.class)))
                .thenReturn(Map.of("taskId", 990001L, "state", "RUNNING"), null);
        assertEquals(0, documents.processDocument(context, docId, null));
        assertEquals("PENDING", jdbc.queryForObject("SELECT parse_status FROM kb_document WHERE doc_id=?",
                String.class, docId));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM ms_outbox_event WHERE event_type=" +
                "'document.task.completed.v1' AND aggregate_id='990001'", Long.class));
    }

    /** 恢复事件重新排队失败文档，并把线程上下文传入后台执行器。 */
    @Test
    void queuesFailedDocumentsOnWorkflowResume() {
        DocumentUploadVO upload = documents.upload(context, 10001L, List.of(
                new MockMultipartFile("files", "rag-test-resume.pdf", "application/pdf",
                        "not-a-pdf".getBytes(StandardCharsets.UTF_8))), "rag-upload-resume");
        long docId = upload.documents().get(0).docId();
        assertEquals(0, documents.processDocument(context, docId, null));
        clearInvocations(executor);
        assertEquals(1, documents.queueResume(context, 990001L));
        verify(executor, times(1)).execute(any(Runnable.class));
    }

    /** 取消事件清理未就绪文档切片，并准确回退知识集聚合计数。 */
    @Test
    void cancelsUnfinishedDocumentsAndTheirChunks() {
        DocumentUploadVO upload = documents.upload(context, 10001L, List.of(
                new MockMultipartFile("files", "rag-test-cleanup.txt", "text/plain",
                        "取消清理测试".getBytes(StandardCharsets.UTF_8))), "rag-upload-cleanup");
        long docId = upload.documents().get(0).docId();
        assertEquals(1, documents.processDocument(context, docId, null));
        int chunks = jdbc.queryForObject("SELECT chunk_count FROM kb_document WHERE doc_id=?", Integer.class, docId);
        // 模拟解析已产出切片但文档尚未进入 READY 的取消窗口。
        jdbc.update("UPDATE kb_document SET parse_status='PARSING' WHERE doc_id=?", docId);
        assertEquals(1, documents.cancelTaskDocuments(context, 990001L));
        assertEquals("FAILED", jdbc.queryForObject("SELECT parse_status FROM kb_document WHERE doc_id=?",
                String.class, docId));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM kb_chunk WHERE doc_id=?", Long.class, docId));
        assertEquals(36, jdbc.queryForObject("SELECT chunk_count FROM kb_dataset WHERE dataset_id=10001",
                Integer.class));
        assertTrue(chunks > 0);
    }

    /** 读取最近一条文档完成事件，Outbox 中继只改变投递状态而不删除事实。 */
    private JsonNode latestCompletionEvent() {
        String payload = jdbc.queryForObject("""
                SELECT payload FROM ms_outbox_event
                WHERE event_type='document.task.completed.v1' AND aggregate_id='990001'
                ORDER BY create_time DESC LIMIT 1
                """, String.class);
        assertNotNull(payload);
        try {
            return mapper.readTree(payload).get("payload");
        } catch (Exception ex) {
            throw new IllegalStateException("Stored completion event is invalid", ex);
        }
    }

    /** 用 Mockito 替换外部服务与后台线程池，使领域测试完全本地化。 */
    @TestConfiguration(proxyBeanMethods = false)
    static class MockConfiguration {
        /** 模拟跨服务任务创建客户端。 */
        @Bean
        @Primary
        InternalServiceClient mockInternalServiceClient() {
            return mock(InternalServiceClient.class);
        }

        /** 模拟有界执行器，阻止上传后的自动解析与测试竞争。 */
        @Bean
        @Primary
        ThreadPoolTaskExecutor mockAgentExecutor() {
            return mock(ThreadPoolTaskExecutor.class);
        }
    }
}
