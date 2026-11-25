package com.railway.agent.service;

import com.railway.agent.common.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

/**
 * 模型路由和 OpenAI 兼容供应商网关。运行时只接收规范化的 Generation 结果，
 * 本服务负责主模型/回退链以及供应商凭据。
 *
 * <p>当前调用为非流式；AgentRuntimeService 在最终答案外围发出基于阶段的 SSE 事件。
 * 上游 Token 流和修订架构中的首包超时仍待实现。</p>
 */
@Service
public class ModelGatewayService {
    /**
     * 规范化模型输出。
     * @param text 供运行时风险检查和持久化使用的答案文本。
     * @param promptTokens 演示实现中的近似输入用量。
     * @param completionTokens 演示实现中的近似输出用量。
     * @param modelCode 用于成本归属的供应商/模型标识。
     * @param costMs 供应商调用耗时。
     * @param fallbackUsed 是否使用了非主路由或安全规则答案。
     */
    public record Generation(String text, int promptTokens, int completionTokens, String modelCode, long costMs, boolean fallbackUsed) {}

    /** 加载租户所有的启用中模型配置和路由。 */
    private final JdbcTemplate jdbc;
    /** 序列化供应商请求并解析 JSON 响应。 */
    private final ObjectMapper objectMapper;
    /** 复用连接超时受限的 HTTP 客户端。 */
    private final HttpClient httpClient;
    /** 选择确定性的本地答案，而不是联系外部供应商。 */
    private final boolean demoMode;

    /** 注入持久化、JSON 支持和由环境控制的演示开关。 */
    public ModelGatewayService(JdbcTemplate jdbc, ObjectMapper objectMapper, @Value("${app.demo-mode:true}") boolean demoMode) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.demoMode = demoMode;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    /** 加载一个属于指定租户的启用中模型配置。 */
    public Map<String, Object> model(long modelId, long tenantId) {
        Map<String, Object> model = jdbc.queryForMap("SELECT * FROM agt_model_config WHERE model_id=? AND tenant_id=? AND del_flag=0 AND status=1", modelId, tenantId);
        return model;
    }

    /** 按顺序尝试去重后的模型链，始终返回生成答案或安全回退答案。 */
    public Generation generate(Map<String, Object> app, String question, String context, boolean simulateFailure) {
        long tenantId = ((Number) app.get("tenant_id")).longValue();
        long primaryId = ((Number) app.get("model_config_id")).longValue();
        List<Long> chain = new ArrayList<>();
        // 应用配置的模型始终拥有最高优先级。
        chain.add(primaryId);
        String kbIds = String.valueOf(app.getOrDefault("kb_dataset_ids", ""));
        List<Map<String, Object>> routes = jdbc.queryForList("SELECT * FROM agt_model_route WHERE tenant_id=? AND status=1 AND del_flag=0 ORDER BY hit_count DESC", tenantId);
        for (Map<String, Object> route : routes) {
            // 路由主模型和回退模型只添加一次，避免重复调用供应商。
            if (route.get("primary_model_id") != null && !chain.contains(((Number) route.get("primary_model_id")).longValue())) {
                chain.add(((Number) route.get("primary_model_id")).longValue());
            }
            String fallback = String.valueOf(route.getOrDefault("fallback_model_ids", ""));
            for (String id : fallback.split(",")) {
                if (!id.isBlank() && !chain.contains(Long.parseLong(id.trim()))) {
                    chain.add(Long.parseLong(id.trim()));
                }
            }
        }
        RuntimeException lastError = null;
        for (int i = 0; i < chain.size(); i++) {
            long modelId = chain.get(i);
            try {
                Map<String, Object> model = model(modelId, tenantId);
                if (simulateFailure && i == 0) {
                    throw new ApiException(503, "Simulated primary model timeout");
                }
                String code = String.valueOf(model.get("model_code"));
                long started = System.currentTimeMillis();
                String text = demoMode || question.isBlank()
                        ? demoAnswer(app, question, context, code)
                        : callOpenAiCompatible(model, app, question, context);
                int promptTokens = Math.max(40, (question.length() + context.length()) / 2);
                int completionTokens = Math.max(20, text.length() / 2);
                // 字符数估算让演示计费保持确定性；生产环境应使用供应商返回的用量。
                return new Generation(text, promptTokens, completionTokens, code, System.currentTimeMillis() - started, i > 0);
            } catch (RuntimeException ex) {
                lastError = ex;
            }
        }
        String fallback = "当前模型服务暂不可用。请稍后重试；如涉及设备安全，请立即停止操作并联系现场工程师。";
        // 全部失败后绝不暴露供应商异常，也不能伪造成功的模型响应。
        return new Generation(fallback, 30, fallback.length() / 2, "rule-fallback", 0, true);
    }

    /** 执行连通性提示，仅在收到成功响应后将模型标记为健康。 */
    public Map<String, Object> test(long modelId, long tenantId, String prompt) {
        Map<String, Object> model = model(modelId, tenantId);
        long started = System.currentTimeMillis();
        String answer = demoMode ? "模型连接正常。已收到测试提示：" + prompt : callOpenAiCompatible(model, Map.of("system_prompt", "你是企业级轨道交通实训助教。"), prompt, "");
        jdbc.update("UPDATE agt_model_config SET health_status='HEALTHY' WHERE model_id=?", modelId);
        return Map.of("success", true, "modelCode", model.get("model_code"), "latencyMs", System.currentTimeMillis() - started,
                "output", answer, "mode", demoMode ? "DEMO" : "LIVE");
    }

    /** 使用环境变量中的 API 密钥发送一次非流式 chat-completions 请求。 */
    private String callOpenAiCompatible(Map<String, Object> model, Map<String, Object> app, String question, String context) {
        String baseUrl = String.valueOf(model.getOrDefault("base_url", "")).replaceAll("/+$", "");
        if (baseUrl.isBlank() || "null".equals(baseUrl)) {
            throw new ApiException(503, "Model endpoint is not configured");
        }
        String keyRef = String.valueOf(model.getOrDefault("api_key_ref", "MODEL_API_KEY"));
        // api_key_ref 只是环境变量名，密钥值绝不来自数据库。
        String apiKey = System.getenv(keyRef.isBlank() ? "MODEL_API_KEY" : keyRef);
        if (apiKey == null || apiKey.isBlank()) {
            throw new ApiException(503, "Model API key is not configured");
        }
        try {
            Map<String, Object> payload = Map.of(
                    "model", model.get("model_version"),
                    "messages", List.of(Map.of("role", "system", "content", app.getOrDefault("system_prompt", "你是企业级轨道交通实训助教，回答必须安全、准确并标注依据。")),
                            Map.of("role", "user", "content", question + (context.isBlank() ? "" : "\n\n参考资料：\n" + context))),
                    "temperature", app.getOrDefault("temperature", 0.3), "max_tokens", app.getOrDefault("max_tokens", 2048), "stream", false);
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/chat/completions"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload))).build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 400) {
                throw new ApiException(502, "Model provider returned HTTP " + response.statusCode());
            }
            JsonNode root = objectMapper.readTree(response.body());
            return root.path("choices").path(0).path("message").path("content").asString();
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ApiException(502, "Model provider request failed");
        }
    }

    /** 为本地演示和离线测试生成确定性的轨道交通主题答案。 */
    private String demoAnswer(Map<String, Object> app, String question, String context, String modelCode) {
        String type = String.valueOf(app.getOrDefault("app_type", "ASSISTANT"));
        String q = question.toLowerCase();
        if (q.contains("故障码") || q.contains("pto") || q.contains("bench")) {
            return "已查询台架 **BENCH-A03**，当前故障码为 **PTO_017（升弓联锁信号异常）**。\n\n" +
                    "1. 先确认接触网断电、验电并完成安全防护；\n" +
                    "2. 检查升弓控制电源与气路压力；\n" +
                    "3. 检查升弓电磁阀动作及联锁输入信号；\n" +
                    "4. 若仍无动作，请记录故障码并联系设备工程师，不要短接控制回路。\n\n" +
                    "依据：受电弓安全操作规程第 12、18 页 [1][2]。";
        }
        if (q.contains("受电弓") || q.contains("升弓")) {
            return "受电弓无法升弓时，建议按以下顺序排查：\n\n" +
                    "1. **安全前置**：确认接触网断电并验电，佩戴绝缘防护用品；\n" +
                    "2. 检查升弓控制电源是否正常；\n" +
                    "3. 检查气路压力与升弓电磁阀；\n" +
                    "4. 检查联锁信号与台架故障码。\n\n" +
                    "禁止直接短接升弓回路。详细步骤见《受电弓安全操作规程》第 12、18 页 [1][2]。";
        }
        if (q.contains("制动") || q.contains("闸瓦")) {
            return "制动系统巡检应先检查风源压力，再检查制动缸与闸瓦间隙。若发现**制动不缓解**，应立即停车并报告，不得反复强制缓解 [1]。\n\n" +
                    "建议将台架编号、故障现象和最近一次操作记录一并提交给设备工程师。";
        }
        if (q.contains("车门") || q.contains("can")) {
            return "车门 CAN 通信故障可从四个方面定位：控制器供电、总线终端电阻、通信故障码和线束连接状态。排查前请确认车门机构处于安全隔离状态 [1]。";
        }
        if ("EVAL".equals(type)) {
            return "根据本次操作记录，你在安全确认和故障定位方面表现良好。建议加强**联锁信号检查**与**故障码解读**练习，并完成下一次模拟考核。";
        }
        String evidence = context.isBlank() ? "当前知识库未召回高相关片段。" : context.substring(0, Math.min(context.length(), 260)).replace("\n", " ");
        // 限制引用证据的长度，防止过大的检索上下文淹没演示答案。
        return "我理解你的问题是：“" + question + "”。\n\n" +
                "结合已授权的设备上下文与知识库，建议先确认现场安全条件，再按“现象 → 检查 → 验证”的步骤处理。" +
                (evidence.isBlank() ? "" : "\n\n相关知识：" + evidence + " [1]") +
                "\n\n如果你能提供台架编号、故障码和最近一次操作，我可以给出更具体的排查路径。\n\n" +
                "当前推理模型：" + modelCode + "。";
    }

    /** 使用配置的每 Token 价格和精确小数运算计算成本。 */
    public double cost(Map<String, Object> model, int promptTokens, int completionTokens) {
        BigDecimal input = new BigDecimal(String.valueOf(model.getOrDefault("input_price", 0)));
        BigDecimal output = new BigDecimal(String.valueOf(model.getOrDefault("output_price", 0)));
        return input.multiply(BigDecimal.valueOf(promptTokens)).add(output.multiply(BigDecimal.valueOf(completionTokens))).doubleValue();
    }
}
