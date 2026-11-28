package com.railway.agent.rag.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 文档领域仓库；只写 RAG 拥有的知识集、文档和切片，工作流状态通过事件交调度服务。 */
@Repository
public class DocumentRepository {
    /** JDBC 模板。 */
    private final JdbcTemplate jdbc;

    /** 注入 JDBC 模板。 */
    public DocumentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 读取当前租户有效知识集，不存在时返回 null 由服务层转换稳定错误。 */
    public Map<String, Object> dataset(long tenantId, long datasetId) {
        return first("SELECT * FROM kb_dataset WHERE tenant_id=? AND dataset_id=? AND del_flag=0",
                tenantId, datasetId);
    }

    /** 分页读取知识集文档，响应不包含存储对象键。 */
    public List<Map<String, Object>> documents(long tenantId, long datasetId, int page, int size) {
        int safeSize = Math.min(200, Math.max(1, size));
        int offset = (Math.max(1, page) - 1) * safeSize;
        return jdbc.queryForList("""
                SELECT doc_id,dataset_id,task_id,file_name,file_type,file_size,parse_status,parse_msg,
                       chunk_count,data_level,review_status,archive_status,create_time,update_time
                FROM kb_document WHERE tenant_id=? AND dataset_id=? AND del_flag=0
                ORDER BY create_time DESC,doc_id DESC LIMIT ? OFFSET ?
                """, tenantId, datasetId, safeSize, offset);
    }

    /** 按工作流任务读取文档级只读投影，严格限制字段以避免泄露对象存储路径。 */
    public List<Map<String, Object>> taskDocuments(long tenantId, long taskId) {
        return jdbc.queryForList("""
                SELECT doc_id,file_name,file_type,parse_status,parse_msg,chunk_count,create_time,update_time
                FROM kb_document WHERE tenant_id=? AND task_id=? AND del_flag=0
                ORDER BY create_time,doc_id
                """, tenantId, taskId);
    }

    /** 返回知识集最多二百条公开切片，供兼容页面检查分块结果而不暴露内部存储字段。 */
    public List<Map<String, Object>> chunks(long tenantId, long datasetId) {
        return jdbc.queryForList("""
                SELECT chunk_id,doc_id,dataset_id,content,token_count,vector_id,page_no,section,
                       status,create_time,update_time
                FROM kb_chunk WHERE tenant_id=? AND dataset_id=? AND del_flag=0
                ORDER BY create_time,chunk_id LIMIT 200
                """, tenantId, datasetId);
    }

    /** 在同一事务内软删除知识集、文档和切片，并清零不可再展示的聚合计数。 */
    public int[] deleteDataset(long tenantId, long datasetId, LocalDateTime now) {
        int chunks = jdbc.update("""
                UPDATE kb_chunk SET del_flag=1,update_time=?
                WHERE tenant_id=? AND dataset_id=? AND del_flag=0
                """, now, tenantId, datasetId);
        int documents = jdbc.update("""
                UPDATE kb_document SET del_flag=1,update_time=?
                WHERE tenant_id=? AND dataset_id=? AND del_flag=0
                """, now, tenantId, datasetId);
        int datasets = jdbc.update("""
                UPDATE kb_dataset SET del_flag=1,doc_count=0,chunk_count=0,update_time=?
                WHERE tenant_id=? AND dataset_id=? AND del_flag=0
                """, now, tenantId, datasetId);
        return new int[]{chunks, documents, datasets};
    }

    /** 统计知识集有效文档数。 */
    public long countDocuments(long tenantId, long datasetId) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM kb_document WHERE tenant_id=? AND dataset_id=? AND del_flag=0
                """, Long.class, tenantId, datasetId);
        return count == null ? 0 : count;
    }

    /** 读取租户拥有的文档完整存储元数据。 */
    public Map<String, Object> document(long tenantId, long docId) {
        return first("SELECT * FROM kb_document WHERE tenant_id=? AND doc_id=? AND del_flag=0", tenantId, docId);
    }

    /** 按内容摘要查找同知识集已有文档，用于秒传去重。 */
    public Long duplicateDocument(long tenantId, long datasetId, String sha256) {
        List<Long> ids = jdbc.queryForList("""
                SELECT doc_id FROM kb_document WHERE tenant_id=? AND dataset_id=? AND hash_md5=? AND del_flag=0
                """, Long.class, tenantId, datasetId, sha256);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /** 插入等待解析的文档，对象键只保存在服务端字段。 */
    public void insertDocument(long docId, long tenantId, long datasetId, long taskId, String fileName,
                               String fileType, long fileSize, String objectKey, String sha256,
                               long operatorId, LocalDateTime now) {
        jdbc.update("""
                INSERT INTO kb_document(doc_id,tenant_id,dataset_id,task_id,file_name,file_type,file_size,
                minio_path,parse_status,chunk_count,version,hash_md5,data_level,review_status,archive_status,
                create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?,?,?,?,?,'PENDING',0,1,?,'INTERNAL','APPROVED','HOT',?,?,?,0)
                """, docId, tenantId, datasetId, taskId, fileName, fileType, fileSize, objectKey,
                sha256, now, now, operatorId);
    }

    /** 累加知识集新文档数量。 */
    public void incrementDatasetDocuments(long tenantId, long datasetId, int count, LocalDateTime now) {
        if (count > 0) {
            jdbc.update("UPDATE kb_dataset SET doc_count=doc_count+?,update_time=? WHERE tenant_id=? AND dataset_id=?",
                    count, now, tenantId, datasetId);
        }
    }

    /** 查询指定任务中解析失败的文档，供工作流重试事件消费。 */
    public List<Map<String, Object>> failedDocuments(long tenantId, long taskId) {
        return jdbc.queryForList("""
                SELECT doc_id,dataset_id,task_id,file_name,file_type,minio_path,chunk_count,parse_status
                FROM kb_document WHERE tenant_id=? AND task_id=? AND del_flag=0 AND parse_status='FAILED'
                ORDER BY doc_id
                """, tenantId, taskId);
    }

    /** 查询暂停任务中尚未就绪的文档，供恢复事件重新排队。 */
    public List<Map<String, Object>> resumableDocuments(long tenantId, long taskId) {
        return jdbc.queryForList("""
                SELECT doc_id,dataset_id,task_id,file_name,file_type,minio_path,chunk_count,parse_status
                FROM kb_document WHERE tenant_id=? AND task_id=? AND del_flag=0
                  AND parse_status IN ('PENDING','FAILED') ORDER BY doc_id
                """, tenantId, taskId);
    }

    /** 查询取消任务中尚未就绪的文档，用于删除切片和修正知识集计数。 */
    public List<Map<String, Object>> unfinishedDocuments(long tenantId, long taskId) {
        return jdbc.queryForList("""
                SELECT doc_id,dataset_id,chunk_count FROM kb_document
                WHERE tenant_id=? AND task_id=? AND del_flag=0 AND parse_status<>'READY' ORDER BY doc_id
                """, tenantId, taskId);
    }

    /** 删除单个文档的切片；取消和解析失败共用，避免半成品进入检索。 */
    public void deleteChunks(long tenantId, long docId) {
        jdbc.update("DELETE FROM kb_chunk WHERE tenant_id=? AND doc_id=?", tenantId, docId);
    }

    /** 条件把未就绪文档标记为取消失败，不覆盖已经 READY 的文档。 */
    public int markDocumentCancelled(long tenantId, long docId, LocalDateTime now) {
        return jdbc.update("""
                UPDATE kb_document SET parse_status='FAILED',parse_msg='解析任务已取消',chunk_count=0,update_time=?
                WHERE tenant_id=? AND doc_id=? AND del_flag=0 AND parse_status<>'READY'
                """, now, tenantId, docId);
    }

    /** 取消清理后按实际删除切片数修正知识集计数，避免出现负值。 */
    public void decrementDatasetChunks(long tenantId, long datasetId, int count, LocalDateTime now) {
        if (count > 0) {
            jdbc.update("""
                    UPDATE kb_dataset SET chunk_count=CASE WHEN chunk_count>=? THEN chunk_count-? ELSE 0 END,
                    update_time=? WHERE tenant_id=? AND dataset_id=?
                    """, count, count, now, tenantId, datasetId);
        }
    }

    /** 条件把文档标记为解析中，避免同一文档被重复并发处理。 */
    public int markParsing(long tenantId, long docId, LocalDateTime now) {
        return jdbc.update("""
                UPDATE kb_document SET parse_status='PARSING',parse_msg=NULL,update_time=?
                WHERE tenant_id=? AND doc_id=? AND del_flag=0 AND parse_status IN ('PENDING','FAILED')
                """, now, tenantId, docId);
    }

    /** 调度状态依赖不可用时把解析中文档安全退回待处理，不伪造解析失败事实。 */
    public void requeueDocument(long tenantId, long docId, String message, LocalDateTime now) {
        jdbc.update("""
                UPDATE kb_document SET parse_status='PENDING',parse_msg=?,update_time=?
                WHERE tenant_id=? AND doc_id=? AND del_flag=0 AND parse_status='PARSING'
                """, truncate(message, 1000), now, tenantId, docId);
    }

    /** 重新解析前删除旧切片并修正知识集切片计数，防止半成品继续被检索。 */
    public void clearPreviousChunks(long tenantId, long docId, long datasetId, int previousChunks,
                                    LocalDateTime now) {
        jdbc.update("DELETE FROM kb_chunk WHERE tenant_id=? AND doc_id=?", tenantId, docId);
        if (previousChunks > 0) {
            jdbc.update("""
                    UPDATE kb_dataset SET chunk_count=CASE WHEN chunk_count>=? THEN chunk_count-? ELSE 0 END,
                    update_time=? WHERE tenant_id=? AND dataset_id=?
                    """, previousChunks, previousChunks, now, tenantId, datasetId);
        }
        jdbc.update("UPDATE kb_document SET chunk_count=0,update_time=? WHERE tenant_id=? AND doc_id=?",
                now, tenantId, docId);
    }

    /** 写入解析切片，保留页码、章节和策略元数据。 */
    public void insertChunk(long chunkId, long tenantId, long docId, long datasetId, String content,
                            int tokenCount, String vectorId, String metadata, int page, String section,
                            long operatorId, LocalDateTime now) {
        jdbc.update("""
                INSERT INTO kb_chunk(chunk_id,tenant_id,doc_id,dataset_id,content,token_count,vector_id,
                meta_json,page_no,section,status,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?,?,?,?,?,?,?,1,?,?,?,0)
                """, chunkId, tenantId, docId, datasetId, content, tokenCount, vectorId, metadata,
                page, section, now, now, operatorId);
    }

    /** 文档解析和切片写入成功后原子更新文档与知识集计数。 */
    public void completeDocument(long tenantId, long docId, long datasetId, int chunkCount,
                                 String message, LocalDateTime now) {
        jdbc.update("""
                UPDATE kb_document SET parse_status='READY',parse_msg=?,chunk_count=?,update_time=?
                WHERE tenant_id=? AND doc_id=? AND del_flag=0
                """, message, chunkCount, now, tenantId, docId);
        jdbc.update("UPDATE kb_dataset SET chunk_count=chunk_count+?,update_time=? WHERE tenant_id=? AND dataset_id=?",
                chunkCount, now, tenantId, datasetId);
    }

    /** 解析失败时删除可能存在的部分切片并写入可重试错误状态。 */
    public void failDocument(long tenantId, long docId, long datasetId, String message, LocalDateTime now) {
        jdbc.update("DELETE FROM kb_chunk WHERE tenant_id=? AND doc_id=?", tenantId, docId);
        jdbc.update("""
                UPDATE kb_document SET parse_status='FAILED',parse_msg=?,chunk_count=0,update_time=?
                WHERE tenant_id=? AND doc_id=? AND del_flag=0
                """, truncate(message, 1000), now, tenantId, docId);
        jdbc.update("UPDATE kb_dataset SET update_time=? WHERE tenant_id=? AND dataset_id=?", now, tenantId, datasetId);
    }

    /** 查询首行，避免调用方直接依赖异常分支。 */
    private Map<String, Object> first(String sql, Object... arguments) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, arguments);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 兼容不同数据库驱动的列标签大小写。 */
    public static Object value(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? row.get(key.toUpperCase(Locale.ROOT)) : value;
    }

    /** 安全转换数字。 */
    public static long number(Map<String, Object> row, String key) {
        Object value = value(row, key);
        return value instanceof Number number ? number.longValue() : 0L;
    }

    /** 安全转换文本。 */
    public static String text(Map<String, Object> row, String key) {
        Object value = value(row, key);
        return value == null ? "" : String.valueOf(value);
    }

    /** 限制写入数据库的错误信息长度。 */
    private String truncate(String value, int maxLength) {
        String text = value == null || value.isBlank() ? "Document parsing failed" : value;
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }
}
