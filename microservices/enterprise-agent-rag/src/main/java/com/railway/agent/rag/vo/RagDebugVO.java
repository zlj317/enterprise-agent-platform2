package com.railway.agent.rag.vo;

import java.util.List;
import java.util.Map;

/**
 * 检索调试响应，包含候选、最终结果和实测指标。
 *
 * @param candidates 重排前的召回候选，用于观察初始混合排序
 * @param results 重排后最终返回的知识切片
 * @param metrics 候选数、结果数、耗时和侧车状态等真实运行指标
 */
public record RagDebugVO(List<Map<String, Object>> candidates, List<Map<String, Object>> results,
                         Map<String, Object> metrics) {
}
