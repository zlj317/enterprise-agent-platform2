package com.railway.agent.rag.service.impl;

import com.railway.agent.common.AccessControl;
import com.railway.agent.common.IdempotencyService;
import com.railway.agent.common.InternalServiceClient;
import com.railway.agent.common.JsonNumbers;
import com.railway.agent.common.event.OutboxRepository;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.contract.IdGenerator;
import com.railway.agent.contract.PageResult;
import com.railway.agent.rag.config.RagStorageProperties;
import com.railway.agent.rag.parser.DocumentParser;
import com.railway.agent.rag.repository.DocumentRepository;
import com.railway.agent.rag.service.DocumentService;
import com.railway.agent.rag.storage.DocumentStorageService;
import com.railway.agent.rag.vo.DocumentContent;
import com.railway.agent.rag.vo.DocumentDownloadVO;
import com.railway.agent.rag.vo.DocumentUploadVO;
import com.railway.agent.rag.vo.DocumentVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** 文档领域实现；本地事务维护文档和切片，跨服务任务创建与状态回写使用内部 API 和 Outbox。 */
@Service
public class DocumentServiceImpl implements DocumentService {
    /** 每个文档最多生成切片数，防止异常正文造成数据库写放大。 */
    private static final int MAX_CHUNKS = 10_000;
    /** 后台解析失败只记录安全摘要，不向客户端暴露堆栈。 */
    private static final Logger LOGGER = LoggerFactory.getLogger(DocumentServiceImpl.class);
    /** 文档仓库。 */
    private final DocumentRepository repository;
    /** 对象存储适配层。 */
    private final DocumentStorageService storage;
    /** Java 文档解析器。 */
    private final DocumentParser parser;
    /** 调度服务内部客户端。 */
    private final InternalServiceClient internal;
    /** 上传幂等。 */
    private final IdempotencyService idempotency;
    /** 文档状态变更同事务写入的 Outbox。 */
    private final OutboxRepository outbox;
    /** 有界后台执行器。 */
    private final ThreadPoolTaskExecutor executor;
    /** 解析持久化事务模板。 */
    private final TransactionTemplate transactions;
    /** JSON 元数据序列化器。 */
    private final ObjectMapper mapper;
    /** 上传限制配置。 */
    private final RagStorageProperties properties;

    /** 注入文档领域全部依赖。 */
    public DocumentServiceImpl(DocumentRepository repository, DocumentStorageService storage,
                               DocumentParser parser, InternalServiceClient internal,
                               IdempotencyService idempotency, OutboxRepository outbox,
                               ThreadPoolTaskExecutor executor, TransactionTemplate transactions,
                               ObjectMapper mapper, RagStorageProperties properties) {
        this.repository = repository;
        this.storage = storage;
        this.parser = parser;
        this.internal = internal;
        this.idempotency = idempotency;
        this.outbox = outbox;
        this.executor = executor;
        this.transactions = transactions;
        this.mapper = mapper;
        this.properties = properties;
    }

    /** 校验权限和批次限制后流式落盘，再在同一幂等事务中创建文档与调度任务关联。 */
    @Override
    @Transactional
    public DocumentUploadVO upload(CallContext context, long datasetId, List<MultipartFile> files,
                                   String idempotencyKey) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "kb:doc:upload");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key is required");
        }
        validateBatch(files);
        requireDataset(context, datasetId);
        List<PendingFile> pendingFiles = new ArrayList<>();
        AtomicBoolean documentsCommitted = new AtomicBoolean(false);
        AtomicReference<Long> createdTaskId = new AtomicReference<>();
        try {
            // 先流式存储并计算内容摘要，幂等请求哈希因此可以识别同名但内容不同的文件。
            for (MultipartFile file : files) {
                String original = safeName(file.getOriginalFilename());
                String extension = extension(original);
                if (!parser.supports(extension)) {
                    throw ApiException.badRequest("Unsupported document type: " + extension);
                }
                pendingFiles.add(new PendingFile(file, original, extension,
                        storage.store(context.tenantId(), datasetId, file)));
            }
            List<Map<String, Object>> fingerprints = new ArrayList<>();
            for (PendingFile item : pendingFiles) {
                Map<String, Object> fingerprint = new LinkedHashMap<>();
                fingerprint.put("name", item.original());
                fingerprint.put("size", item.stored().size());
                fingerprint.put("sha256", item.stored().sha256());
                fingerprints.add(fingerprint);
            }
            Map<String, Object> result = idempotency.execute("document-upload", idempotencyKey,
                    Map.of("datasetId", datasetId, "files", fingerprints), () -> {
                        Map<?, ?> taskResponse = internal.post("enterprise-agent-scheduler",
                                "/internal/workflows/document-batches", Map.of("datasetId", datasetId,
                                        "totalItems", pendingFiles.size()), idempotencyKey, Map.class);
                        long taskId = taskResponse == null ? 0L : number(taskResponse.get("taskId"));
                        if (taskId <= 0) {
                            throw new ApiException(502, "Scheduler returned an invalid task", "INTERNAL_ERROR", "DEPENDENCY_ERROR");
                        }
                        createdTaskId.set(taskId);
                        List<DocumentVO> documents = new ArrayList<>();
                        int duplicateCount = 0;
                        int inserted = 0;
                        LocalDateTime now = LocalDateTime.now();
                        for (PendingFile item : pendingFiles) {
                            Long duplicateId = repository.duplicateDocument(context.tenantId(), datasetId,
                                    item.stored().sha256());
                            if (duplicateId != null) {
                                // 秒传文件不保留新对象，只把已有文档标记为重复返回。
                                deleteBestEffort(context, item.stored().objectKey());
                                Map<String, Object> existing = repository.document(context.tenantId(), duplicateId);
                                documents.add(documentVO(existing, true));
                                duplicateCount++;
                                continue;
                            }
                            long docId = IdGenerator.next();
                            item.assign(docId);
                            repository.insertDocument(docId, context.tenantId(), datasetId, taskId,
                                    item.original(), item.extension(), item.stored().size(),
                                    item.stored().objectKey(), item.stored().sha256(), context.userId(), now);
                            documents.add(new DocumentVO(docId, datasetId, taskId, item.original(), item.extension(),
                                    item.stored().size(), "PENDING", null, 0, "INTERNAL", "APPROVED", "HOT",
                                    now, now, false));
                            inserted++;
                            long queuedDocId = docId;
                            afterCommit(() -> queueDocument(context, queuedDocId, null));
                        }
                        repository.incrementDatasetDocuments(context.tenantId(), datasetId, inserted, now);
                        if (duplicateCount > 0) {
                            // 重复文件同样推进调度任务，避免批次永远停留在 RUNNING。
                            outbox.append(completionEvent(taskId, duplicateCount, 0, null, false));
                        }
                        return Map.of("taskId", taskId, "documents", documents);
                    });
            documentsCommitted.set(true);
            cleanupUnreferencedObjects(pendingFiles, result);
            return mapper.convertValue(result, DocumentUploadVO.class);
        } catch (RuntimeException ex) {
            // 调度任务已创建但文档事务失败时发送幂等补偿，避免留下永远 RUNNING 的空批次。
            Long taskId = createdTaskId.get();
            if (!documentsCommitted.get() && taskId != null) {
                try {
                    internal.post("enterprise-agent-scheduler", "/internal/workflows/document-batches/" + taskId + "/cancel",
                            Map.of(), null, Map.class);
                } catch (RuntimeException compensationFailure) {
                    LOGGER.warn("文档批次补偿取消失败 taskId={} traceId={}", taskId, context.traceId(), compensationFailure);
                }
            }
            // 业务事务未提交时清理全部新对象；已提交文档必须保留对象，只清理幂等重试的暂存文件。
            pendingFiles.forEach(item -> {
                if (documentsCommitted.get() && item.assignedDocId() != null) {
                    return;
                }
                deleteBestEffort(context, item.stored().objectKey());
            });
            throw ex;
        }
    }

    /** 分页查询文档前验证知识集归属和管理权限。 */
    @Override
    public PageResult<DocumentVO> documents(CallContext context, long datasetId, int page, int size) {
        AccessControl.require(context, "kb:manage");
        requireDataset(context, datasetId);
        List<DocumentVO> records = repository.documents(context.tenantId(), datasetId, page, size).stream()
                .map(row -> documentVO(row, false)).toList();
        return PageResult.of(records, repository.countDocuments(context.tenantId(), datasetId), page, size);
    }

    /** 返回有界公开切片；权限、知识集归属和仓库租户条件共同阻止越权读取。 */
    @Override
    public List<Map<String, Object>> chunks(CallContext context, long datasetId) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "kb:manage");
        requireDataset(context, datasetId);
        return repository.chunks(context.tenantId(), datasetId);
    }

    /** 幂等软删除知识集层级数据，删除事实与审计事件在同一本地事务提交。 */
    @Override
    @Transactional
    public Map<String, Object> deleteDataset(CallContext context, long datasetId, String idempotencyKey) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "kb:manage");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key is required");
        }
        return idempotency.execute("knowledge:dataset:delete", idempotencyKey,
                Map.of("datasetId", datasetId), () -> {
                    // 归属校验放在幂等动作内，首次删除后重试仍可直接返回已保存结果。
                    requireDataset(context, datasetId);
                    // 沿用单体版软删除语义，保留原始对象和审计证据，但立即停止检索可见性。
                    int[] removed = repository.deleteDataset(context.tenantId(), datasetId, LocalDateTime.now());
                    Map<String, Object> detail = Map.of("cascade", "documents,chunks",
                            "chunks", removed[0], "documents", removed[1]);
                    appendAudit(context, "DATASET_DELETE", String.valueOf(datasetId), detail);
                    return Map.of("datasetId", datasetId, "deleted", true, "cascade", detail);
                });
    }

    /** 按任务读取文档状态投影，仓库 SQL 与调用上下文共同保证租户隔离。 */
    @Override
    public List<Map<String, Object>> taskDocuments(CallContext context, long taskId) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "kb:manage");
        if (taskId <= 0) {
            throw ApiException.badRequest("Invalid workflow task");
        }
        return repository.taskDocuments(context.tenantId(), taskId);
    }

    /** 返回单个文档状态，存储路径始终由服务端 VO 过滤。 */
    @Override
    public DocumentVO document(CallContext context, long docId) {
        AccessControl.require(context, "kb:manage");
        return documentVO(requireDocument(context, docId), false);
    }

    /** 生成短期预览 URL，并拒绝机密文档预览。 */
    @Override
    public DocumentDownloadVO preview(CallContext context, long docId) {
        AccessControl.require(context, "kb:doc:preview");
        Map<String, Object> document = requireDocument(context, docId);
        if ("CONFIDENTIAL".equals(DocumentRepository.text(document, "data_level"))) {
            throw ApiException.forbidden("Confidential documents cannot be previewed");
        }
        try {
            String url = storage.downloadUrl(context.tenantId(), DocumentRepository.number(document, "dataset_id"),
                    docId, DocumentRepository.text(document, "minio_path"));
            return new DocumentDownloadVO(url, DocumentRepository.text(document, "file_name"),
                    Math.max(60, properties.getPresignSeconds()));
        } catch (Exception ex) {
            throw new ApiException(503, "Document storage is unavailable", "INTERNAL_ERROR", "DEPENDENCY_UNAVAILABLE");
        }
    }

    /** 通过认证内容接口流式返回文档，不暴露磁盘路径。 */
    @Override
    public DocumentContent content(CallContext context, long docId) {
        AccessControl.require(context, "kb:doc:preview");
        Map<String, Object> document = requireDocument(context, docId);
        if ("CONFIDENTIAL".equals(DocumentRepository.text(document, "data_level"))) {
            throw ApiException.forbidden("Confidential documents cannot be previewed");
        }
        try {
            InputStream input = storage.open(DocumentRepository.text(document, "minio_path"));
            return new DocumentContent(input, DocumentRepository.text(document, "file_name"),
                    contentType(DocumentRepository.text(document, "file_type")),
                    DocumentRepository.number(document, "file_size"));
        } catch (Exception ex) {
            throw ApiException.notFound("Stored document is unavailable");
        }
    }

    /** 消费工作流重试事件，重新排队失败文档；没有失败文档时发送幂等核对回执。 */
    @Override
    public int queueRetry(CallContext context, long taskId, String retryEventId) {
        AccessControl.requireTenant(context);
        List<Map<String, Object>> documents = repository.failedDocuments(context.tenantId(), taskId);
        for (Map<String, Object> document : documents) {
            long docId = DocumentRepository.number(document, "doc_id");
            afterCommit(() -> queueDocument(context, docId, retryEventId));
        }
        if (documents.isEmpty()) {
            // 上一次解析可能已成功但回执丢失；显式核对事件让调度服务结束当前 RUNNING 任务。
            outbox.append(completionEvent(taskId, 0, 0, retryEventId, true));
        }
        return documents.size();
    }

    /** 消费工作流恢复事件，重新排队暂停前尚未开始或失败的文档。 */
    @Override
    public int queueResume(CallContext context, long taskId) {
        AccessControl.requireTenant(context);
        List<Map<String, Object>> documents = repository.resumableDocuments(context.tenantId(), taskId);
        for (Map<String, Object> document : documents) {
            long docId = DocumentRepository.number(document, "doc_id");
            afterCommit(() -> queueDocument(context, docId, null));
        }
        return documents.size();
    }

    /** 消费工作流取消事件，在一个本地事务内清理未完成文档和切片。 */
    @Override
    @Transactional
    public int cancelTaskDocuments(CallContext context, long taskId) {
        AccessControl.requireTenant(context);
        List<Map<String, Object>> documents = repository.unfinishedDocuments(context.tenantId(), taskId);
        LocalDateTime now = LocalDateTime.now();
        Map<Long, Integer> removedChunks = new HashMap<>();
        for (Map<String, Object> document : documents) {
            long docId = DocumentRepository.number(document, "doc_id");
            long datasetId = DocumentRepository.number(document, "dataset_id");
            int chunkCount = (int) DocumentRepository.number(document, "chunk_count");
            repository.deleteChunks(context.tenantId(), docId);
            if (repository.markDocumentCancelled(context.tenantId(), docId, now) == 1 && chunkCount > 0) {
                removedChunks.merge(datasetId, chunkCount, Integer::sum);
            }
        }
        removedChunks.forEach((datasetId, count) ->
                repository.decrementDatasetChunks(context.tenantId(), datasetId, count, now));
        return documents.size();
    }

    /** 把单个文档投递到统一有界执行器，避免事件线程执行 CPU 密集解析。 */
    @Override
    public void queueDocument(CallContext context, long docId, String retryEventId) {
        executor.execute(() -> {
            CallContext previous = CallContextHolder.current();
            CallContextHolder.set(context);
            try {
                processDocument(context, docId, retryEventId);
            } catch (RuntimeException ex) {
                // 领域方法已转换预期解析失败，这里只兜底记录队列中的意外异常。
                LOGGER.warn("文档后台处理异常 docId={} traceId={}", docId, context.traceId(), ex);
            } finally {
                // 线程池会复用线程，必须清理身份防止跨租户泄漏。
                CallContextHolder.set(previous);
            }
        });
    }

    /** 在数据库事务外读取和解析对象，再在一个事务内替换切片并写入完成事件。 */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int processDocument(CallContext context, long docId, String retryEventId) {
        AccessControl.requireTenant(context);
        Map<String, Object> document = repository.document(context.tenantId(), docId);
        if (document == null) {
            return 0;
        }
        long datasetId = DocumentRepository.number(document, "dataset_id");
        long taskId = DocumentRepository.number(document, "task_id");
        // 历史文档可能没有关联调度任务，保持原有解析能力；新文档必须读取权威状态。
        if (taskId > 0 && !"RUNNING".equals(workflowState(taskId))) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now();
        if (repository.markParsing(context.tenantId(), docId, now) != 1) {
            // 其他工作线程已领取或文档已删除时安全跳过。
            return 0;
        }
        try {
            Map<String, Object> dataset = repository.dataset(context.tenantId(), datasetId);
            if (dataset == null) {
                throw new IllegalStateException("Knowledge dataset no longer exists");
            }
            List<DocumentParser.ParsedPage> pages;
            // 对象读取和 PDF/POI 解析不占用数据库连接或长事务。
            try (InputStream input = storage.open(DocumentRepository.text(document, "minio_path"))) {
                pages = parser.parse(input, DocumentRepository.text(document, "file_type"));
            }
            List<IndexChunk> chunks = buildChunks(dataset, pages);
            if (chunks.isEmpty()) {
                throw new IllegalStateException("No extractable text");
            }
            // 取消可能发生在对象解析期间；写入前再次读取权威状态，阻止已取消内容进入检索。
            String state = taskId > 0 ? workflowState(taskId) : "RUNNING";
            if ("CANCELLED".equals(state) || "FAILED".equals(state)) {
                transactions.executeWithoutResult(status -> repository.failDocument(context.tenantId(), docId,
                        datasetId, "解析任务已取消", LocalDateTime.now()));
                return 0;
            }
            String metadata = mapper.writeValueAsString(Map.of("strategy",
                    DocumentRepository.text(dataset, "chunk_strategy"), "version",
                    DocumentRepository.number(dataset, "version")));
            transactions.executeWithoutResult(status -> {
                LocalDateTime writeTime = LocalDateTime.now();
                int previousChunks = (int) DocumentRepository.number(document, "chunk_count");
                repository.clearPreviousChunks(context.tenantId(), docId, datasetId, previousChunks, writeTime);
                for (IndexChunk chunk : chunks) {
                    long chunkId = IdGenerator.next();
                    repository.insertChunk(chunkId, context.tenantId(), docId, datasetId, chunk.content(),
                            Math.max(1, chunk.content().length() / 2), "vec_" + chunkId, metadata,
                            chunk.page(), chunk.section(), context.userId(), writeTime);
                }
                repository.completeDocument(context.tenantId(), docId, datasetId, chunks.size(),
                        "解析完成", writeTime);
                // 文档就绪与任务回执在同一本地事务提交，避免状态和事件不一致。
                outbox.append(completionEvent(taskId, 1, 0, retryEventId, false));
            });
            return 1;
        } catch (WorkflowStateUnavailableException ex) {
            // 调度依赖故障不是内容解析失败；退回 PENDING 且不发送完成回执，等待安全重试。
            transactions.executeWithoutResult(status -> repository.requeueDocument(context.tenantId(), docId,
                    "工作流状态暂不可用，文档已退回待处理", LocalDateTime.now()));
            LOGGER.warn("工作流状态暂不可用 docId={} taskId={} traceId={}", docId, taskId,
                    context.traceId(), ex);
            return 0;
        } catch (Exception ex) {
            transactions.executeWithoutResult(status -> {
                LocalDateTime failureTime = LocalDateTime.now();
                repository.failDocument(context.tenantId(), docId, datasetId,
                        "解析失败：" + safeError(ex), failureTime);
                outbox.append(completionEvent(taskId, 0, 1, retryEventId, false));
            });
            LOGGER.warn("文档解析失败 docId={} taskId={} traceId={}", docId, taskId, context.traceId(), ex);
            return 0;
        }
    }

    /** 按知识集切片大小和重叠度构建带来源页的切片，并限制最大写数量。 */
    private List<IndexChunk> buildChunks(Map<String, Object> dataset, List<DocumentParser.ParsedPage> pages) {
        long configuredSize = DocumentRepository.number(dataset, "chunk_size");
        int size = (int) Math.max(100L, Math.min(4000L, configuredSize * 2));
        long configuredOverlap = DocumentRepository.number(dataset, "overlap");
        int overlap = (int) Math.max(0L, Math.min(configuredOverlap, size / 3L));
        List<IndexChunk> chunks = new ArrayList<>();
        for (DocumentParser.ParsedPage page : pages) {
            String content = page.content() == null ? "" : page.content().trim();
            if (content.isBlank()) {
                continue;
            }
            int start = 0;
            while (start < content.length() && chunks.size() < MAX_CHUNKS) {
                int end = Math.min(content.length(), start + size);
                if (end < content.length()) {
                    int boundary = content.lastIndexOf('\n', end);
                    if (boundary > start + size / 2) {
                        end = boundary;
                    }
                }
                String piece = content.substring(start, end).trim();
                if (!piece.isBlank()) {
                    chunks.add(new IndexChunk(piece, Math.max(1, page.page()),
                            page.section() == null ? "" : page.section()));
                }
                if (end >= content.length()) {
                    break;
                }
                start = Math.max(start + 1, end - overlap);
            }
            if (chunks.size() >= MAX_CHUNKS) {
                throw new IllegalStateException("Document exceeds maximum chunk count");
            }
        }
        return List.copyOf(chunks);
    }

    /** 通过调度内部接口读取任务状态；依赖不可用时fail-closed，不启动新的文档解析。 */
    private String workflowState(long taskId) {
        try {
            Map<String, Object> state = internal.get("enterprise-agent-scheduler",
                    "/internal/workflows/" + taskId + "/state", Map.class);
            if (state == null || state.get("state") == null) {
                throw new ApiException(503, "Workflow state is unavailable",
                        "INTERNAL_ERROR", "DEPENDENCY_UNAVAILABLE");
            }
            return String.valueOf(state.get("state"));
        } catch (RuntimeException ex) {
            throw new WorkflowStateUnavailableException(ex);
        }
    }

    /** 创建文档任务完成事件，重试代次为空时保持字段缺失以兼容初始上传。 */
    private DomainEvent completionEvent(long taskId, int succeeded, int failed,
                                        String retryEventId, boolean noDocuments) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("taskId", taskId);
        payload.put("succeeded", succeeded);
        payload.put("failed", failed);
        payload.put("noDocuments", noDocuments);
        if (retryEventId != null && !retryEventId.isBlank()) {
            payload.put("retryEventId", retryEventId);
        }
        return DomainEvent.of("document.task.completed.v1", String.valueOf(taskId),
                CallContextHolder.current().tenantId(), payload);
    }

    /** 通过 Outbox 异步记录知识库治理操作，审计正文不包含文档内容或对象存储路径。 */
    private void appendAudit(CallContext context, String action, String resourceId,
                             Map<String, Object> detail) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("action", action);
        payload.put("resourceType", "KB");
        payload.put("resourceId", resourceId);
        payload.put("detail", detail);
        payload.put("source", "enterprise-agent-rag");
        payload.put("userId", context.userId());
        outbox.append(DomainEvent.of("audit.record.requested.v1", resourceId,
                context.tenantId(), payload));
    }

    /** 在事务提交后执行解析入队，避免异步线程读取尚未提交的文档。 */
    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                /** 仅提交成功后触发。 */
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    /** 清理幂等命中或重复文件产生但未被响应引用的新对象。 */
    private void cleanupUnreferencedObjects(List<PendingFile> pendingFiles, Map<String, Object> result) {
        Object rawDocuments = result.get("documents");
        List<Long> referenced = new ArrayList<>();
        if (rawDocuments instanceof List<?> documents) {
            for (Object item : documents) {
                if (item instanceof DocumentVO document) {
                    referenced.add(document.docId());
                } else if (item instanceof Map<?, ?> map) {
                    // 幂等响应中的 unsafe docId 会以字符串读回，必须按精确十进制恢复。
                    long docId = JsonNumbers.longValue(map.get("docId"));
                    if (docId > 0) {
                        referenced.add(docId);
                    }
                }
            }
        }
        for (PendingFile item : pendingFiles) {
            Long docId = item.assignedDocId();
            if (docId == null || !referenced.contains(docId)) {
                try {
                    storage.delete(item.stored().objectKey());
                } catch (Exception ex) {
                    LOGGER.warn("文档临时对象清理失败 traceId={}", CallContextHolder.current().traceId(), ex);
                }
            }
        }
    }

    /** 校验批次数量、空文件和总大小，所有乘法都限制在 long 安全范围。 */
    private void validateBatch(List<MultipartFile> files) {
        if (files == null || files.isEmpty()) {
            throw ApiException.badRequest("At least one file is required");
        }
        if (files.size() > properties.getMaxBatchFiles()) {
            throw ApiException.badRequest("Too many files in one batch");
        }
        long maxFileSize = properties.getMaxFileSizeMb() * 1024 * 1024;
        long maxBatchSize = properties.getMaxBatchSizeMb() * 1024 * 1024;
        long total = 0;
        for (MultipartFile file : files) {
            if (file == null || file.isEmpty()) {
                throw ApiException.badRequest("Empty files are not allowed");
            }
            if (file.getSize() > maxFileSize) {
                throw ApiException.badRequest("Document exceeds maximum file size");
            }
            if (file.getSize() > maxBatchSize - total) {
                throw ApiException.badRequest("Document batch exceeds maximum total size");
            }
            total += file.getSize();
        }
    }

    /** 校验知识集存在且属于当前租户。 */
    private Map<String, Object> requireDataset(CallContext context, long datasetId) {
        Map<String, Object> dataset = repository.dataset(context.tenantId(), datasetId);
        if (dataset == null) {
            throw ApiException.notFound("Knowledge dataset not found");
        }
        return dataset;
    }

    /** 校验文档存在且属于当前租户。 */
    private Map<String, Object> requireDocument(CallContext context, long docId) {
        Map<String, Object> document = repository.document(context.tenantId(), docId);
        if (document == null) {
            throw ApiException.notFound("Document not found");
        }
        return document;
    }

    /** 将数据库行转换为不暴露存储路径的文档 VO。 */
    private DocumentVO documentVO(Map<String, Object> row, boolean duplicate) {
        Object rawTaskId = DocumentRepository.value(row, "task_id");
        Long taskId = rawTaskId instanceof Number number ? number.longValue() : null;
        return new DocumentVO(DocumentRepository.number(row, "doc_id"),
                DocumentRepository.number(row, "dataset_id"), taskId,
                DocumentRepository.text(row, "file_name"), DocumentRepository.text(row, "file_type"),
                DocumentRepository.number(row, "file_size"), DocumentRepository.text(row, "parse_status"),
                DocumentRepository.text(row, "parse_msg"), (int) DocumentRepository.number(row, "chunk_count"),
                DocumentRepository.text(row, "data_level"), DocumentRepository.text(row, "review_status"),
                DocumentRepository.text(row, "archive_status"), time(DocumentRepository.value(row, "create_time")),
                time(DocumentRepository.value(row, "update_time")), duplicate);
    }

    /** 兼容 JDBC Timestamp、LocalDateTime 和幂等 JSON 中的 ISO 时间。 */
    private LocalDateTime time(Object value) {
        if (value instanceof Timestamp timestamp) {
            return timestamp.toLocalDateTime();
        }
        return value instanceof LocalDateTime dateTime ? dateTime : null;
    }

    /** 根据扩展名返回安全下载内容类型。 */
    private String contentType(String extension) {
        return switch (extension.toUpperCase(Locale.ROOT)) {
            case "PDF" -> "application/pdf";
            case "DOCX" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "XLSX" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "PPTX" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "JSON" -> "application/json";
            case "XML" -> "application/xml";
            case "HTML" -> "text/html";
            default -> "text/plain;charset=UTF-8";
        };
    }

    /** 提取大写扩展名，无扩展名按文本处理。 */
    private String extension(String fileName) {
        int index = fileName.lastIndexOf('.');
        return index < 0 || index == fileName.length() - 1 ? "TXT"
                : fileName.substring(index + 1).toUpperCase(Locale.ROOT);
    }

    /** 生成安全展示文件名，对象存储层还会再次生成唯一对象键。 */
    private String safeName(String original) {
        String value = original == null || original.isBlank() ? "document" : original.replace('\\', '/');
        value = value.substring(value.lastIndexOf('/') + 1).replaceAll("[^\\p{L}\\p{Nd}._-]", "_");
        return value.length() <= 255 ? value : value.substring(value.length() - 255);
    }

    /** 限制错误信息长度，避免把对象路径或大段响应写入数据库。 */
    private String safeError(Exception ex) {
        String message = ex.getMessage();
        if (message == null || message.isBlank()) {
            return ex.getClass().getSimpleName();
        }
        return message.length() <= 500 ? message : message.substring(0, 500);
    }

    /** 重复对象或补偿清理失败时保留原业务结果，仅记录带追踪信息的告警。 */
    private void deleteBestEffort(CallContext context, String objectKey) {
        try {
            storage.delete(objectKey);
        } catch (Exception ex) {
            LOGGER.warn("文档对象清理失败 traceId={} objectKey={}", context.traceId(), objectKey, ex);
        }
    }

    /** 从内部响应安全读取数字，并兼容安全 Long 序列化产生的字符串。 */
    private long number(Object value) {
        return JsonNumbers.longValue(value);
    }

    /**
     * 上传暂存文件。
     *
     * @param file 原始文件
     * @param original 安全文件名
     * @param extension 大写扩展名
     * @param stored 已存储对象元数据
     * @param assignedDocId 事务首次执行时关联的文档 ID，幂等命中时为空
     */
    private static final class PendingFile {
        /** 原始上传文件。 */
        private final MultipartFile file;
        /** 安全文件名。 */
        private final String original;
        /** 扩展名。 */
        private final String extension;
        /** 存储对象。 */
        private final DocumentStorageService.StoredFile stored;
        /** 本次事务分配的文档 ID。 */
        private Long assignedDocId;

        /** 创建暂存记录。 */
        private PendingFile(MultipartFile file, String original, String extension,
                            DocumentStorageService.StoredFile stored) {
            this.file = file;
            this.original = original;
            this.extension = extension;
            this.stored = stored;
        }

        /** 返回原始文件。 */
        private MultipartFile file() {
            return file;
        }

        /** 返回安全文件名。 */
        private String original() {
            return original;
        }

        /** 返回扩展名。 */
        private String extension() {
            return extension;
        }

        /** 返回对象元数据。 */
        private DocumentStorageService.StoredFile stored() {
            return stored;
        }

        /** 返回关联文档 ID。 */
        private Long assignedDocId() {
            return assignedDocId;
        }

        /** 记录关联文档 ID。 */
        private void assign(long docId) {
            this.assignedDocId = docId;
        }
    }

    /**
     * 待写入切片。
     *
     * @param content 正文
     * @param page 来源页
     * @param section 来源章节
     */
    private record IndexChunk(String content, int page, String section) {
    }

    /** 调度状态读取失败专用异常，确保不会被误记为文档内容解析失败。 */
    private static final class WorkflowStateUnavailableException extends RuntimeException {
        /** 保留底层依赖错误供服务日志诊断。 */
        private WorkflowStateUnavailableException(RuntimeException cause) {
            super(cause);
        }
    }
}
