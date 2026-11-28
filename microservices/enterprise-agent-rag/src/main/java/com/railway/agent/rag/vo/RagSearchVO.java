package com.railway.agent.rag.vo;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 知识库公开调试检索请求，兼容单体版 SearchRequest 的字段形态。
 *
 * @param question 检索问题，最多八千字符
 * @param datasetIds 知识集 ID 列表；为空时搜索当前租户全部可见知识集
 * @param topK 返回数量，为空默认五条，范围一到二十
 * @param rerank 是否启用可选侧车重排，为空默认开启
 */
public record RagSearchVO(@NotBlank @Size(max = 8000) String question,
                          @Size(max = 50) List<Long> datasetIds,
                          @Min(1) @Max(20) Integer topK,
                          Boolean rerank) {
}
