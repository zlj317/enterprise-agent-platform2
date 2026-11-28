package com.railway.agent.model.repository;

import com.railway.agent.contract.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 模型配置、路由和 Token 用量事实的数据访问层。 */
@Repository
public class ModelRepository {
    /** JDBC 访问模板。 */
    private final JdbcTemplate jdbc;

    /** 注入 JDBC 模板。 */
    public ModelRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 构建去重后的主备模型链，应用主模型始终排在首位。 */
    public List<Long> modelChain(long tenantId, long primaryModelId) {
        List<Long> chain = new ArrayList<>();
        chain.add(primaryModelId);
        List<Map<String, Object>> routes = jdbc.queryForList("""
                SELECT * FROM agt_model_route WHERE tenant_id=? AND status=1 AND del_flag=0
                ORDER BY hit_count DESC,route_id
                """, tenantId);
        for (Map<String, Object> route : routes) {
            addModel(chain, route.get("primary_model_id"));
            String fallback = String.valueOf(route.getOrDefault("fallback_model_ids", ""));
            for (String item : fallback.split(",")) {
                if (!item.isBlank()) {
                    addModel(chain, Long.parseLong(item.trim()));
                }
            }
        }
        return chain;
    }

    /** 读取租户拥有的启用模型。 */
    public Map<String, Object> model(long tenantId, long modelId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT * FROM agt_model_config WHERE tenant_id=? AND model_id=? AND del_flag=0 AND status=1
                """, tenantId, modelId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("Model configuration not found");
        }
        return rows.get(0);
    }

    /** 将一次成功或安全回退的模型调用写入唯一用量事实表。 */
    public void insertUsage(long tenantId, long appId, long runId, long userId, String modelCode,
                            int promptTokens, int completionTokens, double costAmount) {
        jdbc.update("""
                INSERT INTO agt_token_usage(usage_id,tenant_id,app_id,run_id,user_id,model_code,prompt_tokens,
                completion_tokens,cost_amount,stat_date,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,0)
                """, com.railway.agent.contract.IdGenerator.next(), tenantId, appId, runId, userId, modelCode,
                promptTokens, completionTokens, costAmount, LocalDate.now().toString(),
                java.time.LocalDateTime.now(), java.time.LocalDateTime.now(), userId);
    }

    /** 增加命中路由计数，供后续成本和质量路由排序使用。 */
    public void incrementRouteHit(long modelId) {
        jdbc.update("UPDATE agt_model_route SET hit_count=hit_count+1,update_time=CURRENT_TIMESTAMP WHERE primary_model_id=?",
                modelId);
    }

    /** 连通性测试成功后更新模型健康状态。 */
    public void markHealthy(long modelId) {
        jdbc.update("UPDATE agt_model_config SET health_status='HEALTHY',update_time=CURRENT_TIMESTAMP WHERE model_id=?", modelId);
    }

    /** 按日、模型和应用返回租户用量聚合。 */
    public Map<String, Object> usage(long tenantId, int days) {
        LocalDate since = LocalDate.now().minusDays(days - 1L);
        List<Map<String, Object>> daily = jdbc.queryForList("""
                SELECT stat_date,SUM(prompt_tokens) prompt_tokens,SUM(completion_tokens) completion_tokens,
                SUM(cost_amount) cost FROM agt_token_usage WHERE tenant_id=? AND del_flag=0 AND stat_date>=?
                GROUP BY stat_date ORDER BY stat_date
                """, tenantId, since.toString());
        List<Map<String, Object>> byModel = jdbc.queryForList("""
                SELECT model_code,SUM(prompt_tokens+completion_tokens) tokens,SUM(cost_amount) cost,COUNT(*) runs
                FROM agt_token_usage WHERE tenant_id=? AND del_flag=0 GROUP BY model_code ORDER BY tokens DESC
                """, tenantId);
        List<Map<String, Object>> byApp = jdbc.queryForList("""
                SELECT app_id,SUM(prompt_tokens+completion_tokens) tokens,SUM(cost_amount) cost
                FROM agt_token_usage WHERE tenant_id=? AND del_flag=0 GROUP BY app_id ORDER BY tokens DESC
                """, tenantId);
        return Map.of("daily", daily, "byModel", byModel, "byApp", byApp);
    }

    /** 按月份和应用、模型汇总账单事实；日期边界由服务层计算，避免任意通配符进入 SQL。 */
    public List<Map<String, Object>> billingGroups(long tenantId, String firstDate, String nextMonthFirstDate) {
        return jdbc.queryForList("""
                SELECT app_id,model_code,SUM(prompt_tokens) prompt_tokens,
                       SUM(completion_tokens) completion_tokens,SUM(cost_amount) amount
                FROM agt_token_usage
                WHERE tenant_id=? AND del_flag=0 AND stat_date>=? AND stat_date<?
                GROUP BY app_id,model_code ORDER BY app_id,model_code
                """, tenantId, firstDate, nextMonthFirstDate);
    }

    /** 向模型链追加非空且尚未出现的 ID。 */
    private void addModel(List<Long> chain, Object value) {
        if (value instanceof Number number && !chain.contains(number.longValue())) {
            chain.add(number.longValue());
        }
    }
}
