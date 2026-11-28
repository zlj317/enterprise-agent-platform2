package com.railway.agent.model;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.model.service.ModelGatewayService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 模型用量与账单分组回归测试；验证租户隔离、日期边界和不依赖应用表 JOIN。 */
@SpringBootTest(classes = ModelGatewayApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.application.name=enterprise-agent-llm-usage-test",
                "spring.profiles.active=demo",
                "app.service.peer-urls="
        })
class ModelGatewayUsageTest {
    /** 被测模型领域服务。 */
    @Autowired
    private ModelGatewayService models;
    /** 用于构造和清理用量事实的 JDBC 模板。 */
    @Autowired
    private JdbcTemplate jdbc;
    /** 同时具备用量查看和预算管理权限的测试身份。 */
    private final CallContext context = new CallContext(4001, 1001, "model-tester", "Model Tester",
            List.of("USER"), List.of("usage:view", "budget:manage"), "model-usage-test", "zh-CN", null);

    /** 每个用例只清理固定测试 ID，避免破坏演示数据。 */
    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM agt_token_usage WHERE usage_id BETWEEN 990001 AND 990011");
        CallContextHolder.set(context);
    }

    /** 清理线程上下文，避免同一测试线程上的其他领域继承身份。 */
    @AfterEach
    void clearContext() {
        CallContextHolder.clear();
    }

    /** 近期日聚合遵守天数边界，模型和应用聚合不直查应用表且严格隔离租户和删除标记。 */
    @Test
    void aggregatesUsageWithoutApplicationJoin() {
        LocalDate today = LocalDate.now();
        insertUsage(990001L, 1001L, 989999L, "compat-model-only", today,
                100, 50, "0.2500", 0);
        insertUsage(990002L, 1001L, 989999L, "compat-model-only", today.minusDays(1),
                200, 100, "0.5000", 0);
        insertUsage(990003L, 1001L, 989999L, "compat-model-only", today.minusDays(2),
                10, 5, "0.0500", 0);
        insertUsage(990004L, 1002L, 989999L, "compat-model-only", today,
                999, 999, "9.9900", 0);
        insertUsage(990005L, 1001L, 989999L, "compat-model-only", today,
                999, 999, "9.9900", 1);

        Map<String, Object> usage = models.usage(context, 2);

        List<?> daily = (List<?>) usage.get("daily");
        assertEquals(2, daily.size());
        assertEquals(today.minusDays(1).toString(), ((Map<?, ?>) daily.get(0)).get("stat_date"));
        assertEquals(today.toString(), ((Map<?, ?>) daily.get(1)).get("stat_date"));
        assertEquals(200L, longValue(daily.get(0), "prompt_tokens"));
        assertEquals(100L, longValue(daily.get(0), "completion_tokens"));
        assertEquals(100L, longValue(daily.get(1), "prompt_tokens"));
        assertEquals(50L, longValue(daily.get(1), "completion_tokens"));

        // 应用 ID 故意不存在于 agt_app；仍应返回用量，证明聚合没有跨域 JOIN。
        // 全量聚合同时包含演示数据，因此按测试应用筛选，而不是假设整个租户只有一条分组。
        List<?> byApp = ((List<?>) usage.get("byApp")).stream()
                .filter(row -> longValue(row, "app_id") == 989999L).toList();
        assertEquals(1, byApp.size());
        assertEquals(989999L, longValue(byApp.get(0), "app_id"));
        assertEquals(465L, longValue(byApp.get(0), "tokens"));
        assertEquals(new BigDecimal("0.8000"), decimalValue(byApp.get(0), "cost"));

        List<?> byModel = ((List<?>) usage.get("byModel")).stream()
                .filter(row -> "compat-model-only".equals(((Map<?, ?>) row).get("model_code"))).toList();
        assertEquals(1, byModel.size());
        assertEquals("compat-model-only", ((Map<?, ?>) byModel.get(0)).get("model_code"));
        assertEquals(465L, longValue(byModel.get(0), "tokens"));
        assertEquals(3L, longValue(byModel.get(0), "runs"));
        assertEquals(new BigDecimal("0.8000"), decimalValue(byModel.get(0), "cost"));
    }

    /** 账单分组使用真实月份的闭开区间，排除相邻月份、其他租户和已删除用量。 */
    @Test
    void groupsBillsByRealMonthBoundary() {
        // 使用没有演示用量的历史月份，避免断言受到种子数据干扰。
        insertUsage(990006L, 1001L, 8001L, "compat-bill-model", LocalDate.of(1999, 11, 1),
                10, 5, "0.1000", 0);
        insertUsage(990007L, 1001L, 8001L, "compat-bill-model", LocalDate.of(1999, 11, 15),
                20, 10, "0.2000", 0);
        insertUsage(990008L, 1001L, 8001L, "compat-bill-model", LocalDate.of(1999, 11, 30),
                30, 15, "0.3000", 0);
        insertUsage(990009L, 1001L, 8001L, "compat-bill-model", LocalDate.of(1999, 12, 1),
                100, 100, "1.0000", 0);
        insertUsage(990010L, 1002L, 8001L, "compat-bill-model", LocalDate.of(1999, 11, 15),
                999, 999, "9.9900", 0);
        insertUsage(990011L, 1001L, 8001L, "compat-bill-model", LocalDate.of(1999, 11, 15),
                999, 999, "9.9900", 1);

        List<Map<String, Object>> groups = models.billingGroups(context, "1999-11");

        assertEquals(1, groups.size());
        assertEquals(8001L, longValue(groups.get(0), "app_id"));
        assertEquals("compat-bill-model", groups.get(0).get("model_code"));
        assertEquals(60L, longValue(groups.get(0), "prompt_tokens"));
        assertEquals(30L, longValue(groups.get(0), "completion_tokens"));
        assertEquals(new BigDecimal("0.6000"), decimalValue(groups.get(0), "amount"));
        // 相邻月份只包含跨月边界当天那条用量，不能被十一月查询错误吸收。
        List<Map<String, Object>> nextMonth = models.billingGroups(context, "1999-12").stream()
                .filter(row -> "compat-bill-model".equals(row.get("model_code"))).toList();
        assertEquals(1, nextMonth.size());
        assertEquals(100L, longValue(nextMonth.get(0), "prompt_tokens"));
        assertEquals(100L, longValue(nextMonth.get(0), "completion_tokens"));
        assertEquals(new BigDecimal("1.0000"), decimalValue(nextMonth.get(0), "amount"));
    }

    /** 格式正确但实际不存在的月份必须在进入仓库前被拒绝。 */
    @Test
    void rejectsNonexistentBillingMonth() {
        ApiException error = assertThrows(ApiException.class,
                () -> models.billingGroups(context, "2026-13"));

        assertEquals(400, error.getCode());
    }

    /** 写入一条固定测试用量，覆盖不同租户、日期和删除标记。 */
    private void insertUsage(long usageId, long tenantId, long appId, String modelCode, LocalDate date,
                             int promptTokens, int completionTokens, String cost, int deleted) {
        jdbc.update("""
                INSERT INTO agt_token_usage(usage_id,tenant_id,app_id,run_id,user_id,model_code,
                    prompt_tokens,completion_tokens,cost_amount,stat_date,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,?,?)
                """, usageId, tenantId, appId, usageId, 4001L, modelCode,
                promptTokens, completionTokens, new BigDecimal(cost), date.toString(), 4001L, deleted);
    }

    /** 将 JDBC 动态数值精确转换为 Long。 */
    private long longValue(Object row, String field) {
        return ((Number) ((Map<?, ?>) row).get(field)).longValue();
    }

    /** 将 JDBC 成本数值转换为十进制，供精确金额断言。 */
    private BigDecimal decimalValue(Object row, String field) {
        return new BigDecimal(String.valueOf(((Map<?, ?>) row).get(field)));
    }
}
