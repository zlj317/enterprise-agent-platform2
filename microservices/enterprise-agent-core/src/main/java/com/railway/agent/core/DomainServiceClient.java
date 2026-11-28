package com.railway.agent.core;

import com.railway.agent.common.InternalServiceClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

/** Agent Core 的下游能力适配器；所有跨域访问都经过签名内部接口。 */
@Component
public class DomainServiceClient {
    /** 风控、检索、工具、模型和配额服务地址。 */
    private final InternalServiceClient http;
    /** 动态 JSON 到领域 DTO 的转换器。 */
    private final ObjectMapper mapper;

    /** 注入内部 HTTP 和 JSON 依赖。 */
    public DomainServiceClient(InternalServiceClient http, ObjectMapper mapper) {
        this.http = http;
        this.mapper = mapper;
    }

    /** 调用 enterprise-agent-audit 执行输入或输出风控。 */
    public RiskDecision risk(String stage, String content, long runId) {
        return mapper.convertValue(http.post("enterprise-agent-audit", "/internal/risks/inspect",
                Map.of("stage", stage, "content", content, "runId", runId), Map.class), RiskDecision.class);
    }

    /**
     * 调用 enterprise-agent-rag 检索租户隔离证据。
     *
     * @param datasetIds 应用已经绑定的知识集 ID，使用逗号分隔，避免 RAG 域跨域读取应用表
     * @param question 经过输入风控处理后的检索问题
     * @param topK 最终返回的引用数量，由 RAG 域再次限制在一到二十之间
     * @return 带编号的知识上下文和引用列表
     */
    public RetrievalResult retrieve(String datasetIds, String question, int topK) {
        // 内部请求显式开启可选重排；侧车关闭或不可用时由 RAG 服务回退到本地混合排序。
        Map<String, Object> request = Map.of("datasetIds", datasetIds, "question", question,
                "topK", topK, "rerank", true);
        // 动态 Map 先由 HTTP 客户端解包，再转换为 Agent Core 的稳定运行契约。
        return mapper.convertValue(http.post("enterprise-agent-rag", "/internal/rag/retrieve", request, Map.class),
                RetrievalResult.class);
    }

    /** 从 enterprise-agent-mcp 读取应用已批准且当前用户可用的工具目录。 */
    public List<ToolCandidate> tools(long appId) {
        List<Map<String, Object>> rows = http.get("enterprise-agent-mcp", "/internal/mcp/apps/" + appId + "/tools", List.class);
        return rows.stream().map(row -> mapper.convertValue(row, ToolCandidate.class)).toList();
    }

    /** 调用 enterprise-agent-mcp 执行工具，授权、Schema、幂等和限流由 MCP 再次裁决。 */
    public ToolResult invoke(String toolCode, Map<String, Object> arguments, long runId, long appId) {
        return mapper.convertValue(http.post("enterprise-agent-mcp", "/internal/mcp/invoke",
                Map.of("toolCode", toolCode, "arguments", arguments, "runId", runId, "appId", appId), Map.class),
                ToolResult.class);
    }

    /** 调用 enterprise-agent-llm 生成答案，供应商回退和 Token 明细由模型域负责。 */
    public Generation generate(Map<String, Object> app, String question, String context,
                               boolean simulateFailure, long runId) {
        Map<String, Object> request = Map.of("app", app, "question", question, "context", context,
                "simulateFailure", simulateFailure, "runId", runId);
        return mapper.convertValue(http.post("enterprise-agent-llm", "/internal/model/generate", request, Map.class),
                Generation.class);
    }

    /** 在模型调用前预占配额，防止并发运行突破预算。 */
    public QuotaReservation reserve(long appId, long runId, int estimatedTokens) {
        return mapper.convertValue(http.post("enterprise-agent-quota", "/internal/quota/reserve",
                Map.of("appId", appId, "runId", runId, "estimatedTokens", estimatedTokens), Map.class),
                QuotaReservation.class);
    }

    /** 用模型实际用量结算预占；结算接口必须幂等。 */
    public void settle(long reservationId, long runId, String modelCode, int promptTokens,
                       int completionTokens, double costAmount) {
        http.post("enterprise-agent-quota", "/internal/quota/settle", Map.of("reservationId", reservationId,
                "runId", runId, "modelCode", modelCode, "promptTokens", promptTokens,
                "completionTokens", completionTokens, "costAmount", costAmount), Map.class);
    }

    /** 运行在模型调用前失败时释放预占，避免配额泄漏。 */
    public void release(long reservationId, long runId, String reason) {
        http.post("enterprise-agent-quota", "/internal/quota/release",
                Map.of("reservationId", reservationId, "runId", runId, "reason", reason), Map.class);
    }

    /** 风控决策契约。 */
    public record RiskDecision(String action, boolean blocked, String replacement) {
    }

    /** 检索结果和引用契约。 */
    public record RetrievalResult(String context, List<Map<String, Object>> citations) {
    }

    /** 模型生成结果；costAmount 由模型域按实际路由计算。 */
    public record Generation(String text, int promptTokens, int completionTokens, String modelCode,
                             boolean fallbackUsed, long costMs, double costAmount) {
    }

    /** MCP 工具目录项。 */
    public record ToolCandidate(long toolId, String toolCode, String toolName, String riskLevel,
                                Map<String, Object> inputSchema, int timeoutMs) {
    }

    /** MCP 工具执行结果。 */
    public record ToolResult(Map<String, Object> output, long costMs, boolean idempotentHit) {
    }

    /** 配额预占回执。 */
    public record QuotaReservation(long reservationId, boolean accepted, long tokenLimit) {
    }
}
