package com.railway.agent.rag.vo;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Agent Core 的检索请求；知识集 ID 使用逗号分隔的应用绑定快照。
 *
 * @param datasetIds 应用绑定的知识集 ID；为空表示不检索知识库
 * @param question 经过输入风控处理的问题，最多八千字符
 * @param topK 最终引用数量，范围一到二十
 * @param rerank 是否允许调用可选 Python 重排侧车
 */
public record RagRetrieveVO(@Size(max = 1024) String datasetIds,
                            @NotBlank @Size(max = 8000) String question,
                            @Min(1) @Max(20) int topK,
                            boolean rerank) {
}
