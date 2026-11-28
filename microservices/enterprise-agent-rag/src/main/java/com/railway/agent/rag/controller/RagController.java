package com.railway.agent.rag.controller;

import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.rag.service.RagService;
import com.railway.agent.rag.vo.RagDebugVO;
import com.railway.agent.rag.vo.RagRetrieveVO;
import com.railway.agent.rag.vo.RagSearchVO;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.stream.Collectors;

/** 知识库公开调试接口；保留单体版 /api/v1/kb/search 契约。 */
@RestController
@RequestMapping("/api/v1/kb")
public class RagController {
    /** 负责调试检索和权限校验的领域服务。 */
    private final RagService rag;

    /**
     * 注入 RAG 领域服务。
     *
     * @param rag 检索领域服务
     */
    public RagController(RagService rag) {
        this.rag = rag;
    }

    /**
     * 执行混合检索并返回可解释的候选和评分。
     *
     * @param request 公开调试检索条件
     * @return 统一响应包装的调试结果
     */
    @PostMapping("/search")
    public ApiResponse<RagDebugVO> search(@Valid @RequestBody RagSearchVO request) {
        // 将公开 List<Long> 契约转换为内部字符串快照，避免两个接口使用不同领域逻辑。
        String datasetIds = request.datasetIds() == null ? "" : request.datasetIds().stream()
                .map(String::valueOf).collect(Collectors.joining(","));
        // 空 Top-K 默认五条，空 rerank 默认开启，保持单体版调用习惯。
        RagRetrieveVO command = new RagRetrieveVO(datasetIds, request.question(),
                request.topK() == null ? 5 : request.topK(), request.rerank() == null || request.rerank());
        // 调试权限在领域服务中再次校验，防止仅靠前端隐藏按钮控制访问。
        return ApiResponse.ok(rag.debug(CallContextHolder.current(), command));
    }
}
