package com.railway.agent.service;

import com.railway.agent.common.ApiException;
import com.railway.agent.security.AuthUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 租户配额、并发、QPS 和 Token 计费基线。
 *
 * <p>月度总量以事务方式持久化，但 QPS 窗口仅保存在进程内，检查与扣减也不是 Redis 原子预占。
 * 多实例生产环境需要采用修订架构中的 Redis/Lua 计数器，并补充组织级和用户级配额。</p>
 */
@Service
public class QuotaService {
    /** 租户和用户组合的一秒 QPS 窗口。 */
    private record Window(long second, AtomicInteger count) {}
    /** 更新持久化配额计数并插入不可变用量记录。 */
    private final JdbcTemplate jdbc;
    /** 进程内 QPS 窗口；分布式部署时应替换为 Redis。 */
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    /** 注入关系型持久化依赖。 */
    public QuotaService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 返回租户上限、策略行和当前活跃运行数。 */
    public Map<String, Object> snapshot(AuthUser user) {
        List<Map<String, Object>> quotas = jdbc.queryForList("SELECT * FROM sys_tenant_quota WHERE tenant_id=? AND del_flag=0 ORDER BY scope_level,quota_id", user.tenantId());
        Map<String, Object> tenant = jdbc.queryForMap("SELECT monthly_token_limit,used_tokens,qps_limit,concurrent_run_limit,storage_limit_mb FROM sys_tenant WHERE tenant_id=? AND del_flag=0", user.tenantId());
        long running = jdbc.queryForObject("SELECT COUNT(*) FROM agt_run WHERE tenant_id=? AND state IN ('INIT','RUNNING','WAIT_TOOL') AND del_flag=0", Long.class, user.tenantId());
        tenant.put("runningRuns", running);
        tenant.put("policies", quotas);
        return tenant;
    }

    /** 执行前检查预计 Token 预算、活跃运行并发和用户 QPS。 */
    public void check(AuthUser user, int estimatedTokens) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM sys_tenant_quota WHERE tenant_id=? AND scope_level='TENANT' AND del_flag=0 ORDER BY quota_id LIMIT 1", user.tenantId());
        Map<String, Object> quota = rows.isEmpty()
                ? jdbc.queryForMap("SELECT monthly_token_limit,used_tokens,qps_limit,concurrent_run_limit FROM sys_tenant WHERE tenant_id=? AND del_flag=0", user.tenantId())
                : rows.get(0);
        long used = ((Number) quota.getOrDefault("used_tokens", 0)).longValue();
        long limit = ((Number) quota.getOrDefault("monthly_token_limit", Long.MAX_VALUE)).longValue();
        String policy = String.valueOf(quota.getOrDefault("exceed_policy", "BLOCK"));
        if ("BLOCK".equals(policy) && (used > limit || estimatedTokens > limit - used)) {
            throw ApiException.tooMany("Monthly token quota exceeded. Contact your administrator or wait for the next billing cycle.");
        }
        long running = jdbc.queryForObject("SELECT COUNT(*) FROM agt_run WHERE tenant_id=? AND state IN ('INIT','RUNNING','WAIT_TOOL') AND del_flag=0", Long.class, user.tenantId());
        if (running >= ((Number) quota.getOrDefault("concurrent_run_limit", 200)).longValue()) {
            throw ApiException.tooMany("Tenant concurrency limit reached. Please retry shortly.");
        }
        long second = System.currentTimeMillis() / 1000;
        String key = user.tenantId() + ":" + user.userId();
        // 墙上时钟秒数变化时，compute 会用新窗口替换旧窗口。
        Window window = windows.compute(key, (k, existing) -> existing == null || existing.second() != second ? new Window(second, new AtomicInteger()) : existing);
        int qps = ((Number) quota.getOrDefault("qps_limit", 100)).intValue();
        if (window.count().incrementAndGet() > qps) {
            throw ApiException.tooMany("QPS limit exceeded");
        }
    }

    /** 在本地事务中原子更新租户计数，并写入一条应用/运行/模型用量记录。 */
    @Transactional
    public void consume(AuthUser user, long appId, long runId, String modelCode, int promptTokens, int completionTokens, double cost) {
        LocalDate date = LocalDate.now();
        // 同时更新租户汇总和租户级策略，保证现有报表口径一致。
        jdbc.update("UPDATE sys_tenant SET used_tokens=used_tokens+? WHERE tenant_id=?", promptTokens + completionTokens, user.tenantId());
        jdbc.update("UPDATE sys_tenant_quota SET used_tokens=used_tokens+? WHERE tenant_id=? AND scope_level='TENANT'", promptTokens + completionTokens, user.tenantId());
        jdbc.update("INSERT INTO agt_token_usage(usage_id,tenant_id,app_id,run_id,user_id,model_code,prompt_tokens,completion_tokens,cost_amount,stat_date,create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,0)",
                com.railway.agent.common.SnowflakeId.next(), user.tenantId(), appId, runId, user.userId(), modelCode,
                promptTokens, completionTokens, cost, date.toString(), java.time.LocalDateTime.now(), java.time.LocalDateTime.now(), user.userId());
    }
}
