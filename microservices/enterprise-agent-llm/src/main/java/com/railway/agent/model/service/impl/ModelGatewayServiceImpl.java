package com.railway.agent.model.service.impl;

import com.railway.agent.common.AccessControl;
import com.railway.agent.common.JsonNumbers;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.model.provider.OpenAiCompatibleProvider;
import com.railway.agent.model.provider.ProviderResult;
import com.railway.agent.model.repository.ModelRepository;
import com.railway.agent.model.service.ModelGatewayService;
import com.railway.agent.model.vo.ModelGenerationVO;
import com.railway.agent.model.vo.ModelGenerateVO;
import com.railway.agent.model.vo.ModelTestVO;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 模型路由业务实现；主备降级、成本计算和 Token 事实写入集中在本层。 */
@Service
@Transactional(readOnly = true)
public class ModelGatewayServiceImpl implements ModelGatewayService {
    /** 模型数据仓库。 */
    private final ModelRepository repository;
    /** OpenAI 兼容供应商客户端。 */
    private final OpenAiCompatibleProvider provider;
    /** 演示模式开关。 */
    private final boolean demoMode;

    /** 注入仓库、供应商和模式配置。 */
    public ModelGatewayServiceImpl(ModelRepository repository, OpenAiCompatibleProvider provider,
                                   @Value("${app.model.mode:demo}") String mode) {
        this.repository = repository;
        this.provider = provider;
        this.demoMode = "demo".equalsIgnoreCase(mode);
    }

    /** 依次尝试主备模型，全部失败后返回安全规则答案并记录真实回退用量。 */
    @Override
    @Transactional
    public ModelGenerationVO generate(CallContext context, ModelGenerateVO request) {
        AccessControl.requireTenant(context);
        if (request == null || request.app() == null || request.question() == null || request.question().isBlank()
                || request.runId() == null) {
            throw ApiException.badRequest("Invalid model generation request");
        }
        long tenantId = number(request.app().get("tenant_id"));
        long appId = number(request.app().get("app_id"));
        long primaryId = number(request.app().get("model_config_id"));
        if (tenantId != context.tenantId() || appId <= 0 || primaryId <= 0) {
            throw ApiException.forbidden("Model application does not belong to current tenant");
        }
        String question = request.question();
        String promptContext = request.context() == null ? "" : request.context();
        RuntimeException lastError = null;
        List<Long> chain = repository.modelChain(tenantId, primaryId);
        for (int index = 0; index < chain.size(); index++) {
            long modelId = chain.get(index);
            try {
                Map<String, Object> model = repository.model(tenantId, modelId);
                if (request.simulateFailure() && index == 0) {
                    throw new ApiException(503, "Simulated primary model timeout");
                }
                long started = System.currentTimeMillis();
                String text;
                Integer providerPrompt = null;
                Integer providerCompletion = null;
                if (demoMode) {
                    text = demoAnswer(request.app(), question, promptContext, String.valueOf(model.get("model_code")));
                } else {
                    ProviderResult result = provider.call(model, request.app(), question, promptContext);
                    text = result.text();
                    providerPrompt = result.promptTokens();
                    providerCompletion = result.completionTokens();
                }
                int promptTokens = providerPrompt == null
                        ? Math.max(40, (question.length() + promptContext.length()) / 2) : providerPrompt;
                int completionTokens = providerCompletion == null
                        ? Math.max(20, text.length() / 2) : providerCompletion;
                String modelCode = String.valueOf(model.get("model_code"));
                double cost = cost(model, promptTokens, completionTokens);
                long costMs = System.currentTimeMillis() - started;
                repository.insertUsage(tenantId, appId, request.runId(), context.userId(), modelCode,
                        promptTokens, completionTokens, cost);
                repository.incrementRouteHit(modelId);
                return new ModelGenerationVO(text, promptTokens, completionTokens, modelCode,
                        index > 0, costMs, cost);
            } catch (RuntimeException ex) {
                lastError = ex;
            }
        }
        String fallback = "当前模型服务暂不可用。请稍后重试；如涉及设备安全，请立即停止操作并联系现场工程师。";
        int promptTokens = Math.max(30, question.length() / 2);
        int completionTokens = Math.max(20, fallback.length() / 2);
        repository.insertUsage(tenantId, appId, request.runId(), context.userId(), "rule-fallback",
                promptTokens, completionTokens, 0);
        return new ModelGenerationVO(fallback, promptTokens, completionTokens, "rule-fallback", true, 0, 0);
    }

    /** 执行模型连通性测试，演示模式不访问外部供应商。 */
    @Override
    public Map<String, Object> test(CallContext context, ModelTestVO request) {
        AccessControl.require(context, "model:manage");
        Map<String, Object> model = repository.model(context.tenantId(), request.modelId());
        String prompt = request.prompt() == null || request.prompt().isBlank() ? "请回复连接正常" : request.prompt();
        long started = System.currentTimeMillis();
        String answer = demoMode ? "模型连接正常。已收到测试提示：" + prompt
                : provider.call(model, Map.of("system_prompt", "你是企业级轨道交通实训助教。"), prompt, "").text();
        repository.markHealthy(request.modelId());
        return Map.of("success", true, "modelCode", model.get("model_code"),
                "latencyMs", System.currentTimeMillis() - started, "output", answer, "mode", demoMode ? "DEMO" : "LIVE");
    }

    /** 返回有界的用量聚合，避免管理端一次扫描全量历史。 */
    @Override
    public Map<String, Object> usage(CallContext context, int days) {
        AccessControl.require(context, "usage:view");
        return repository.usage(context.tenantId(), Math.max(1, Math.min(days, 90)));
    }

    /** 校验真实月份边界后返回账单分组，内部调用仍复用当前用户的预算权限。 */
    @Override
    public List<Map<String, Object>> billingGroups(CallContext context, String month) {
        AccessControl.require(context, "budget:manage");
        if (month == null || !month.matches("\\d{4}-\\d{2}")) {
            throw ApiException.badRequest("Bill month must use YYYY-MM format");
        }
        YearMonth target;
        try {
            // YearMonth 会拒绝 2026-13 这类格式正确但实际不存在的月份。
            target = YearMonth.parse(month);
        } catch (java.time.format.DateTimeParseException ex) {
            throw ApiException.badRequest("Bill month must use YYYY-MM format");
        }
        LocalDate first = target.atDay(1);
        return repository.billingGroups(context.tenantId(), first.toString(), target.plusMonths(1).atDay(1).toString());
    }

    /** 使用配置价格和精确小数运算计算单次调用成本。 */
    private double cost(Map<String, Object> model, int promptTokens, int completionTokens) {
        BigDecimal input = new BigDecimal(String.valueOf(model.getOrDefault("input_price", 0)));
        BigDecimal output = new BigDecimal(String.valueOf(model.getOrDefault("output_price", 0)));
        return input.multiply(BigDecimal.valueOf(promptTokens))
                .add(output.multiply(BigDecimal.valueOf(completionTokens))).doubleValue();
    }

    /** 为演示和离线测试生成确定性的轨道交通主题答案。 */
    private String demoAnswer(Map<String, Object> app, String question, String context, String modelCode) {
        String type = String.valueOf(app.getOrDefault("app_type", "ASSISTANT"));
        String q = question.toLowerCase(Locale.ROOT);
        if (q.contains("故障码") || q.contains("pto") || q.contains("bench")) {
            return "已查询台架 BENCH-A03，当前故障码为 PTO_017（升弓联锁信号异常）。请先确认接触网断电、验电并完成安全防护，再检查升弓控制电源、气路压力和联锁输入信号；不要短接控制回路。";
        }
        if (q.contains("受电弓") || q.contains("升弓")) {
            return "受电弓无法升弓时，请先确认接触网断电并验电，再依次检查升弓控制电源、气路压力、升弓电磁阀和联锁信号。禁止直接短接升弓回路。";
        }
        if (q.contains("制动") || q.contains("闸瓦")) {
            return "制动系统巡检应先检查风源压力，再检查制动缸与闸瓦间隙。若发现制动不缓解，应立即停车并报告，不得反复强制缓解。";
        }
        if (q.contains("车门") || q.contains("can")) {
            return "车门 CAN 通信故障可从控制器供电、总线终端电阻、通信故障码和线束连接四方面定位，排查前请确认车门机构处于安全隔离状态。";
        }
        if ("EVAL".equals(type)) {
            return "根据本次操作记录，你在安全确认和故障定位方面表现良好。建议加强联锁信号检查与故障码解读练习，并完成下一次模拟考核。";
        }
        String evidence = context.isBlank() ? "当前知识库未召回高相关片段。"
                : context.substring(0, Math.min(context.length(), 260)).replace("\n", " ");
        return "我理解你的问题是：“" + question + "”。建议先确认现场安全条件，再按“现象 → 检查 → 验证”的步骤处理。"
                + (evidence.isBlank() ? "" : "\n\n相关知识：" + evidence + " [1]")
                + "\n\n当前推理模型：" + modelCode + "。";
    }

    /** 空值安全地将动态应用字段转换为长整数，并兼容安全 Long 字符串。 */
    private long number(Object value) {
        return JsonNumbers.longValue(value);
    }
}
