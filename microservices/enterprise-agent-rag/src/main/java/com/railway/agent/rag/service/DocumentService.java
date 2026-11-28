package com.railway.agent.rag.service;

import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.PageResult;
import com.railway.agent.rag.vo.DocumentContent;
import com.railway.agent.rag.vo.DocumentDownloadVO;
import com.railway.agent.rag.vo.DocumentUploadVO;
import com.railway.agent.rag.vo.DocumentVO;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

/** 文档领域接口；上传、解析、预览和重试均通过服务层完成授权与状态管理。 */
public interface DocumentService {
    /** 幂等上传文件批次，并由调度服务创建权威工作流任务。 */
    DocumentUploadVO upload(CallContext context, long datasetId, List<MultipartFile> files, String idempotencyKey);

    /** 分页查询当前租户知识集文档。 */
    PageResult<DocumentVO> documents(CallContext context, long datasetId, int page, int size);

    /** 返回当前租户知识集最多二百条公开切片，保持单体版调试页面契约。 */
    List<Map<String, Object>> chunks(CallContext context, long datasetId);

    /** 幂等软删除知识集及其文档和切片，并返回可用于审计的级联数量。 */
    Map<String, Object> deleteDataset(CallContext context, long datasetId, String idempotencyKey);

    /** 按工作流任务读取当前租户的文档状态投影，供调度服务聚合对外详情。 */
    List<Map<String, Object>> taskDocuments(CallContext context, long taskId);

    /** 查询单个文档的任务和解析状态。 */
    DocumentVO document(CallContext context, long docId);

    /** 生成短期预览地址，机密文档禁止预览。 */
    DocumentDownloadVO preview(CallContext context, long docId);

    /** 读取已授权文档内容，供本地模式预览接口流式返回。 */
    DocumentContent content(CallContext context, long docId);

    /** 工作流重试事件调用：把失败文档重新加入有界解析队列。 */
    int queueRetry(CallContext context, long taskId, String retryEventId);

    /** 工作流恢复事件调用：重新排队等待或失败的文档，不重复处理已就绪文档。 */
    int queueResume(CallContext context, long taskId);

    /** 工作流取消事件调用：清理未完成文档及其切片，保留已就绪文档。 */
    int cancelTaskDocuments(CallContext context, long taskId);

    /** 单个文档加入解析队列；重试代次会随完成事件回传调度服务。 */
    void queueDocument(CallContext context, long docId, String retryEventId);

    /** 同步执行解析供后台队列和集成测试复用，返回成功或失败的处理条数。 */
    int processDocument(CallContext context, long docId, String retryEventId);
}
