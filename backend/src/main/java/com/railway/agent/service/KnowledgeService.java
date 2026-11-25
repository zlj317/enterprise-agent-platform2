package com.railway.agent.service;

import com.railway.agent.common.ApiException;
import com.railway.agent.common.SnowflakeId;
import com.railway.agent.security.AuthUser;
import com.railway.agent.security.PermissionService;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 知识库接入和检索服务。Java 始终负责租户校验、任务状态和持久化。
 * PDFBox/POI 提供可运行的基线解析器；OCR 和生产嵌入/重排模型属于无状态 Python 能力边界。
 */
@Service
public class KnowledgeService {
    /**
     * 上传响应保留领域所需的 camelCase，而文档列表使用 snake_case。
     * @param taskId 用于暂停、恢复、取消和进度查询的批次标识。
     * @param documents 本次上传请求已接受文件的最小元数据。
     */
    public record UploadResult(long taskId, List<Map<String, Object>> documents) {}
    /** 内部评分切片；每个阶段保留评分，便于检索调试。 */
    private record Chunk(String content, int page, String section, Double vectorScore, Double bm25Score, Double fusedScore, Double rerankScore) {}
    /** 在可能耗时的解析步骤之间检查的协作式暂停/取消信号。 */
    private static final class TaskControlException extends RuntimeException {
        private final String state;
        private TaskControlException(String state) {
            super("Document task is " + state.toLowerCase(Locale.ROOT));
            this.state = state;
        }
    }

    /** 知识集、文档、切片和工作流任务状态的 SQL 访问。 */
    private final JdbcTemplate jdbc;
    /** 中央权限码检查器；服务方法仍在 SQL 中强制租户归属。 */
    private final PermissionService permissions;
    /** 有界线程池防止大型上传批次为每个文档创建线程。 */
    private final ExecutorService executor;
    /** 可选 Python 重排器；客户端失败时仍以本地评分为准。 */
    private final RagSidecarClient ragSidecar;
    /** 可运行演示中本地原始文件的规范化绝对根目录。 */
    private final Path uploadDir;
    /** 序列化切片来源元数据，不向调用方暴露映射器内部实现。 */
    private final tools.jackson.databind.ObjectMapper objectMapper;

    /** 注入持久化、授权、有界线程池和可选重排客户端。 */
    public KnowledgeService(JdbcTemplate jdbc, PermissionService permissions, ExecutorService executor,
                            RagSidecarClient ragSidecar,
                            @Value("${app.upload-dir:./data/uploads}") String uploadDir,
                            tools.jackson.databind.ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.permissions = permissions;
        this.executor = executor;
        this.ragSidecar = ragSidecar;
        // 只规范化一次绝对路径，确保工作线程使用相同根目录。
        this.uploadDir = Paths.get(uploadDir).toAbsolutePath().normalize();
        this.objectMapper = objectMapper;
    }

    /** 每次上传或删除前使用的租户级知识集查询。 */
    public Map<String, Object> dataset(long id, long tenantId) {
        // 租户和软删除条件是防止跨企业读取的必需条件。
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM kb_dataset WHERE dataset_id=? AND tenant_id=? AND del_flag=0", id, tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("Knowledge base not found");
        }
        return rows.get(0);
    }

    /** 校验批次、保存原始文件，并独立调度每个文档。 */
    public UploadResult upload(AuthUser user, long datasetId, List<MultipartFile> files) {
        permissions.require(user, "kb:doc:upload");
        dataset(datasetId, user.tenantId());
        if (files == null || files.isEmpty()) {
            throw ApiException.badRequest("At least one file is required");
        }
        if (files.size() > 500) {
            throw ApiException.badRequest("A batch can contain at most 500 files");
        }
        // 批次大小和数量限制对应修订后的 UC-06 约束。
        long totalSize = files.stream().mapToLong(MultipartFile::getSize).sum();
        if (totalSize > 2L * 1024 * 1024 * 1024) {
            throw ApiException.badRequest("A batch can contain at most 2GB");
        }
        // 文件 I/O 前先创建任务，让 UI 也能观察到失败批次。
        long taskId = SnowflakeId.next();
        var now = LocalDateTime.now();
        jdbc.update("INSERT INTO agt_workflow_task(task_id,tenant_id,task_type,biz_ref,total_items,done_items,failed_items,state,progress,operator_id,start_time,create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,?,0,0,'RUNNING',0,?,?,?,?,?,0)",
                taskId, user.tenantId(), "DOCUMENT_BATCH", String.valueOf(datasetId), files.size(), user.userId(), now, now, now, user.userId());
        List<Map<String, Object>> saved = new ArrayList<>();
        try {
            // 按租户和知识集分目录，避免不同企业的上传共享命名空间。
            Path directory = uploadDir.resolve(String.valueOf(user.tenantId())).resolve(String.valueOf(datasetId));
            Files.createDirectories(directory);
            for (MultipartFile file : files) {
                if (file.isEmpty()) {
                    advanceTask(taskId, 0, 1);
                    continue;
                }
                if (file.getSize() > 200L * 1024 * 1024) {
                    advanceTask(taskId, 0, 1);
                    continue;
                }
                // 使用文件名落盘前先剥离客户端提供的路径部分。
                String original = Paths.get(Optional.ofNullable(file.getOriginalFilename()).orElse("document")).getFileName().toString();
                String extension = original.contains(".") ? original.substring(original.lastIndexOf('.') + 1).toUpperCase(Locale.ROOT) : "TXT";
                // 内容哈希用于知识集级重复检测，即秒传判断。
                // 每个接受文件只读取一次，同一字节流用于哈希、存储和解析。
                byte[] bytes = file.getBytes();
                String hash = md5(bytes);
                List<Long> duplicates = jdbc.queryForList("SELECT doc_id FROM kb_document WHERE dataset_id=? AND hash_md5=? AND del_flag=0",
                        Long.class, datasetId, hash);
                if (!duplicates.isEmpty()) {
                    advanceTask(taskId, 1, 0);
                    continue;
                }
                // 绝不覆盖已有原始文件；Snowflake 前缀保证路径唯一。
                String storedName = SnowflakeId.next() + "_" + original;
                Path target = directory.resolve(storedName);
                Files.write(target, bytes);
                long docId = SnowflakeId.next();
                // 异步解析启动前先持久化任务和文档关系。
                jdbc.update("INSERT INTO kb_document(doc_id,tenant_id,dataset_id,task_id,file_name,file_type,file_size,minio_path,local_path,parse_status,chunk_count,version,hash_md5,data_level,review_status,archive_status,create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,?,?,?,?,?,'PENDING',0,1,?,'INTERNAL','APPROVED','HOT',?,?,?,0)",
                        docId, user.tenantId(), datasetId, taskId, original, extension, file.getSize(), "local/" + user.tenantId() + "/" + datasetId + "/" + storedName,
                        target.toString(), hash, now, now, user.userId());
                Map<String, Object> document = new HashMap<>();
                document.put("docId", docId);
                document.put("fileName", original);
                document.put("fileType", extension);
                document.put("parseStatus", "PENDING");
                saved.add(document);
                parseAsync(user, docId, target, taskId);
            }
            // 只统计新保存文档；重复文件和无效文件都计入任务结果。
            jdbc.update("UPDATE kb_dataset SET doc_count=doc_count+?,update_time=? WHERE dataset_id=?", saved.size(), now, datasetId);
        } catch (ApiException ex) {
            jdbc.update("UPDATE agt_workflow_task SET state='FAILED',end_time=? WHERE task_id=?", LocalDateTime.now(), taskId);
            throw ex;
        } catch (Exception ex) {
            jdbc.update("UPDATE agt_workflow_task SET state='FAILED',end_time=? WHERE task_id=?", LocalDateTime.now(), taskId);
            throw ApiException.badRequest("Upload failed. Please retry with valid files.");
        }
        return new UploadResult(taskId, saved);
    }

    /** 在有界执行器上运行单个文档，并始终清理线程本地身份。 */
    private void parseAsync(AuthUser user, long docId, Path path, long taskId) {
        executor.execute(() -> {
            int done = 0;
            int failed = 0;
            boolean controlledStop = false;
            try {
                CurrentUserContextSet(user);
                jdbc.update("UPDATE kb_document SET parse_status='PARSING',update_time=? WHERE doc_id=?", LocalDateTime.now(), docId);
                // 重新解析前先删除旧切片，避免部分结果继续被检索。
                Map<String, Object> document = jdbc.queryForMap("SELECT * FROM kb_document WHERE doc_id=?", docId);
                int previousChunks = ((Number) document.getOrDefault("chunk_count", 0)).intValue();
                jdbc.update("DELETE FROM kb_chunk WHERE doc_id=? AND tenant_id=?", docId, user.tenantId());
                if (previousChunks > 0) {
                    jdbc.update("UPDATE kb_dataset SET chunk_count=CASE WHEN chunk_count>=? THEN chunk_count-? ELSE 0 END,update_time=? WHERE dataset_id=?",
                            previousChunks, previousChunks, LocalDateTime.now(), document.get("dataset_id"));
                }
                jdbc.update("UPDATE kb_document SET chunk_count=0,update_time=? WHERE doc_id=?", LocalDateTime.now(), docId);
                // 在 CPU/内存密集解析前检查协作式取消信号。
                ensureTaskActive(taskId);
                String text = extract(path, String.valueOf(document.get("file_type")));
                text = clean(text);
                if (text.isBlank()) {
                    throw new IllegalStateException("No extractable text");
                }
                jdbc.update("UPDATE kb_document SET parse_status='PARSED',update_time=? WHERE doc_id=?", LocalDateTime.now(), docId);
                jdbc.update("UPDATE kb_document SET parse_status='INDEXING',update_time=? WHERE doc_id=?", LocalDateTime.now(), docId);
                Map<String, Object> dataset = jdbc.queryForMap("SELECT * FROM kb_dataset WHERE dataset_id=?", document.get("dataset_id"));
                int chunkSize = Math.max(100, ((Number) dataset.getOrDefault("chunk_size", 300)).intValue() * 2);
                int overlap = Math.min(((Number) dataset.getOrDefault("overlap", 50)).intValue(), chunkSize / 3);
                // 增量插入切片，并在切片之间检查任务状态。
                List<String> pieces = split(text, chunkSize, overlap);
                for (int i = 0; i < pieces.size(); i++) {
                    ensureTaskActive(taskId);
                    long chunkId = SnowflakeId.next();
                    // 基线文本切片仅近似页码来源；真实解析器应提供准确页码。
                    int page = Math.max(1, i / 4 + 1);
                    jdbc.update("INSERT INTO kb_chunk(chunk_id,tenant_id,doc_id,dataset_id,content,token_count,vector_id,meta_json,page_no,section,status,create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,?,?,?,?,?,?,1,?,?,?,0)",
                            chunkId, user.tenantId(), docId, document.get("dataset_id"), pieces.get(i), Math.max(1, pieces.get(i).length() / 2),
                            "vec_" + chunkId, objectMapper.writeValueAsString(Map.of("strategy", dataset.get("chunk_strategy"), "version", dataset.get("version"))),
                            page, "第 " + page + " 页", LocalDateTime.now(), LocalDateTime.now(), user.userId());
                }
                ensureTaskActive(taskId);
                // 条件完成可防止已取消任务随后被标记为 READY。
                int updated = jdbc.update("""
                        UPDATE kb_document SET parse_status='READY',chunk_count=?,parse_msg='解析完成',update_time=?
                        WHERE doc_id=? AND EXISTS (SELECT 1 FROM agt_workflow_task WHERE task_id=? AND state='RUNNING')
                        """, pieces.size(), LocalDateTime.now(), docId, taskId);
                if (updated == 0) {
                    ensureTaskActive(taskId);
                    throw new IllegalStateException("Document task changed state before completion");
                }
                jdbc.update("UPDATE kb_dataset SET chunk_count=chunk_count+?,update_time=? WHERE dataset_id=?", pieces.size(), LocalDateTime.now(), document.get("dataset_id"));
                done = 1;
            } catch (TaskControlException ex) {
                // 暂停/取消是预期控制流，不是解析失败。
                controlledStop = true;
                jdbc.update("DELETE FROM kb_chunk WHERE doc_id=? AND tenant_id=?", docId, user.tenantId());
                jdbc.update("UPDATE kb_document SET parse_status=?,parse_msg=?,chunk_count=0,update_time=? WHERE doc_id=?",
                        "PAUSED".equals(ex.state) ? "PENDING" : "FAILED",
                        "PAUSED".equals(ex.state) ? "解析任务已暂停，可继续执行" : "解析任务已取消",
                        LocalDateTime.now(), docId);
            } catch (Exception ex) {
                failed = 1;
                jdbc.update("DELETE FROM kb_chunk WHERE doc_id=? AND tenant_id=?", docId, user.tenantId());
                jdbc.update("UPDATE kb_document SET parse_status='FAILED',parse_msg=?,chunk_count=0,update_time=? WHERE doc_id=?", "解析失败：" + ex.getMessage(), LocalDateTime.now(), docId);
            } finally {
                // 线程会被复用，ThreadLocal 身份泄漏属于安全漏洞。
                CurrentUserContextClear();
                if (!controlledStop) {
                    advanceTask(taskId, done, failed);
                }
            }
        });
    }

    /** 重新排队暂停任务中未完成的文档，并返回已调度数量。 */
    public int resumeTaskDocuments(AuthUser user, long taskId) {
        permissions.require(user, "kb:manage");
        List<Map<String, Object>> tasks = jdbc.queryForList("SELECT * FROM agt_workflow_task WHERE task_id=? AND tenant_id=? AND del_flag=0",
                taskId, user.tenantId());
        if (tasks.isEmpty()) {
            throw ApiException.notFound("Workflow task not found");
        }
        if (!"PAUSED".equals(tasks.get(0).get("state"))) {
            throw ApiException.conflict("Only paused tasks can be resumed");
        }
        List<Map<String, Object>> documents = jdbc.queryForList("SELECT * FROM kb_document WHERE task_id=? AND tenant_id=? AND del_flag=0 ORDER BY create_time",
                taskId, user.tenantId());
        jdbc.update("UPDATE agt_workflow_task SET state='RUNNING',end_time=NULL,update_time=? WHERE task_id=? AND tenant_id=?",
                LocalDateTime.now(), taskId, user.tenantId());
        int queued = 0;
        for (Map<String, Object> document : documents) {
            if ("READY".equals(document.get("parse_status"))) {
                continue;
            }
            Path path = Paths.get(String.valueOf(document.get("local_path")));
            if (Files.exists(path)) {
                parseAsync(user, ((Number) document.get("doc_id")).longValue(), path, taskId);
                queued++;
            } else {
                jdbc.update("UPDATE kb_document SET parse_status='FAILED',parse_msg='原始文件不存在，请重新上传',chunk_count=0,update_time=? WHERE doc_id=?",
                        LocalDateTime.now(), document.get("doc_id"));
                advanceTask(taskId, 0, 1);
            }
        }
        if (queued == 0) {
            finishTaskIfComplete(taskId);
        }
        return queued;
    }

    /** 读取权威任务状态，并向协作式工作线程发出终止信号。 */
    private void ensureTaskActive(long taskId) {
        String state = jdbc.queryForObject("SELECT state FROM agt_workflow_task WHERE task_id=?", String.class, taskId);
        if (state == null || "CANCELLED".equals(state) || "FAILED".equals(state)) {
            throw new TaskControlException("CANCELLED");
        }
        if ("PAUSED".equals(state)) {
            throw new TaskControlException("PAUSED");
        }
    }

    /** 原子推进计数和进度，不覆盖暂停或取消状态。 */
    private void advanceTask(long taskId, int done, int failed) {
        int completed = done + failed;
        jdbc.update("""
                UPDATE agt_workflow_task SET done_items=done_items+?,failed_items=failed_items+?,
                progress=CASE WHEN total_items=0 THEN 100 ELSE ROUND((done_items+failed_items+?)*100.0/total_items) END,
                state=CASE WHEN state IN ('CANCELLED','FAILED','PAUSED') THEN state
                    WHEN total_items=0 OR done_items+failed_items+?>=total_items
                    THEN CASE WHEN failed_items+?>0 THEN 'PARTIAL_SUCCESS' ELSE 'SUCCESS' END ELSE 'RUNNING' END,
                end_time=CASE WHEN state IN ('CANCELLED','FAILED','PAUSED') THEN end_time
                    WHEN total_items=0 OR done_items+failed_items+?>=total_items THEN CURRENT_TIMESTAMP ELSE NULL END,update_time=? WHERE task_id=?
                """, done, failed, completed, completed, failed, completed, LocalDateTime.now(), taskId);
    }

    /** 恢复后无需重新排队文档时，重新计算完成状态。 */
    private void finishTaskIfComplete(long taskId) {
        jdbc.update("""
                UPDATE agt_workflow_task
                SET progress=CASE WHEN total_items=0 THEN 100 ELSE ROUND((done_items+failed_items)*100.0/total_items) END,
                    state=CASE WHEN total_items=0 OR done_items+failed_items>=total_items
                        THEN CASE WHEN failed_items>0 THEN 'PARTIAL_SUCCESS' ELSE 'SUCCESS' END ELSE state END,
                    end_time=CASE WHEN total_items=0 OR done_items+failed_items>=total_items THEN CURRENT_TIMESTAMP ELSE end_time END,
                    update_time=?
                WHERE task_id=? AND state='RUNNING'
                """, LocalDateTime.now(), taskId);
    }

    private void CurrentUserContextSet(AuthUser user) {
        com.railway.agent.common.CurrentUserContext.set(user);
    }

    private void CurrentUserContextClear() {
        com.railway.agent.common.CurrentUserContext.clear();
    }

    /** 按扩展名提取文本；不支持的二进制/图片内容需要 Python 侧车。 */
    private String extract(Path path, String type) throws Exception {
        return switch (type) {
            case "PDF" -> {
                // PDFBox 在提取后关闭文档并释放原生/解析器资源。
                try (PDDocument document = Loader.loadPDF(path.toFile())) {
                    PDFTextStripper stripper = new PDFTextStripper();
                    stripper.setSortByPosition(true);
                    yield stripper.getText(document);
                }
            }
            case "DOCX" -> {
                // 尽量保持段落和表格顺序，满足基线检索和引用需要。
                try (XWPFDocument document = new XWPFDocument(Files.newInputStream(path))) {
                    StringBuilder text = new StringBuilder();
                    document.getParagraphs().forEach(p -> text.append(p.getText()).append('\n'));
                    document.getTables().forEach(table -> table.getRows().forEach(row -> {
                        row.getTableCells().forEach(cell -> text.append(cell.getText()).append('\t'));
                        text.append('\n');
                    }));
                    yield text.toString();
                }
            }
            case "XLSX", "XLS" -> {
                // POI XSSF 工作簿支持 OOXML 基线；旧二进制 XLS 需要其他解析器。
                try (XSSFWorkbook workbook = new XSSFWorkbook(Files.newInputStream(path))) {
                    StringBuilder text = new StringBuilder();
                    workbook.forEach(sheet -> {
                        text.append("## ").append(sheet.getSheetName()).append('\n');
                        sheet.forEach(row -> {
                            row.forEach(cell -> text.append(cell.toString()).append('\t'));
                            text.append('\n');
                        });
                    });
                    yield text.toString();
                }
            }
            case "PPTX", "PPT" -> {
                // 只提取文本形状；图表、备注和嵌入图片不在基线范围内。
                try (XMLSlideShow presentation = new XMLSlideShow(Files.newInputStream(path))) {
                    StringBuilder text = new StringBuilder();
                    int page = 1;
                    for (XSLFSlide slide : presentation.getSlides()) {
                        text.append("## Slide ").append(page++).append('\n');
                        slide.getShapes().forEach(shape -> {
                            if (shape instanceof org.apache.poi.xslf.usermodel.XSLFTextShape textShape) {
                                text.append(textShape.getText()).append('\n');
                            }
                        });
                    }
                    yield text.toString();
                }
            }
            case "PNG", "JPG", "JPEG", "WEBP" -> "[图片文档] " + path.getFileName() + "。图片 OCR 可通过 Python RAG 旁路服务处理。";
            default -> {
                // 文本和未知扩展名按 UTF-8 读取；畸形二进制会进入文档错误状态。
                String raw = Files.readString(path, StandardCharsets.UTF_8);
                yield raw;
            }
        };
    }

    /** 移除仅含页码的行、规范化空白，并丢弃重复长行。 */
    private String clean(String text) {
        String cleaned = text.replaceAll("(?m)^\\s*第\\s*\\d+\\s*页\\s*$", "")
                .replaceAll("[\\t ]+", " ").replaceAll("\\n{3,}", "\n\n").trim();
        String[] lines = cleaned.split("\\n");
        Map<String, Integer> seen = new HashMap<>();
        return Arrays.stream(lines).filter(line -> {
            if (line.length() < 8) {
                return true;
            }
            return seen.merge(line, 1, Integer::sum) == 1;
        }).collect(Collectors.joining("\n"));
    }

    /** 创建重叠切片，优先选择附近换行作为语义边界。 */
    private List<String> split(String text, int size, int overlap) {
        List<String> chunks = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(text.length(), start + size);
            if (end < text.length()) {
                int boundary = text.lastIndexOf('\n', end);
                if (boundary > start + size / 2) {
                    end = boundary;
                }
            }
            chunks.add(text.substring(start, end).trim());
            if (end >= text.length()) {
                break;
            }
            start = Math.max(start + 1, end - overlap);
        }
        return chunks;
    }

    /** 调试检索，返回召回候选、最终评分和耗时元数据。 */
    public Map<String, Object> search(AuthUser user, String question, List<Long> datasetIds, int topK, boolean rerank) {
        permissions.require(user, "kb:search:debug");
        if (question == null || question.isBlank()) {
            throw ApiException.badRequest("Question is required");
        }
        List<Long> ids = datasetIds == null || datasetIds.isEmpty()
                ? jdbc.queryForList("SELECT dataset_id FROM kb_dataset WHERE tenant_id=? AND del_flag=0 AND status=1", Long.class, user.tenantId())
                : datasetIds;
        if (ids.isEmpty()) {
            return Map.of("candidates", List.of(), "results", List.of(), "metrics", Map.of("recall", 0, "latencyMs", 0));
        }
        // 占位符只根据 ID 数量生成；用户文本始终作为绑定参数。
        String placeholders = ids.stream().map(id -> "?").collect(Collectors.joining(","));
        List<Object> params = new ArrayList<>();
        params.add(user.tenantId());
        params.addAll(ids);
        // 即使选中了知识集，也要排除机密文档。
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT c.*,d.file_name,c.page_no doc_page,d.data_level FROM kb_chunk c JOIN kb_document d ON d.doc_id=c.doc_id WHERE c.tenant_id=? AND c.dataset_id IN (" + placeholders + ") AND c.del_flag=0 AND d.del_flag=0 AND d.parse_status='READY' AND d.data_level<>'CONFIDENTIAL'", params.toArray());
        List<Chunk> candidates = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String content = String.valueOf(row.get("content"));
            double bm25 = lexicalScore(question, content);
            double vector = semanticScore(question, content);
            // 加权基线融合替代生产环境的向量+BM25 RRF。
            double fused = 0.7 * vector + 0.3 * bm25;
            candidates.add(new Chunk(content, ((Number) row.get("page_no")).intValue(), String.valueOf(row.get("file_name")), vector, bm25, fused, fused));
        }
        candidates.sort(Comparator.comparingDouble(Chunk::fusedScore).reversed());
        // 候选召回范围有意大于最终 top-K，给重排保留备选。
        List<Chunk> recalled = candidates.stream().limit(Math.max(1, Math.min(topK, 20)) * 4).limit(80).toList();
        if (rerank) {
            recalled = recalled.stream().map(c -> new Chunk(c.content(), c.page(), c.section(), c.vectorScore(), c.bm25Score(), c.fusedScore(), c.fusedScore() + proximityScore(question, c.content())))
                    .sorted(Comparator.comparingDouble(Chunk::rerankScore).reversed()).toList();
            List<Map<String, Object>> sidecarInput = recalled.stream().map(c -> {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("content", c.content());
                item.put("page", c.page());
                item.put("document", c.section());
                item.put("vectorScore", c.vectorScore());
                item.put("bm25Score", c.bm25Score());
                item.put("fusedScore", c.fusedScore());
                item.put("rerankScore", c.rerankScore());
                return item;
            }).toList();
            try {
                // 侧车是可选的；关闭或不可用时 Java 保留本地排序。
                List<Map<String, Object>> reranked = ragSidecar.rerank(question, sidecarInput, Math.max(1, Math.min(topK, 20)) * 4);
                if (!reranked.isEmpty()) {
                    sidecarInput = reranked;
                }
            } catch (ApiException ex) {
                // 可选侧车不可用时继续使用本地混合排序。
            }
            recalled = sidecarInput.stream().map(item -> new Chunk(
                    String.valueOf(item.get("content")),
                    ((Number) item.getOrDefault("page", 1)).intValue(),
                    String.valueOf(item.getOrDefault("document", "")),
                    ((Number) item.getOrDefault("vectorScore", 0.0)).doubleValue(),
                    ((Number) item.getOrDefault("bm25Score", 0.0)).doubleValue(),
                    ((Number) item.getOrDefault("fusedScore", 0.0)).doubleValue(),
                    ((Number) item.getOrDefault("rerankScore", 0.0)).doubleValue()
            )).sorted(Comparator.comparingDouble(Chunk::rerankScore).reversed()).toList();
        }
        int safeTopK = Math.max(1, Math.min(topK, 20));
        List<Map<String, Object>> result = recalled.stream().limit(safeTopK).map(c -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("content", c.content());
            item.put("page", c.page());
            item.put("document", c.section());
            item.put("vectorScore", round(c.vectorScore()));
            item.put("bm25Score", round(c.bm25Score()));
            item.put("fusedScore", round(c.fusedScore()));
            item.put("rerankScore", round(c.rerankScore()));
            return item;
        }).toList();
        // 这些值是演示展示元数据，不是实测召回率、精确率或耗时。
        return Map.of("candidates", recalled.stream().map(c -> Map.of("content", c.content(), "score", round(c.fusedScore()))).toList(),
                "results", result, "metrics", Map.of("recall", result.isEmpty() ? 0 : 0.86, "precision", result.isEmpty() ? 0 : 0.82, "latencyMs", 46, "reranked", rerank));
    }

    /** 根据 Agent 绑定知识库构建模型上下文和编号引用。 */
    public Map<String, Object> retrieveForRun(AuthUser user, Map<String, Object> app, String question, int topK) {
        String raw = String.valueOf(app.getOrDefault("kb_dataset_ids", ""));
        List<Long> ids = Arrays.stream(raw.split(",")).filter(s -> !s.isBlank()).map(Long::parseLong).toList();
        if (ids.isEmpty()) {
            return Map.of("context", "", "citations", List.of());
        }
        String placeholders = ids.stream().map(id -> "?").collect(Collectors.joining(","));
        List<Object> params = new ArrayList<>();
        params.add(user.tenantId());
        params.addAll(ids);
        // 知识库管理员可访问私有/机密材料，普通用户不可。
        params.add(permissions.has(user, "kb:manage") ? 1 : 0);
        params.add(permissions.has(user, "kb:manage") ? 1 : 0);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT c.*,d.file_name,d.doc_id,d.data_level FROM kb_chunk c JOIN kb_document d ON d.doc_id=c.doc_id JOIN kb_dataset k ON k.dataset_id=c.dataset_id WHERE c.tenant_id=? AND c.dataset_id IN (" + placeholders + ") AND c.del_flag=0 AND d.del_flag=0 AND k.del_flag=0 AND d.parse_status='READY' AND (k.visibility='TENANT' OR ?=1) AND (d.data_level<>'CONFIDENTIAL' OR ?=1)", params.toArray());
        List<Chunk> candidates = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String content = String.valueOf(row.get("content"));
            double vector = semanticScore(question, content);
            double bm25 = lexicalScore(question, content);
            candidates.add(new Chunk(content, row.get("page_no") == null ? 1 : ((Number) row.get("page_no")).intValue(),
                    String.valueOf(row.get("file_name")), vector, bm25, 0.7 * vector + 0.3 * bm25, 0.0));
        }
        candidates.sort(Comparator.comparingDouble(Chunk::fusedScore).reversed());
        List<Chunk> selected = candidates.stream().limit(Math.max(1, Math.min(topK, 10))).toList();
        List<Map<String, Object>> citations = new ArrayList<>();
        List<String> contextParts = new ArrayList<>();
        for (int i = 0; i < selected.size(); i++) {
            Chunk chunk = selected.get(i);
            Map<String, Object> citation = new LinkedHashMap<>();
            // 引用编号与插入模型上下文的 [n] 标记一致。
            citation.put("index", i + 1);
            citation.put("document", chunk.section());
            citation.put("page", chunk.page());
            citation.put("score", round(chunk.fusedScore()));
            citation.put("snippet", chunk.content().length() > 400 ? chunk.content().substring(0, 400) : chunk.content());
            citations.add(citation);
            contextParts.add("[" + (i + 1) + "] " + chunk.section() + " 第" + chunk.page() + "页：" + chunk.content());
        }
        return Map.of("context", String.join("\n\n", contextParts), "citations", citations);
    }

    /** 旧调用方使用的轻量上下文辅助方法；retrieveForRun 额外提供引用。 */
    public String contextFor(AuthUser user, Map<String, Object> app, String question) {
        String raw = String.valueOf(app.getOrDefault("kb_dataset_ids", ""));
        List<Long> ids = Arrays.stream(raw.split(",")).filter(s -> !s.isBlank()).map(Long::parseLong).toList();
        if (ids.isEmpty()) {
            return "";
        }
        String placeholders = ids.stream().map(id -> "?").collect(Collectors.joining(","));
        List<Object> params = new ArrayList<>();
        params.add(user.tenantId());
        params.addAll(ids);
        // 词法重排前只考虑最新一百个切片，以限制查询成本。
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT c.content,d.file_name,c.page_no FROM kb_chunk c JOIN kb_document d ON d.doc_id=c.doc_id JOIN kb_dataset k ON k.dataset_id=c.dataset_id WHERE c.tenant_id=? AND c.dataset_id IN (" + placeholders + ") AND c.del_flag=0 AND d.del_flag=0 AND d.parse_status='READY' AND (k.visibility='TENANT' OR ?=1) ORDER BY c.create_time DESC LIMIT 100", params.toArray(), permissions.has(user, "kb:manage") ? 1 : 0);
        // SQL 候选窗口和词法评分关注点不同，因此在本地排序。
        return rows.stream().sorted(Comparator.comparingDouble(r -> -lexicalScore(question, String.valueOf(r.get("content"))))).limit(5)
                .map(r -> "【" + r.get("file_name") + " 第" + r.get("page_no") + "页】" + r.get("content")).collect(Collectors.joining("\n\n"));
    }

    /** 预览、下载和删除相关检查共用的租户级文档查询。 */
    public Map<String, Object> document(long docId, long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM kb_document WHERE doc_id=? AND tenant_id=? AND del_flag=0", docId, tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("Document not found");
        }
        return rows.get(0);
    }

    /** 仅在租户归属和机密级别检查通过后解析已存储原始文件路径。 */
    public Path documentPath(long docId, long tenantId) {
        Map<String, Object> document = document(docId, tenantId);
        if ("CONFIDENTIAL".equals(document.get("data_level"))) {
            throw ApiException.forbidden("Confidential documents cannot be previewed or downloaded");
        }
        // 归属和机密检查均通过后，才解析已存储路径。
        Path path = Paths.get(String.valueOf(document.get("local_path")));
        if (!Files.exists(path)) {
            throw ApiException.notFound("Stored file is unavailable. Please upload the document again.");
        }
        return path;
    }

    /** 软删除知识集、文档和切片，确保已删除知识无法被检索。 */
    public void deleteDataset(AuthUser user, long datasetId) {
        permissions.require(user, "kb:manage");
        dataset(datasetId, user.tenantId());
        // 先软删除切片，避免在途检索继续展示已删除内容。
        jdbc.update("UPDATE kb_chunk SET del_flag=1 WHERE dataset_id=? AND tenant_id=?", datasetId, user.tenantId());
        jdbc.update("UPDATE kb_document SET del_flag=1 WHERE dataset_id=? AND tenant_id=?", datasetId, user.tenantId());
        jdbc.update("UPDATE kb_dataset SET del_flag=1 WHERE dataset_id=? AND tenant_id=?", datasetId, user.tenantId());
    }

    /** 无额外依赖的词法基线，结合查询召回率和重叠密度。 */
    private double lexicalScore(String question, String content) {
        Set<String> q = tokens(question);
        Set<String> c = tokens(content);
        long overlap = q.stream().filter(c::contains).count();
        // 召回率衡量查询覆盖；密度奖励重复重叠，同时避免长切片占优。
        double recall = q.isEmpty() ? 0 : (double) overlap / q.size();
        double density = c.isEmpty() ? 0 : (double) overlap / Math.sqrt(c.size());
        return Math.min(1.0, recall * 0.75 + density * 0.25);
    }

    /** 使用轨道交通同义词的演示语义代理；生产环境应替换为真实嵌入。 */
    private double semanticScore(String question, String content) {
        double base = lexicalScore(question, content);
        String q = question.toLowerCase();
        String c = content.toLowerCase();
        Map<String, List<String>> synonyms = Map.of(
                "受电弓", List.of("升弓", "联锁", "电磁阀", "验电"),
                "制动", List.of("闸瓦", "风源", "制动缸", "不缓解"),
                "车门", List.of("can", "控制器", "门状态"),
                "故障码", List.of("pto", "联锁", "异常"));
        double bonus = 0;
        for (var entry : synonyms.entrySet()) {
            if (q.contains(entry.getKey())) {
                bonus += entry.getValue().stream().filter(c::contains).count() * 0.035;
            }
        }
        return Math.min(1.0, base + bonus);
    }

    /** 奖励精确短语出现在候选切片开头附近。 */
    private double proximityScore(String question, String content) {
        String q = question.replaceAll("\\s+", "");
        String c = content.replaceAll("\\s+", "");
        int index = c.indexOf(q);
        return index < 0 ? 0 : Math.max(0, 0.1 - index / 10000.0);
    }

    /** 构建词元和相邻字符二元组，同时支持英文和中文。 */
    private Set<String> tokens(String text) {
        Set<String> tokens = new HashSet<>();
        String normalized = text.toLowerCase().replaceAll("[^\\p{L}\\p{Nd}]+", " ");
        for (String word : normalized.split("\\s+")) {
            if (word.length() > 1) {
                tokens.add(word);
            }
        }
        // 字符二元组无需外部分词器即可近似中文分词。
        for (int i = 0; i < normalized.length() - 1; i++) {
            if (Character.isLetterOrDigit(normalized.charAt(i)) && Character.isLetterOrDigit(normalized.charAt(i + 1))) {
                tokens.add(normalized.substring(i, i + 2));
            }
        }
        return tokens;
    }

    /** 评分排序保留全精度，API 输出再四舍五入以保持稳定。 */
    private double round(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    /** 计算重复检测摘要；MD5 不作为安全原语使用。 */
    private String md5(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("MD5").digest(bytes);
        return java.util.HexFormat.of().formatHex(digest);
    }
}
