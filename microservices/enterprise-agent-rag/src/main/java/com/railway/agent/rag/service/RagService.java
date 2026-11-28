package com.railway.agent.rag.service;

import com.railway.agent.contract.CallContext;
import com.railway.agent.rag.vo.RagDebugVO;
import com.railway.agent.rag.vo.RagRetrieveVO;
import com.railway.agent.rag.vo.RetrievalResultVO;

/** RAG 领域接口；内部运行检索和公开调试共享授权、排序与引用逻辑。 */
public interface RagService {
    /**
     * 为 Agent 运行检索授权知识并生成编号引用。
     *
     * @param context 已签名的租户和用户上下文
     * @param request 知识集、问题和返回数量
     * @return 模型上下文与引用列表
     */
    RetrievalResultVO retrieve(CallContext context, RagRetrieveVO request);

    /**
     * 执行调试检索，返回候选和评分元数据。
     *
     * @param context 具有知识检索调试权限的调用上下文
     * @param request 调试检索条件
     * @return 召回候选、最终结果和实测指标
     */
    RagDebugVO debug(CallContext context, RagRetrieveVO request);
}
