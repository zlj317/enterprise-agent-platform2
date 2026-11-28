package com.railway.agent.rag.controller;

import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.rag.service.DocumentService;
import com.railway.agent.rag.service.RagService;
import com.railway.agent.rag.vo.RagRetrieveVO;
import com.railway.agent.rag.vo.RetrievalResultVO;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** RAG 域内部接口；只接受经过服务签名的领域服务调用。 */
@RestController
@RequestMapping("/internal/rag")
public class InternalRagController {
    /** 负责授权检索、混合排序和引用生成的领域服务。 */
    private final RagService rag;
    /** 负责文档状态只读投影的领域服务。 */
    private final DocumentService documents;

    /**
     * 注入 RAG 领域服务。
     *
     * @param rag 检索领域服务
     * @param documents 文档领域服务
     */
    public InternalRagController(RagService rag, DocumentService documents) {
        this.rag = rag;
        this.documents = documents;
    }

    /** 为调度服务返回指定任务的文档状态投影，领域服务再次校验租户与权限。 */
    @GetMapping("/workflows/{taskId}/documents")
    public ApiResponse<List<Map<String, Object>>> taskDocuments(@PathVariable long taskId) {
        // 签名上下文由过滤器恢复，禁止客户端通过参数伪造租户。
        return ApiResponse.ok(documents.taskDocuments(CallContextHolder.current(), taskId));
    }

    /**
     * 为一次 Agent 运行检索知识。
     *
     * @param request 应用知识集绑定、问题和 Top-K
     * @return 直接返回领域结果，便于内部客户端统一解包
     */
    @PostMapping("/retrieve")
    public RetrievalResultVO retrieve(@Valid @RequestBody RagRetrieveVO request) {
        // 上下文由 ServiceContextFilter 从签名令牌恢复，控制器不信任客户端自报身份。
        return rag.retrieve(CallContextHolder.current(), request);
    }
}
