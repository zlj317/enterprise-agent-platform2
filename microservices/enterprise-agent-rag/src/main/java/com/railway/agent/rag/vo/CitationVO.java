package com.railway.agent.rag.vo;

/**
 * 单条知识引用，编号与模型上下文中的 [n] 标记一致。
 *
 * @param index 从一开始的引用编号
 * @param document 原始文档文件名
 * @param page 文档页码，缺失时默认为第一页
 * @param score 最终混合排序分数
 * @param snippet 最多四百字符的引用摘要
 */
public record CitationVO(int index, String document, int page, double score, String snippet) {
}
