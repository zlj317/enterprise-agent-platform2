package com.railway.agent.scheduler.repository;

import com.railway.agent.contract.DomainEvent;
import com.railway.agent.contract.IdGenerator;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 调度数据访问层；只执行参数化 SQL，跨域表仅做候选只读扫描。 */
@Repository
public class SchedulerRepository {
    /** 单次后台扫描上限，避免策略或补偿任务形成长事务。 */
    private static final int SCAN_LIMIT = 100;
    /** JDBC 模板。 */
    private final JdbcTemplate jdbc;
    /** 事件载荷序列化器。 */
    private final ObjectMapper mapper;

    /** 注入数据库和 JSON 依赖。 */
    public SchedulerRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** 分页查询当前租户工作流；状态白名单由服务层校验。 */
    public List<Map<String, Object>> tasks(long tenantId, String state, int page, int size) {
        int safeSize = Math.min(500, Math.max(1, size));
        int safePage = Math.max(1, page);
        String filter = state == null ? "" : " AND state=?";
        Object[] arguments = state == null
                ? new Object[]{tenantId, safeSize, (safePage - 1) * safeSize}
                : new Object[]{tenantId, state, safeSize, (safePage - 1) * safeSize};
        return jdbc.queryForList("SELECT * FROM agt_workflow_task WHERE tenant_id=? AND del_flag=0"
                + filter + " ORDER BY create_time DESC,task_id DESC LIMIT ? OFFSET ?", arguments);
    }

    /** 统计当前租户工作流总数。 */
    public long countTasks(long tenantId, String state) {
        String filter = state == null ? "" : " AND state=?";
        Long count = state == null
                ? jdbc.queryForObject("SELECT COUNT(*) FROM agt_workflow_task WHERE tenant_id=? AND del_flag=0",
                        Long.class, tenantId)
                : jdbc.queryForObject("SELECT COUNT(*) FROM agt_workflow_task WHERE tenant_id=? AND del_flag=0"
                        + filter, Long.class, tenantId, state);
        return count == null ? 0 : count;
    }

    /** 创建文档批次任务；任务 ID 由调度域分配，其他服务只能保存返回的关联 ID。 */
    public void createDocumentTask(long taskId, long tenantId, long datasetId, long operatorId,
                                   int totalItems, LocalDateTime now) {
        jdbc.update("""
                INSERT INTO agt_workflow_task(task_id,tenant_id,task_type,biz_ref,total_items,done_items,
                failed_items,state,progress,operator_id,start_time,create_time,update_time,create_by,del_flag)
                VALUES(?,?,'DOCUMENT_BATCH',?,?,0,0,'RUNNING',0,?,?,?,?,?,0)
                """, taskId, tenantId, String.valueOf(datasetId), totalItems, operatorId,
                now, now, now, operatorId);
    }

    /** 取消尚无完成回执的文档批次；done_items 大于零时拒绝覆盖真实处理进度。 */
    public int cancelDocumentBatch(long tenantId, long taskId, LocalDateTime now) {
        return jdbc.update("""
                UPDATE agt_workflow_task SET state='CANCELLED',failed_items=0,progress=0,end_time=?,update_time=?
                WHERE tenant_id=? AND task_id=? AND task_type='DOCUMENT_BATCH' AND state='RUNNING'
                  AND done_items=0 AND failed_items=0 AND del_flag=0
                """, now, now, tenantId, taskId);
    }

    /** RUNNING 条件更新为 PAUSED，保留已经完成的进度和计数。 */
    public int pauseTask(long tenantId, long taskId, LocalDateTime now) {
        return jdbc.update("""
                UPDATE agt_workflow_task SET state='PAUSED',update_time=?
                WHERE tenant_id=? AND task_id=? AND state='RUNNING' AND del_flag=0
                """, now, tenantId, taskId);
    }

    /** PAUSED 条件更新为 RUNNING，并清除可能存在的历史结束时间。 */
    public int resumeTask(long tenantId, long taskId, LocalDateTime now) {
        return jdbc.update("""
                UPDATE agt_workflow_task SET state='RUNNING',end_time=NULL,update_time=?
                WHERE tenant_id=? AND task_id=? AND state='PAUSED' AND del_flag=0
                """, now, tenantId, taskId);
    }

    /** RUNNING 或 PAUSED 条件更新为 CANCELLED，不伪造未处理条目的失败计数。 */
    public int cancelTask(long tenantId, long taskId, LocalDateTime now) {
        return jdbc.update("""
                UPDATE agt_workflow_task SET state='CANCELLED',end_time=?,update_time=?
                WHERE tenant_id=? AND task_id=? AND state IN ('RUNNING','PAUSED') AND del_flag=0
                """, now, now, tenantId, taskId);
    }

    /** 保存当前重试事件 ID；同一任务多次重试时覆盖旧代次。 */
    public void saveRetryGeneration(long tenantId, long taskId, String retryEventId, LocalDateTime now) {
        // 先删后插由调用方事务包裹，避免使用 H2 专属 MERGE 而破坏 MySQL 兼容性。
        jdbc.update("DELETE FROM ms_workflow_retry WHERE task_id=?", taskId);
        jdbc.update("""
                INSERT INTO ms_workflow_retry(task_id,tenant_id,retry_event_id,create_time,update_time)
                VALUES(?,?,?,?,?)
                """, taskId, tenantId, retryEventId, now, now);
    }

    /** 读取当前重试代次；没有重试记录时返回空字符串。 */
    public String retryGeneration(long tenantId, long taskId) {
        List<String> values = jdbc.queryForList("""
                SELECT retry_event_id FROM ms_workflow_retry WHERE tenant_id=? AND task_id=?
                """, String.class, tenantId, taskId);
        return values.isEmpty() ? "" : values.get(0);
    }

    /** 原子累加文档完成数量，并在达到总数后写入 SUCCESS、PARTIAL_SUCCESS 或 FAILED。 */
    public int applyDocumentCompletion(long tenantId, long taskId, int succeeded, int failed, LocalDateTime now) {
        // 行锁后先在 Java 计算终态，避免 MySQL 与 H2 对同一 UPDATE 赋值顺序的差异。
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT total_items,done_items,failed_items,state FROM agt_workflow_task
                WHERE tenant_id=? AND task_id=? AND task_type='DOCUMENT_BATCH' AND state IN ('RUNNING','PAUSED') AND del_flag=0
                FOR UPDATE
                """, tenantId, taskId);
        if (rows.isEmpty()) {
            return 0;
        }
        Map<String, Object> row = rows.get(0);
        int total = integer(row.get("total_items"));
        int done = Math.min(total, integer(row.get("done_items")) + Math.max(0, succeeded));
        int failures = Math.min(total, integer(row.get("failed_items")) + Math.max(0, failed));
        boolean complete = total <= 0 || done + failures >= total;
        String state = complete ? (done <= 0 && failures > 0 ? "FAILED"
                : failures > 0 ? "PARTIAL_SUCCESS" : "SUCCESS")
                : "PAUSED".equals(text(row.get("state"))) ? "PAUSED" : "RUNNING";
        int progress = total <= 0 ? 100 : Math.min(100, (int) Math.round((done + failures) * 100.0 / total));
        return jdbc.update("""
                UPDATE agt_workflow_task SET done_items=?,failed_items=?,progress=?,state=?,end_time=?,update_time=?
                WHERE tenant_id=? AND task_id=? AND task_type='DOCUMENT_BATCH' AND state IN ('RUNNING','PAUSED') AND del_flag=0
                """, done, failures, progress, state, complete ? now : null, now, tenantId, taskId);
    }

    /** 重试未发现失败文档时结束任务，用于恢复回执丢失造成的 RUNNING 假象。 */
    public int completeEmptyDocumentRetry(long tenantId, long taskId, LocalDateTime now) {
        return jdbc.update("""
                UPDATE agt_workflow_task SET state='SUCCESS',progress=100,end_time=?,update_time=?
                WHERE tenant_id=? AND task_id=? AND task_type='DOCUMENT_BATCH'
                  AND state IN ('RUNNING','PAUSED') AND del_flag=0
                """, now, now, tenantId, taskId);
    }

    /** 读取租户拥有的单个任务。 */
    public Map<String, Object> task(long tenantId, long taskId) {
        return jdbc.queryForList("SELECT * FROM agt_workflow_task WHERE tenant_id=? AND task_id=? AND del_flag=0",
                        tenantId, taskId)
                .stream().findFirst().orElse(null);
    }

    /** 仅允许 FAILED 任务恢复运行；保留已完成条目，清空失败计数和结束时间。 */
    public int retryTask(long tenantId, long taskId, LocalDateTime now) {
        return jdbc.update("""
                UPDATE agt_workflow_task SET state='RUNNING',failed_items=0,end_time=NULL,
                start_time=COALESCE(start_time,?),update_time=?
                WHERE tenant_id=? AND task_id=? AND state='FAILED' AND del_flag=0
                """, now, now, tenantId, taskId);
    }

    /** 查询超过阈值的运行任务；start_time 为空时退回 create_time。 */
    public List<Map<String, Object>> stuckTasks(LocalDateTime cutoff) {
        return jdbc.queryForList("""
                SELECT tenant_id,task_id FROM agt_workflow_task
                WHERE state='RUNNING' AND del_flag=0 AND COALESCE(start_time,create_time)<?
                ORDER BY create_time LIMIT ?
                """, cutoff, SCAN_LIMIT);
    }

    /** 条件更新卡住任务，防止与人工重试并发时覆盖新状态。 */
    public int markStuckFailed(long tenantId, long taskId, LocalDateTime now) {
        return jdbc.update("""
                UPDATE agt_workflow_task SET state='FAILED',
                failed_items=GREATEST(total_items-done_items,failed_items),end_time=?,update_time=?
                WHERE tenant_id=? AND task_id=? AND state='RUNNING' AND del_flag=0
                """, now, now, tenantId, taskId);
    }

    /** 查询已到执行时间的启用策略；next_run_time 为空表示首次立即执行。 */
    public List<Map<String, Object>> duePolicies(LocalDateTime now) {
        return jdbc.queryForList("""
                SELECT * FROM sys_lifecycle_policy WHERE status=1 AND del_flag=0
                AND (next_run_time IS NULL OR next_run_time<=?) ORDER BY policy_id LIMIT ?
                """, now, SCAN_LIMIT);
    }

    /** 列出当前租户全部启用或停用的生命周期策略。 */
    public List<Map<String, Object>> policies(long tenantId) {
        return jdbc.queryForList("""
                SELECT * FROM sys_lifecycle_policy WHERE tenant_id=? AND del_flag=0
                ORDER BY policy_id
                """, tenantId);
    }

    /** 读取租户拥有的生命周期策略。 */
    public Map<String, Object> policy(long tenantId, long policyId) {
        return jdbc.queryForList("SELECT * FROM sys_lifecycle_policy WHERE tenant_id=? AND policy_id=? AND del_flag=0",
                        tenantId, policyId)
                .stream().findFirst().orElse(null);
    }

    /** 更新策略执行水位；影响条数由领域完成事件异步累加。 */
    public int markPolicyRun(long tenantId, long policyId, LocalDateTime now, LocalDateTime nextRun) {
        return jdbc.update("""
                UPDATE sys_lifecycle_policy SET last_run_time=?,next_run_time=?,update_time=?
                WHERE tenant_id=? AND policy_id=? AND status=1 AND del_flag=0
                """, now, nextRun, now, tenantId, policyId);
    }

    /** 写入策略级归档证据，真实资源处理结果由各领域事件回传。 */
    public void insertArchiveLog(long tenantId, long policyId, String resourceType, String action,
                                 String reason, LocalDateTime now) {
        jdbc.update("""
                INSERT INTO kb_archive_log(archive_id,tenant_id,resource_type,resource_id,action,reason,
                operator_id,create_time,update_time,create_by,del_flag)
                VALUES(?,?,?,?,?,?,0,?,?,0,0)
                """, IdGenerator.next(), tenantId, resourceType, policyId, action, reason, now, now);
    }

    /** 只读扫描已过期的 PENDING 审批；状态变更通过事件交 IAM 独占写入。 */
    public List<Map<String, Object>> expiredApprovals(LocalDateTime now) {
        return jdbc.queryForList("""
                SELECT approval_id,tenant_id FROM sys_approval
                WHERE state='PENDING' AND del_flag=0 AND expire_time IS NOT NULL AND expire_time<=?
                ORDER BY expire_time LIMIT ?
                """, now, SCAN_LIMIT);
    }

    /** 列出当前租户全部 Webhook 配置，秘密字段仅在投递时读取。 */
    public List<Map<String, Object>> webhooks(long tenantId) {
        return jdbc.queryForList("""
                SELECT webhook_id,name,url,events,status,retry_count,success_count,failed_count,last_delivery_time
                FROM sys_webhook WHERE tenant_id=? AND del_flag=0 ORDER BY webhook_id
                """, tenantId);
    }

    /** 读取单个 Webhook；投递方法内部使用包含 secret 的完整行。 */
    public Map<String, Object> webhook(long tenantId, long webhookId, boolean includeSecret) {
        String columns = includeSecret ? "*" : """
                webhook_id,name,url,events,status,retry_count,success_count,failed_count,last_delivery_time
                """;
        return jdbc.queryForList("SELECT " + columns + " FROM sys_webhook WHERE tenant_id=? AND webhook_id=? AND del_flag=0",
                        tenantId, webhookId)
                .stream().findFirst().orElse(null);
    }

    /** 查询启用且订阅目标事件的 Webhook；事件列表在内存中精确匹配，避免通配符误投。 */
    public List<Map<String, Object>> matchingWebhooks(long tenantId, String eventType) {
        return jdbc.queryForList("""
                SELECT * FROM sys_webhook WHERE tenant_id=? AND status=1 AND del_flag=0 ORDER BY webhook_id
                """, tenantId).stream().filter(row -> {
                    String events = String.valueOf(row.getOrDefault("events", ""));
                    for (String item : events.split(",")) {
                        if (eventType.equals(item.trim())) {
                            return true;
                        }
                    }
                    return false;
                }).toList();
    }

    /** 首次事件插入投递事实；唯一键冲突表示已经入队，返回 0。 */
    public long enqueueDelivery(long webhookId, DomainEvent event, int maxAttempts) {
        long deliveryId = IdGenerator.next();
        // 新建投递立即可发送；将首次到期时间略向前偏移，避免数据库时间精度舍入导致同刻领取偶发失败。
        LocalDateTime now = LocalDateTime.now();
        try {
            jdbc.update("""
                    INSERT INTO ms_webhook_delivery(delivery_id,webhook_id,tenant_id,event_id,event_type,payload,
                    state,attempts,max_attempts,next_retry_time,create_time,update_time)
                    VALUES(?,?,?,?,?,?,'PENDING',0,?,?,?,?)
                    """, deliveryId, webhookId, event.tenantId(), event.eventId(), event.eventType(),
                    mapper.writeValueAsString(event), Math.max(1, maxAttempts), now.minusSeconds(1), now, now);
            return deliveryId;
        } catch (DuplicateKeyException duplicate) {
            // 同一 Webhook 的同一事件只允许一条投递事实。
            return 0;
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to enqueue webhook delivery", ex);
        }
    }

    /** 查询到期投递并关联秘密；秘密只存在于当前方法内存，不写入响应 VO。 */
    public List<Map<String, Object>> dueDeliveries(LocalDateTime now, int limit) {
        return jdbc.queryForList("""
                SELECT d.*,w.url,w.secret,w.retry_count FROM ms_webhook_delivery d
                JOIN sys_webhook w ON w.webhook_id=d.webhook_id AND w.tenant_id=d.tenant_id AND w.del_flag=0
                WHERE (d.state IN ('PENDING','RETRY') OR (d.state='PROCESSING' AND d.lease_until<?))
                  AND d.next_retry_time<=?
                  AND (d.lease_until IS NULL OR d.lease_until<?)
                ORDER BY d.create_time LIMIT ?
                """, now, now, now, Math.min(100, Math.max(1, limit)));
    }

    /** 读取指定租户的一条待发送投递并关联秘密，供同步兼容测试精确领取。 */
    public Map<String, Object> deliveryForSend(long tenantId, long deliveryId) {
        return jdbc.queryForList("""
                SELECT d.*,w.url,w.secret,w.retry_count FROM ms_webhook_delivery d
                JOIN sys_webhook w ON w.webhook_id=d.webhook_id AND w.tenant_id=d.tenant_id AND w.del_flag=0
                WHERE d.tenant_id=? AND d.delivery_id=?
                """, tenantId, deliveryId).stream().findFirst().orElse(null);
    }

    /** 条件领取投递租约；多实例同时扫描时只有一个能成功。 */
    public int claimDelivery(long deliveryId, LocalDateTime now, LocalDateTime leaseUntil) {
        return jdbc.update("""
                UPDATE ms_webhook_delivery SET state='PROCESSING',lease_until=?,update_time=?
                WHERE delivery_id=? AND (state IN ('PENDING','RETRY')
                  OR (state='PROCESSING' AND lease_until<?))
                  AND next_retry_time<=? AND (lease_until IS NULL OR lease_until<?)
                """, leaseUntil, now, deliveryId, now, now, now);
    }

    /** 标记投递成功并清除租约。 */
    public void completeDelivery(long deliveryId, LocalDateTime now) {
        jdbc.update("""
                UPDATE ms_webhook_delivery SET state='SUCCESS',delivered_time=?,lease_until=NULL,
                last_error=NULL,update_time=? WHERE delivery_id=?
                """, now, now, deliveryId);
    }

    /** 标记投递失败；达到最大次数后终止，否则按调用方计算的退避时间重试。 */
    public void failDelivery(long deliveryId, String state, LocalDateTime nextRetry,
                             String error, LocalDateTime now) {
        jdbc.update("""
                UPDATE ms_webhook_delivery SET state=?,attempts=attempts+1,next_retry_time=?,
                lease_until=NULL,last_error=?,update_time=? WHERE delivery_id=?
                """, state, nextRetry, truncate(error, 1000), now, deliveryId);
    }

    /** 累加 Webhook 成功或失败计数，并更新最近投递时间。 */
    public void incrementWebhook(long tenantId, long webhookId, boolean success, LocalDateTime now) {
        String column = success ? "success_count=success_count+1" : "failed_count=failed_count+1";
        jdbc.update("UPDATE sys_webhook SET " + column + ",last_delivery_time=?,update_time=? WHERE tenant_id=? AND webhook_id=?",
                now, now, tenantId, webhookId);
    }

    /** 读取单条投递事实，供手动测试接口返回稳定回执。 */
    public Map<String, Object> delivery(long tenantId, long deliveryId) {
        return jdbc.queryForList("""
                SELECT delivery_id,webhook_id,event_id,event_type,state,attempts,max_attempts,
                next_retry_time,last_error,delivered_time,create_time
                FROM ms_webhook_delivery WHERE tenant_id=? AND delivery_id=?
                """, tenantId, deliveryId).stream().findFirst().orElse(null);
    }

    /** 分页查询投递事实，不返回 payload 和 secret。 */
    public List<Map<String, Object>> deliveries(long tenantId, int page, int size) {
        int safeSize = Math.min(500, Math.max(1, size));
        int safePage = Math.max(1, page);
        return jdbc.queryForList("""
                SELECT delivery_id,webhook_id,event_id,event_type,state,attempts,max_attempts,
                next_retry_time,last_error,delivered_time,create_time
                FROM ms_webhook_delivery WHERE tenant_id=? ORDER BY create_time DESC LIMIT ? OFFSET ?
                """, tenantId, safeSize, (safePage - 1) * safeSize);
    }

    /** 统计当前租户投递事实总数。 */
    public long countDeliveries(long tenantId) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM ms_webhook_delivery WHERE tenant_id=?",
                Long.class, tenantId);
        return count == null ? 0 : count;
    }

    /** 插入或累加事件指标；唯一键冲突时走更新分支，适配 H2 与 MySQL。 */
    public void upsertMetric(long tenantId, LocalDate date, String type, String dimension,
                             long runs, long successes, long failures, long items,
                             long tokens, double cost, LocalDateTime now) {
        try {
            jdbc.update("""
                    INSERT INTO ms_dashboard_metric(metric_id,tenant_id,stat_date,metric_type,dimension_key,
                    run_count,success_count,failed_count,item_count,token_count,cost_amount,update_time)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                    """, IdGenerator.next(), tenantId, date.toString(), type, dimension, runs, successes,
                    failures, items, tokens, cost, now);
        } catch (DuplicateKeyException duplicate) {
            jdbc.update("""
                    UPDATE ms_dashboard_metric SET run_count=run_count+?,success_count=success_count+?,
                    failed_count=failed_count+?,item_count=item_count+?,token_count=token_count+?,
                    cost_amount=cost_amount+?,update_time=?
                    WHERE tenant_id=? AND stat_date=? AND metric_type=? AND dimension_key=?
                    """, runs, successes, failures, items, tokens, cost, now,
                    tenantId, date.toString(), type, dimension);
        }
    }

    /** 查询最近指定天数的聚合指标。 */
    public List<Map<String, Object>> metrics(long tenantId, LocalDate since) {
        return jdbc.queryForList("""
                SELECT * FROM ms_dashboard_metric WHERE tenant_id=? AND stat_date>=?
                ORDER BY stat_date DESC,metric_type,dimension_key LIMIT 1000
                """, tenantId, since.toString());
    }

    /** 按日期汇总运行与 Token 投影，供兼容看板生成连续七日趋势。 */
    public List<Map<String, Object>> dashboardTrend(long tenantId, LocalDate since) {
        return jdbc.queryForList("""
                SELECT stat_date,
                       COALESCE(SUM(CASE WHEN metric_type='AGENT_RUN' THEN run_count ELSE 0 END),0) AS runs,
                       COALESCE(SUM(CASE WHEN metric_type='TOKEN_USAGE' THEN token_count ELSE 0 END),0) AS tokens,
                       COALESCE(SUM(CASE WHEN metric_type='TOKEN_USAGE' THEN cost_amount ELSE 0 END),0) AS cost
                FROM ms_dashboard_metric
                WHERE tenant_id=? AND stat_date>=?
                GROUP BY stat_date ORDER BY stat_date
                """, tenantId, since.toString());
    }

    /** 汇总全部历史应用运行与 Token 投影，并按运行数返回前十名。 */
    public List<Map<String, Object>> dashboardRanking(long tenantId) {
        return jdbc.queryForList("""
                SELECT dimension_key,
                       COALESCE(SUM(CASE WHEN metric_type='AGENT_RUN' THEN run_count ELSE 0 END),0) AS runs,
                       COALESCE(SUM(CASE WHEN metric_type='TOKEN_USAGE' THEN token_count ELSE 0 END),0) AS tokens
                FROM ms_dashboard_metric
                WHERE tenant_id=? AND dimension_key<>''
                  AND metric_type IN ('AGENT_RUN','TOKEN_USAGE')
                GROUP BY dimension_key
                ORDER BY runs DESC,tokens DESC,dimension_key LIMIT 10
                """, tenantId);
    }

    /** 按状态汇总任务，避免看板一次拉取全部任务行。 */
    public List<Map<String, Object>> taskSummary(long tenantId) {
        return jdbc.queryForList("""
                SELECT state,COUNT(*) AS count FROM agt_workflow_task
                WHERE tenant_id=? AND del_flag=0 GROUP BY state ORDER BY state
                """, tenantId);
    }

    /** 按状态汇总 Webhook 投递。 */
    public List<Map<String, Object>> deliverySummary(long tenantId) {
        return jdbc.queryForList("""
                SELECT state,COUNT(*) AS count FROM ms_webhook_delivery
                WHERE tenant_id=? GROUP BY state ORDER BY state
                """, tenantId);
    }

    /** 汇总生命周期策略和归档证据数量。 */
    public Map<String, Object> lifecycleSummary(long tenantId) {
        Map<String, Object> result = new LinkedHashMap<>();
        Long policies = jdbc.queryForObject("SELECT COUNT(*) FROM sys_lifecycle_policy WHERE tenant_id=? AND del_flag=0",
                Long.class, tenantId);
        Long archives = jdbc.queryForObject("SELECT COUNT(*) FROM kb_archive_log WHERE tenant_id=? AND del_flag=0",
                Long.class, tenantId);
        result.put("policies", policies == null ? 0 : policies);
        result.put("archives", archives == null ? 0 : archives);
        return result;
    }

    /** 查询归档证据列表。 */
    public List<Map<String, Object>> archiveLogs(long tenantId) {
        return jdbc.queryForList("""
                SELECT * FROM kb_archive_log WHERE tenant_id=? AND del_flag=0
                ORDER BY create_time DESC LIMIT 500
                """, tenantId);
    }

    /** 领域完成事件到达后累加策略影响条数，并写入生命周期指标。 */
    public void recordLifecycleCompletion(long tenantId, long policyId, String resourceType,
                                          long affected, LocalDateTime now) {
        jdbc.update("""
                UPDATE sys_lifecycle_policy SET affected_count=affected_count+?,update_time=?
                WHERE tenant_id=? AND policy_id=? AND del_flag=0
                """, affected, now, tenantId, policyId);
        upsertMetric(tenantId, now.toLocalDate(), "LIFECYCLE", resourceType, 1, 0, 0, affected, 0, 0, now);
    }

    /** 空值安全地读取状态文本。 */
    private String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 安全将数据库值转换为整数。 */
    private int integer(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }

    /** 将数据库值转换为 LocalDateTime，空值保持为 null。 */
    private LocalDateTime time(Object value) {
        return value instanceof Timestamp timestamp ? timestamp.toLocalDateTime()
                : value instanceof LocalDateTime dateTime ? dateTime : null;
    }

    /** 限制错误文本长度，避免数据库字段溢出或泄露超大响应。 */
    private String truncate(String value, int maxLength) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }
}
