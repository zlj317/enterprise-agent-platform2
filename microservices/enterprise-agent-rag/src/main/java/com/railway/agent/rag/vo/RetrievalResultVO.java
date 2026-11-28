package com.railway.agent.rag.vo;

import java.util.List;

/**
 * 运行检索结果。
 *
 * @param context 带 [n] 编号、可直接插入模型提示词的知识上下文
 * @param citations 与上下文编号严格对应的引用列表
 */
public record RetrievalResultVO(String context, List<CitationVO> citations) {
}
