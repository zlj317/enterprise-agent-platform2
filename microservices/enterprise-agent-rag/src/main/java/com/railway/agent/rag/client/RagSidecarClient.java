package com.railway.agent.rag.client;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.ServiceHeaders;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 可选 Python RAG 重排侧车客户端。
 * Java 始终拥有授权、候选元数据和最终排序权，侧车只返回候选索引及相关度分数。
 */
@Component
public class RagSidecarClient {
    /** 侧车单次请求允许的最大候选数量。 */
    private static final int MAX_DOCUMENTS = 80;
    /** 侧车单次请求允许的最大返回数量。 */
    private static final int MAX_TOP_N = 20;

    /** 复用连接池，避免每次检索都创建新的 HTTP 客户端。 */
    private final HttpClient httpClient;
    /** 负责侧车请求和响应的 JSON 转换。 */
    private final ObjectMapper mapper;
    /** 已去除末尾斜杠的侧车基础地址。 */
    private final String baseUrl;
    /** 本地纯 Java 部署可以通过配置关闭侧车。 */
    private final boolean enabled;

    /**
     * 注入侧车配置并创建有连接超时的 HTTP 客户端。
     *
     * @param mapper 平台统一 JSON 映射器
     * @param baseUrl Python 侧车地址，兼容公共配置中的旧键名
     * @param enabled 是否启用侧车调用
     */
    public RagSidecarClient(ObjectMapper mapper,
                            @Value("${app.rag.sidecar-url:${app.rag.python-sidecar-url:http://127.0.0.1:18000}}") String baseUrl,
                            @Value("${app.rag.sidecar-enabled:false}") boolean enabled) {
        // 保留映射器单例，确保平台日期和数字序列化规则一致。
        this.mapper = mapper;
        // 去除末尾斜杠，防止拼接 /rerank 时出现双斜杠。
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        // 保存显式开关，关闭时不会发起任何网络访问。
        this.enabled = enabled;
        // 连接阶段最多等待两秒，完整请求超时在 post 方法中单独限制。
        // Uvicorn/h11 对明文 HTTP/2 的 h2c Upgrade 请求可能直接返回 422 并丢弃请求体。
        // 边车契约只需要稳定的 JSON HTTP/1.1，显式固定版本可避免 JDK 默认协商造成伪不可用。
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    /** 返回侧车开关，供领域服务决定是否进入可选重排分支。 */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 请求侧车重排，并只接受原始候选索引和数值分数。
     *
     * @param context 当前租户、用户和追踪上下文，仅作为非敏感头传递
     * @param question 检索问题
     * @param documents 已授权候选正文，最多发送八十条
     * @param topN 期望返回数量，会被限制在一到二十
     * @return 候选索引到侧车分数的映射；关闭、空输入或空结果时返回空映射
     */
    public Map<Integer, Double> rerank(CallContext context, String question,
                                       List<String> documents, int topN) {
        // 先限制返回数量，防止异常参数导致侧车返回过量数据。
        int safeTopN = Math.max(1, Math.min(topN, MAX_TOP_N));
        // 关闭侧车或没有候选时直接返回空映射，领域服务将保留本地排序。
        if (!enabled || documents == null || documents.isEmpty()) {
            return Map.of();
        }
        // 只发送候选正文，文档名、页码、密级和租户归属始终保留在 Java 侧。
        List<String> candidates = documents.stream().limit(MAX_DOCUMENTS).toList();
        // 请求体不包含数据库主键或文件路径，降低旁路服务保存敏感元数据的风险。
        Map<String, Object> body = Map.of("query", question, "documents", candidates, "top_n", safeTopN);
        // HTTP 头传播统一调用上下文，便于侧车日志与 Agent 运行链路关联。
        Map<String, Object> response = post(context, "/rerank", body);
        // 标准响应使用 results，同时兼容 data 包装的替代侧车实现。
        Object rawResults = response.getOrDefault("results", response.get("data"));
        // 非列表响应属于协议错误，不能当作有效空结果继续静默处理。
        if (!(rawResults instanceof List<?> results)) {
            throw new ApiException(502, "Invalid RAG sidecar response");
        }
        // 使用 LinkedHashMap 保留侧车排序，同时拒绝重复索引覆盖。
        Map<Integer, Double> rankings = new LinkedHashMap<>();
        // 逐条校验索引和分数，防止畸形响应索引越界或注入 NaN。
        for (Object item : results) {
            if (!(item instanceof Map<?, ?> result)) {
                continue;
            }
            Object rawIndex = result.get("index");
            Object rawScore = result.get("relevance_score");
            if (!(rawIndex instanceof Number index) || !(rawScore instanceof Number score)) {
                continue;
            }
            int candidateIndex = index.intValue();
            double relevance = score.doubleValue();
            if (candidateIndex < 0 || candidateIndex >= candidates.size() || !Double.isFinite(relevance)) {
                continue;
            }
            // 分数归一化到零到一，重复索引只保留侧车首次返回的结果。
            rankings.putIfAbsent(candidateIndex, Math.max(0.0, Math.min(1.0, relevance)));
        }
        return rankings;
    }

    /**
     * 发送带上下文的 JSON 请求，并统一转换传输和协议异常。
     *
     * @param context 当前调用上下文
     * @param path 侧车相对路径
     * @param body 已构造的请求体
     * @return 侧车响应 Map
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> post(CallContext context, String path, Map<String, Object> body) {
        try {
            // 使用平台映射器序列化，避免不同 HTTP 客户端使用不一致的 JSON 规则。
            String json = mapper.writeValueAsString(body);
            // 请求最多运行十五秒，超时后由领域服务回退到本地排序。
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .header(ServiceHeaders.TENANT_ID, String.valueOf(context.tenantId()))
                    .header(ServiceHeaders.USER_ID, String.valueOf(context.userId()))
                    .header(ServiceHeaders.TRACE_ID, context.traceId() == null ? "" : context.traceId())
                    .header(ServiceHeaders.ACCEPT_LANGUAGE, context.locale() == null ? "en" : context.locale())
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            // 同步发送适合当前有界编排，侧车本身不保存会话状态。
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            // 非二零零响应视为依赖不可用；只暴露状态码，不把可能含候选正文的错误体写入日志。
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ApiException(502, "RAG sidecar unavailable (HTTP " + response.statusCode() + ")");
            }
            // 反序列化为动态 Map，后续必须逐项校验 results 结构。
            return mapper.readValue(response.body(), Map.class);
        } catch (InterruptedException ex) {
            // 恢复线程中断标记，避免调度线程丢失取消信号。
            Thread.currentThread().interrupt();
            throw new ApiException(502, "RAG sidecar request interrupted");
        } catch (ApiException ex) {
            // 已转换的协议异常原样抛出，保持稳定错误码。
            throw ex;
        } catch (Exception ex) {
            // 网络、超时和 JSON 异常统一转换为侧车不可用，调用方负责安全回退。
            throw new ApiException(502, "RAG sidecar request failed");
        }
    }
}
