package com.railway.agent.scheduler.service.impl;

import com.railway.agent.common.AccessControl;
import com.railway.agent.common.IdempotencyService;
import com.railway.agent.common.InternalServiceClient;
import com.railway.agent.common.JsonNumbers;
import com.railway.agent.common.event.OutboxRepository;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.contract.IdGenerator;
import com.railway.agent.contract.PageResult;
import com.railway.agent.scheduler.config.SchedulerProperties;
import com.railway.agent.scheduler.repository.SchedulerRepository;
import com.railway.agent.scheduler.service.SchedulerService;
import com.railway.agent.scheduler.vo.DashboardVO;
import com.railway.agent.scheduler.vo.LifecyclePolicyVO;
import com.railway.agent.scheduler.vo.SchedulerRunVO;
import com.railway.agent.scheduler.vo.WebhookDeliveryVO;
import com.railway.agent.scheduler.vo.WebhookVO;
import com.railway.agent.scheduler.vo.WorkflowTaskVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 调度业务实现；事务、权限、幂等、Outbox 和 Webhook 安全规则集中在本层。 */
@Service
@Transactional(readOnly = true)
public class SchedulerServiceImpl implements SchedulerService {
    /** 合法任务状态白名单，阻断任意字符串进入 SQL 筛选。 */
    private static final Set<String> TASK_STATES = Set.of("INIT", "RUNNING", "PAUSED", "SUCCESS", "PARTIAL_SUCCESS", "FAILED", "CANCELLED");
    /** 合法生命周期动作；AUDIT 的不可篡改限制由消费端进一步判断。 */
    private static final Set<String> LIFECYCLE_ACTIONS = Set.of("ARCHIVE", "PURGE");
    /** 工作流详情允许返回的文档字段，防止跨域响应意外携带对象存储路径。 */
    private static final List<String> DOCUMENT_FIELDS = List.of("doc_id", "file_name", "file_type",
            "parse_status", "parse_msg", "chunk_count", "create_time", "update_time");
    /** 可空 parse_msg 在 non_null 序列化下会缺省，其余核心字段必须存在。 */
    private static final Set<String> REQUIRED_DOCUMENT_FIELDS = Set.of("doc_id", "file_name", "file_type",
            "parse_status", "chunk_count", "create_time", "update_time");
    /** 日志器仅记录安全摘要，不输出 Webhook 秘密或完整事件载荷。 */
    private static final Logger LOGGER = LoggerFactory.getLogger(SchedulerServiceImpl.class);
    /** 调度仓库。 */
    private final SchedulerRepository repository;
    /** 与业务变更同库的 Outbox。 */
    private final OutboxRepository outbox;
    /** 手动写接口持久化幂等。 */
    private final IdempotencyService idempotency;
    /** 后台逐租户、逐任务事务模板。 */
    private final TransactionTemplate transactions;
    /** Webhook 配置。 */
    private final SchedulerProperties properties;
    /** Webhook HTTP 客户端。 */
    private final HttpClient httpClient;
    /** 跨域读取 RAG 文档投影的签名内部客户端。 */
    private final InternalServiceClient internal;

    /** 注入调度领域依赖。 */
    public SchedulerServiceImpl(SchedulerRepository repository, OutboxRepository outbox,
                                IdempotencyService idempotency, TransactionTemplate transactions,
                                SchedulerProperties properties, HttpClient httpClient,
                                InternalServiceClient internal) {
        this.repository = repository;
        this.outbox = outbox;
        this.idempotency = idempotency;
        this.transactions = transactions;
        this.properties = properties;
        this.httpClient = httpClient;
        this.internal = internal;
    }

    /** 校验租户和报表权限后分页查询工作流。 */
    @Override
    public PageResult<WorkflowTaskVO> tasks(CallContext context, String state, int page, int size) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "report:view");
        if (state != null && !TASK_STATES.contains(state.toUpperCase(Locale.ROOT))) {
            throw ApiException.badRequest("Unsupported workflow state");
        }
        String normalized = state == null ? null : state.toUpperCase(Locale.ROOT);
        List<WorkflowTaskVO> records = repository.tasks(context.tenantId(), normalized, page, size).stream()
                .map(this::workflowTask).toList();
        return PageResult.of(records, repository.countTasks(context.tenantId(), normalized), page, size);
    }

    /** 失败任务恢复运行与重试事件在同一事务提交，重复请求返回首次回执。 */
    @Override
    @Transactional
    public SchedulerRunVO retryTask(CallContext context, long taskId, String idempotencyKey) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "integration:manage");
        requireKey(idempotencyKey);
        idempotency.execute("workflow-retry", idempotencyKey, taskId, () -> {
            Map<String, Object> task = repository.task(context.tenantId(), taskId);
            if (task == null) {
                throw ApiException.notFound("Workflow task not found");
            }
            if (!"FAILED".equals(text(task.get("state")))) {
                throw ApiException.conflict("Only failed workflow tasks can be retried");
            }
            LocalDateTime now = LocalDateTime.now();
            int updated = repository.retryTask(context.tenantId(), taskId, now);
            if (updated != 1) {
                throw ApiException.conflict("Workflow task state changed during retry");
            }
            // 重试事件 ID 同时作为代次令牌，文档完成事件必须回传它才能更新任务。
            DomainEvent retryEvent = event("workflow.retry.requested.v1", String.valueOf(taskId),
                    context.tenantId(), Map.of("taskId", taskId, "taskType", text(task.get("task_type")),
                            "bizRef", text(task.get("biz_ref")), "operatorId", context.userId(),
                            "retryEventId", IdGenerator.nextHex()), context.traceId());
            repository.saveRetryGeneration(context.tenantId(), taskId,
                    String.valueOf(retryEvent.payload().get("retryEventId")), now);
            outbox.append(retryEvent);
            return Map.of("taskId", taskId, "state", "RUNNING");
        });
        return SchedulerRunVO.success("WORKFLOW_RETRY", 1);
    }

    /** 创建文档批次任务并持久化幂等回执，供 RAG 在上传事务中关联 task_id。 */
    @Override
    @Transactional
    public Map<String, Object> createDocumentBatch(CallContext context, long datasetId, int totalItems,
                                                   String idempotencyKey) {
        AccessControl.requireTenant(context);
        requireKey(idempotencyKey);
        if (datasetId <= 0 || totalItems <= 0 || totalItems > 500) {
            throw ApiException.badRequest("Invalid document batch");
        }
        return idempotency.execute("document-batch", idempotencyKey, Map.of("datasetId", datasetId,
                        "totalItems", totalItems), () -> {
                    long taskId = IdGenerator.next();
                    LocalDateTime now = LocalDateTime.now();
                    repository.createDocumentTask(taskId, context.tenantId(), datasetId,
                            context.userId(), totalItems, now);
                    return Map.of("taskId", taskId, "state", "RUNNING", "totalItems", totalItems);
                });
    }

    /** 仅取消仍无完成回执的 RUNNING 批次，避免补偿覆盖已开始处理的文档任务。 */
    @Override
    @Transactional
    public boolean cancelDocumentBatch(CallContext context, long taskId) {
        AccessControl.requireTenant(context);
        if (taskId <= 0) {
            throw ApiException.badRequest("Invalid document task");
        }
        return repository.cancelDocumentBatch(context.tenantId(), taskId, LocalDateTime.now()) == 1;
    }

    /** 返回去除内部载荷和存储路径的任务详情，供前端直接轮询。 */
    @Override
    public Map<String, Object> task(CallContext context, long taskId) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "kb:manage");
        Map<String, Object> task = repository.task(context.tenantId(), taskId);
        if (task == null) {
            throw ApiException.notFound("Workflow task not found");
        }
        Map<String, Object> safe = new LinkedHashMap<>(task);
        safe.remove("payload");
        safe.remove("result_path");
        // 仅文档批次需要跨域聚合；其他任务返回空列表以保持单体接口形状。
        safe.put("documents", "DOCUMENT_BATCH".equals(text(task.get("task_type")))
                ? ragDocuments(context, taskId)
                : List.of());
        return safe;
    }

    /** 通过签名内部接口读取 RAG 文档投影，并再次执行字段白名单过滤。 */
    private List<Map<String, Object>> ragDocuments(CallContext context, long taskId) {
        CallContext previous = CallContextHolder.current();
        CallContextHolder.set(context);
        try {
            List<?> rows = internal.get("enterprise-agent-rag", "/internal/rag/workflows/" + taskId + "/documents",
                    List.class);
            if (rows == null) {
                throw unavailableDocuments();
            }
            List<Map<String, Object>> documents = new ArrayList<>(rows.size());
            for (Object row : rows) {
                if (!(row instanceof Map<?, ?> document)
                        || !document.keySet().containsAll(REQUIRED_DOCUMENT_FIELDS)) {
                    throw unavailableDocuments();
                }
                Map<String, Object> safe = new LinkedHashMap<>();
                for (String field : DOCUMENT_FIELDS) {
                    safe.put(field, document.get(field));
                }
                documents.add(safe);
            }
            return List.copyOf(documents);
        } finally {
            // 无论成功或失败都恢复线程身份，避免线程池复用造成跨租户上下文泄漏。
            CallContextHolder.set(previous);
        }
    }

    /** 构造受控的 RAG 依赖不可用错误，不把空列表伪装成正常业务结果。 */
    private ApiException unavailableDocuments() {
        return new ApiException(503, "RAG document projection is unavailable", "INTERNAL_ERROR",
                "DEPENDENCY_UNAVAILABLE");
    }

    /** 内部状态查询只依赖服务签名和租户上下文，不要求浏览器权限。 */
    @Override
    public Map<String, Object> taskState(CallContext context, long taskId) {
        AccessControl.requireTenant(context);
        Map<String, Object> task = repository.task(context.tenantId(), taskId);
        if (task == null) {
            throw ApiException.notFound("Workflow task not found");
        }
        return Map.of("taskId", taskId, "state", text(task.get("state")));
    }

    /** 暂停操作与 Outbox 事件同事务提交，网络重试返回首次任务快照。 */
    @Override
    @Transactional
    public Map<String, Object> pauseTask(CallContext context, long taskId, String idempotencyKey) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "kb:manage");
        requireKey(idempotencyKey);
        idempotency.execute("workflow-pause", idempotencyKey, taskId, () -> {
            Map<String, Object> task = repository.task(context.tenantId(), taskId);
            if (task == null) {
                throw ApiException.notFound("Workflow task not found");
            }
            if (!"RUNNING".equals(text(task.get("state")))) {
                throw ApiException.conflict("Only running tasks can be paused");
            }
            LocalDateTime now = LocalDateTime.now();
            if (repository.pauseTask(context.tenantId(), taskId, now) != 1) {
                throw ApiException.conflict("Workflow task state changed during pause");
            }
            outbox.append(event("workflow.paused.v1", String.valueOf(taskId), context.tenantId(),
                    Map.of("taskId", taskId, "operatorId", context.userId()), context.traceId()));
            return Map.of("taskId", taskId, "state", "PAUSED");
        });
        return task(context, taskId);
    }

    /** 恢复任务后发布领域事件，由 RAG 消费并重新排队未完成文档。 */
    @Override
    @Transactional
    public Map<String, Object> resumeTask(CallContext context, long taskId, String idempotencyKey) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "kb:manage");
        requireKey(idempotencyKey);
        idempotency.execute("workflow-resume", idempotencyKey, taskId, () -> {
            Map<String, Object> task = repository.task(context.tenantId(), taskId);
            if (task == null) {
                throw ApiException.notFound("Workflow task not found");
            }
            if (!"PAUSED".equals(text(task.get("state")))) {
                throw ApiException.conflict("Only paused tasks can be resumed");
            }
            LocalDateTime now = LocalDateTime.now();
            if (repository.resumeTask(context.tenantId(), taskId, now) != 1) {
                throw ApiException.conflict("Workflow task state changed during resume");
            }
            outbox.append(event("workflow.resume.requested.v1", String.valueOf(taskId), context.tenantId(),
                    Map.of("taskId", taskId, "taskType", text(task.get("task_type")),
                            "operatorId", context.userId()), context.traceId()));
            return Map.of("taskId", taskId, "state", "RUNNING");
        });
        return task(context, taskId);
    }

    /** 取消活跃任务并发布清理请求；RAG 独占文档和切片的状态变更。 */
    @Override
    @Transactional
    public Map<String, Object> cancelTask(CallContext context, long taskId, String idempotencyKey) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "kb:manage");
        requireKey(idempotencyKey);
        idempotency.execute("workflow-cancel", idempotencyKey, taskId, () -> {
            Map<String, Object> task = repository.task(context.tenantId(), taskId);
            if (task == null) {
                throw ApiException.notFound("Workflow task not found");
            }
            String state = text(task.get("state"));
            if (!"RUNNING".equals(state) && !"PAUSED".equals(state)) {
                throw ApiException.conflict("Only active tasks can be cancelled");
            }
            LocalDateTime now = LocalDateTime.now();
            if (repository.cancelTask(context.tenantId(), taskId, now) != 1) {
                throw ApiException.conflict("Workflow task state changed during cancellation");
            }
            outbox.append(event("workflow.cancel.requested.v1", String.valueOf(taskId), context.tenantId(),
                    Map.of("taskId", taskId, "taskType", text(task.get("task_type")),
                            "operatorId", context.userId()), context.traceId()));
            return Map.of("taskId", taskId, "state", "CANCELLED");
        });
        return task(context, taskId);
    }

    /** 返回状态分布和失败总数，供工作流运维页快速定位。 */
    @Override
    public Map<String, Object> workflowOverview(CallContext context) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "report:view");
        List<Map<String, Object>> states = repository.taskSummary(context.tenantId());
        long failed = states.stream().filter(row -> "FAILED".equals(text(row.get("state"))))
                .mapToLong(row -> number(row.get("count"))).sum();
        return Map.of("states", states, "failed", failed);
    }

    /** 生命周期策略属于管理面，读取前校验专用权限。 */
    @Override
    public List<LifecyclePolicyVO> policies(CallContext context) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "lifecycle:manage");
        return repository.policies(context.tenantId()).stream().map(this::lifecyclePolicy).toList();
    }

    /** 手动触发策略；实际归档/清除动作由资源所属服务消费事件后执行。 */
    @Override
    @Transactional
    public SchedulerRunVO runPolicy(CallContext context, long policyId, String idempotencyKey) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "lifecycle:manage");
        requireKey(idempotencyKey);
        idempotency.execute("lifecycle-run", idempotencyKey, policyId, () -> {
            Map<String, Object> policy = repository.policy(context.tenantId(), policyId);
            if (policy == null) {
                throw ApiException.notFound("Lifecycle policy not found");
            }
            executePolicy(policy, context);
            return Map.of("policyId", policyId, "state", "REQUESTED");
        });
        return SchedulerRunVO.success("LIFECYCLE_MANUAL", 1);
    }

    /** 幂等请求全部启用的生命周期策略；响应不把历史影响数伪装成本次处理数。 */
    @Override
    @Transactional
    public Map<String, Object> runLifecycle(CallContext context, String idempotencyKey) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "lifecycle:manage");
        requireKey(idempotencyKey);
        return idempotency.execute("governance-lifecycle-run", idempotencyKey, "ALL_ENABLED", () -> {
            List<Map<String, Object>> enabled = repository.policies(context.tenantId()).stream()
                    .filter(policy -> number(policy.get("status")) == 1)
                    .filter(policy -> LIFECYCLE_ACTIONS.contains(text(policy.get("action"))))
                    .toList();
            // 每个策略的状态水位、归档证据和领域事件在同一幂等事务内提交。
            for (Map<String, Object> policy : enabled) {
                executePolicy(policy, context);
            }
            return Map.of("affected", 0, "policies", enabled.size(), "mode", "ASYNC_REQUESTED");
        });
    }

    /** 归档证据只读返回，避免通用 CRUD 伪造历史。 */
    @Override
    public List<Map<String, Object>> archiveLogs(CallContext context) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "lifecycle:manage");
        return repository.archiveLogs(context.tenantId());
    }

    /** 汇总调度域事件投影与运维计数，不跨域查询业务明细。 */
    @Override
    public DashboardVO dashboard(CallContext context, int days) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "report:view");
        int safeDays = Math.min(90, Math.max(1, days));
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("tasks", repository.taskSummary(context.tenantId()));
        summary.put("deliveries", repository.deliverySummary(context.tenantId()));
        summary.put("lifecycle", repository.lifecycleSummary(context.tenantId()));
        summary.put("days", safeDays);
        return new DashboardVO(summary, repository.metrics(context.tenantId(),
                LocalDate.now().minusDays(safeDays - 1L)));
    }

    /** 聚合各领域当前存量与调度域事件投影，返回单体控制台兼容的运营看板。 */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Map<String, Object> compatibleDashboard(CallContext context) {
        // 披露任何跨域指标前同时校验租户和看板权限。
        AccessControl.requireTenant(context);
        AccessControl.require(context, "dashboard:view");
        CallContext previous = CallContextHolder.current();
        CallContextHolder.set(context);
        try {
            // 当前存量只能由资源所属服务提供，调度服务不直查其他领域业务表。
            Map<String, Object> publishedApps = internalSummary("enterprise-agent-core", "apps", "status", "1");
            Map<String, Object> sessions = internalSummary("enterprise-agent-core", "sessions", null, null);
            Map<String, Object> runs = internalSummary("enterprise-agent-core", "runs", null, null);
            Map<String, Object> successfulRuns = internalSummary("enterprise-agent-core", "runs", "state", "SUCCESS");
            Map<String, Object> usage = internalSummary("enterprise-agent-llm", "token-usage", null, null,
                    "prompt_tokens", "completion_tokens", "cost_amount");
            Map<String, Object> activeUsers = internalSummary("enterprise-agent-iam", "users", "status", "1");
            Map<String, Object> pendingApprovals = internalSummary("enterprise-agent-iam", "approvals", "state", "PENDING");
            Map<String, Object> riskHits = internalSummary("enterprise-agent-audit", "risk-hits", null, null);
            Map<String, Object> quotaRecord = internalFirst("enterprise-agent-quota", "quotas", "scope_level", "TENANT");

            // 成功率与单体保持相同口径：没有运行记录时展示 100%，否则保留两位小数。
            long runCount = summaryCount(runs);
            long successCount = summaryCount(successfulRuns);
            double successRate = runCount == 0 ? 100.0 : Math.round(successCount * 10000.0 / runCount) / 100.0;
            long promptTokens = summaryNumber(usage, "prompt_tokens");
            long completionTokens = summaryNumber(usage, "completion_tokens");
            long tokens;
            try {
                // 精确加法避免大额累计 Token 静默溢出。
                tokens = Math.addExact(promptTokens, completionTokens);
            } catch (ArithmeticException ex) {
                throw unavailableDashboard();
            }
            long approvalCount = summaryCount(pendingApprovals);
            long riskCount = summaryCount(riskHits);
            long runningTasks = repository.taskSummary(context.tenantId()).stream()
                    .filter(row -> "RUNNING".equals(text(row.get("state"))))
                    .mapToLong(row -> requiredLong(row.get("count"))).sum();

            // 使用有序 Map 保持与单体前端一致的核心字段形状。
            Map<String, Object> stats = new LinkedHashMap<>();
            stats.put("publishedApps", summaryCount(publishedApps));
            stats.put("sessions", summaryCount(sessions));
            stats.put("runs", runCount);
            stats.put("successRate", successRate);
            stats.put("tokens", tokens);
            stats.put("cost", summaryDecimal(usage, "cost_amount"));
            stats.put("activeUsers", summaryCount(activeUsers));
            stats.put("pendingApprovals", approvalCount);
            stats.put("riskHits", riskCount);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("stats", stats);
            result.put("trend", dashboardTrend(context.tenantId()));
            result.put("ranking", dashboardRanking(context));
            result.put("alerts", dashboardAlerts(context, approvalCount, riskCount, runningTasks));
            result.put("quota", dashboardQuota(quotaRecord));
            // 当前仅返回展示基线，不能冒充 Actuator 或 SkyWalking 的实时探针结果。
            result.put("systemHealth", baselineSystemHealth());
            return result;
        } finally {
            // 无论聚合成功或依赖失败，都恢复线程池复用前的原身份。
            CallContextHolder.set(previous);
        }
    }

    /** 聚合治理总览；所有跨域读取都在无事务状态下完成，避免内部 HTTP 占用数据库连接。 */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Map<String, Object> governanceReport(CallContext context) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "report:view");
        // 总览内嵌用量，权限必须在依赖聚合前校验，避免把调用方的 403 误报为下游 503。
        AccessControl.require(context, "usage:view");
        CallContext previous = CallContextHolder.current();
        CallContextHolder.set(context);
        try {
            // 总览计数与单体保持一致：应用和用户统计全部未删除记录，不额外筛选发布状态。
            Map<String, Object> counts = new LinkedHashMap<>();
            counts.put("apps", summaryCount(internalSummary("enterprise-agent-core", "apps", null, null)));
            counts.put("runs", summaryCount(internalSummary("enterprise-agent-core", "runs", null, null)));
            counts.put("users", summaryCount(internalSummary("enterprise-agent-iam", "users", null, null)));
            counts.put("pendingApprovals", summaryCount(internalSummary("enterprise-agent-iam", "approvals", "state", "PENDING")));
            counts.put("riskHits", summaryCount(internalSummary("enterprise-agent-audit", "risk-hits", null, null)));
            Map<String, Object> evaluations = internalSummary("enterprise-agent-core", "eval-results", null, null,
                    "final_score");
            long evalCount = summaryCount(evaluations);
            BigDecimal scoreSum = requiredDecimal(summarySums(evaluations).get("final_score"));
            double evalScore = evalCount == 0 ? 0.0 : scoreSum.divide(BigDecimal.valueOf(evalCount),
                    2, java.math.RoundingMode.HALF_UP).doubleValue();
            counts.put("evalScore", evalScore);

            // 合规和灾备表由安全域独占，调度服务只消费其内部只读分组。
            Map<String, Object> security = internal.get("enterprise-agent-audit", "/internal/audit/governance-summary", Map.class);
            if (security == null) {
                throw unavailableGovernance();
            }
            List<Map<String, Object>> compliance = governanceGroups(security.get("compliance"), false);
            List<Map<String, Object>> disasterRecovery = governanceGroups(security.get("disasterRecovery"), true);
            return Map.of("counts", counts, "compliance", compliance,
                    "disasterRecovery", disasterRecovery, "usage", governanceUsage(context, 30));
        } catch (RuntimeException ex) {
            // 任一核心投影缺失都返回受控 503，不把部分数据伪装成完整总览。
            throw unavailableGovernance();
        } finally {
            CallContextHolder.set(previous);
        }
    }

    /** 校验合规或灾备分组，并只保留治理页需要的稳定字段。 */
    private List<Map<String, Object>> governanceGroups(Object value, boolean disasterRecovery) {
        if (!(value instanceof List<?> rows) || rows.size() > 5000) {
            throw unavailableGovernance();
        }
        List<Map<String, Object>> result = new ArrayList<>(rows.size());
        for (Object item : rows) {
            if (!(item instanceof Map<?, ?> row) || !row.containsKey("status") || !row.containsKey("count")) {
                throw unavailableGovernance();
            }
            String status = text(row.get("status"));
            long count = requiredLong(row.get("count"));
            if (status.isBlank()) {
                throw unavailableGovernance();
            }
            Map<String, Object> group = new LinkedHashMap<>();
            group.put("status", status);
            if (disasterRecovery) {
                if (!row.containsKey("drill_result")) {
                    throw unavailableGovernance();
                }
                group.put("drill_result", row.get("drill_result"));
            }
            group.put("count", count);
            result.add(group);
        }
        return List.copyOf(result);
    }

    /** 返回治理页用量曲线；应用名称由 Agent Core 当前事实补齐。 */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Map<String, Object> governanceUsage(CallContext context, int days) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "usage:view");
        int safeDays = Math.max(1, Math.min(days, 90));
        CallContext previous = CallContextHolder.current();
        CallContextHolder.set(context);
        try {
            Map<String, Object> usage = internal.get("enterprise-agent-llm", "/internal/model/usage?days=" + safeDays, Map.class);
            if (usage == null) {
                throw unavailableGovernance();
            }
            List<Map<String, Object>> daily = governanceUsageRows(usage.get("daily"),
                    List.of("stat_date", "prompt_tokens", "completion_tokens", "cost"), context, false);
            List<Map<String, Object>> byModel = governanceUsageRows(usage.get("byModel"),
                    List.of("model_code", "tokens", "cost", "runs"), context, false);
            List<Map<String, Object>> byApp = governanceUsageRows(usage.get("byApp"),
                    List.of("app_id", "tokens", "cost"), context, true);
            Map<String, Object> quota = internalFirst("enterprise-agent-quota", "quotas", "scope_level", "TENANT");
            return Map.of("daily", daily, "byModel", byModel, "byApp", byApp,
                    "quota", dashboardQuota(quota));
        } catch (RuntimeException ex) {
            throw unavailableGovernance();
        } finally {
            CallContextHolder.set(previous);
        }
    }

    /** 校验用量行结构、数值和批量上限，并按需补全应用名称。 */
    private List<Map<String, Object>> governanceUsageRows(Object value, List<String> fields,
                                                         CallContext context, boolean applications) {
        if (!(value instanceof List<?> rows) || rows.size() > 5000) {
            throw unavailableGovernance();
        }
        List<Map<String, Object>> result = new ArrayList<>(rows.size());
        for (Object item : rows) {
            if (!(item instanceof Map<?, ?> row) || !row.keySet().containsAll(fields)) {
                throw unavailableGovernance();
            }
            Map<String, Object> safe = new LinkedHashMap<>();
            for (String field : fields) {
                safe.put(field, row.get(field));
            }
            // 所有 Token、运行数和成本都必须有限且非负，防止图表接收到损坏数据。
            if (row.containsKey("prompt_tokens")) {
                requiredLong(row.get("prompt_tokens"));
                requiredLong(row.get("completion_tokens"));
            }
            if (row.containsKey("tokens")) {
                requiredLong(row.get("tokens"));
            }
            if (row.containsKey("runs")) {
                requiredLong(row.get("runs"));
            }
            if (row.containsKey("cost")) {
                requiredDouble(row.get("cost"));
            }
            if (applications) {
                long appId = requiredLong(row.get("app_id"));
                if (appId <= 0) {
                    throw unavailableGovernance();
                }
                safe.put("app_id", appId);
                safe.put("app_name", dashboardAppName(context, appId));
            }
            result.add(safe);
        }
        return List.copyOf(result);
    }

    /** 调用资源所属服务的内部摘要，并把空响应、非法结构或网络异常统一转为受控 503。 */
    private Map<String, Object> internalSummary(String service, String resource, String field, Object value,
                                                String... sums) {
        String path = internalResourcePath(resource, "summary", field, value, sums);
        try {
            Map<String, Object> summary = internal.get(service, path, Map.class);
            // 即使调用方暂时不需要合计，也要求下游遵守统一摘要契约。
            summaryCount(summary);
            summarySums(summary);
            return summary;
        } catch (RuntimeException ex) {
            throw unavailableDashboard();
        }
    }

    /** 读取首条脱敏配置；空 Map 是合法的“无配置”结果，null 或异常则视为依赖不可用。 */
    private Map<String, Object> internalFirst(String service, String resource, String field, Object value) {
        String path = internalResourcePath(resource, "first", field, value);
        try {
            Map<String, Object> row = internal.get(service, path, Map.class);
            if (row == null) {
                throw unavailableDashboard();
            }
            return row;
        } catch (RuntimeException ex) {
            throw unavailableDashboard();
        }
    }

    /** 构造内部资源路径；过滤字段和值仅来自服务端固定字典，不接受浏览器传入 SQL 片段。 */
    private String internalResourcePath(String resource, String action, String field, Object value, String... sums) {
        StringBuilder path = new StringBuilder("/internal/resources/").append(resource).append('/').append(action);
        boolean filtered = field != null || value != null;
        if (filtered) {
            if (field == null || value == null) {
                throw unavailableDashboard();
            }
            path.append("?field=").append(field).append("&value=").append(value);
        }
        if (sums.length > 0) {
            path.append(filtered ? '&' : '?').append("sums=").append(String.join(",", sums));
        }
        return path.toString();
    }

    /** 校验并读取摘要计数，拒绝缺失、负数或超出 Long 范围的非法值。 */
    private long summaryCount(Map<String, Object> summary) {
        if (summary == null) {
            throw unavailableDashboard();
        }
        return requiredLong(summary.get("count"));
    }

    /** 校验摘要合计容器，确保下游没有把 sums 省略或改成其他类型。 */
    private Map<?, ?> summarySums(Map<String, Object> summary) {
        Object sums = summary == null ? null : summary.get("sums");
        if (!(sums instanceof Map<?, ?> values)) {
            throw unavailableDashboard();
        }
        return values;
    }

    /** 读取指定数值合计列；缺失列不能静默按零处理，否则会掩盖下游契约错误。 */
    private long summaryNumber(Map<String, Object> summary, String field) {
        return requiredLong(summarySums(summary).get(field));
    }

    /** 读取成本合计，并要求结果为有限非负数。 */
    private double summaryDecimal(Map<String, Object> summary, String field) {
        return requiredDouble(summarySums(summary).get(field));
    }

    /** 将数据库或内部响应中的数值严格转换为非负 Long，并兼容安全 Long 字符串。 */
    private long requiredLong(Object value) {
        try {
            // 经十进制文本转换，避免 Float/Double 精度损失或 BigInteger 越界被静默截断。
            long result = new BigDecimal(String.valueOf(value)).longValueExact();
            if (result < 0) {
                throw unavailableGovernance();
            }
            return result;
        } catch (ArithmeticException | NumberFormatException ex) {
            throw unavailableGovernance();
        }
    }

    /** 将动态数值严格转换为非负 BigDecimal，评均分等场景保留小数精度。 */
    private BigDecimal requiredDecimal(Object value) {
        try {
            BigDecimal result = new BigDecimal(String.valueOf(value));
            if (result.signum() < 0) {
                throw unavailableGovernance();
            }
            return result;
        } catch (ArithmeticException | NumberFormatException ex) {
            throw unavailableGovernance();
        }
    }

    /** 将数据库或内部响应中的数值严格转换为有限非负 Double。 */
    private double requiredDouble(Object value) {
        try {
            double result = new BigDecimal(String.valueOf(value)).doubleValue();
            if (!Double.isFinite(result) || result < 0) {
                throw unavailableGovernance();
            }
            return result;
        } catch (ArithmeticException | NumberFormatException ex) {
            throw unavailableGovernance();
        }
    }

    /** 生成连续七日趋势；没有事件的日期补零，并保持从旧到新的稳定顺序。 */
    private List<Map<String, Object>> dashboardTrend(long tenantId) {
        // 同一次请求只计算一次起始日期，避免跨午夜时查询范围与补零序列不一致。
        LocalDate first = LocalDate.now().minusDays(6);
        List<Map<String, Object>> rows = repository.dashboardTrend(tenantId, first);
        if (rows == null) {
            throw unavailableDashboard();
        }
        Map<LocalDate, Map<String, Object>> points = new HashMap<>();
        for (Map<String, Object> row : rows) {
            LocalDate date = dashboardDate(row.get("stat_date"));
            points.put(date, Map.of("tokens", requiredLong(row.get("tokens")),
                    "cost", requiredDouble(row.get("cost")), "runs", requiredLong(row.get("runs"))));
        }
        List<Map<String, Object>> trend = new ArrayList<>(7);
        for (int offset = 0; offset < 7; offset++) {
            LocalDate date = first.plusDays(offset);
            Map<String, Object> point = points.get(date);
            trend.add(Map.of("date", date.toString(),
                    "tokens", point == null ? 0L : point.get("tokens"),
                    "cost", point == null ? 0.0 : point.get("cost"),
                    "runs", point == null ? 0L : point.get("runs")));
        }
        return List.copyOf(trend);
    }

    /** 兼容 VARCHAR 日期和 JDBC 日期类型；非法投影日期返回受控 503。 */
    private LocalDate dashboardDate(Object value) {
        if (value instanceof LocalDate date) {
            return date;
        }
        if (value instanceof java.sql.Date date) {
            return date.toLocalDate();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return LocalDate.parse(text);
            } catch (java.time.format.DateTimeParseException ignored) {
                // 下方统一抛出依赖不可用，避免把损坏的本地投影伪装成零值。
            }
        }
        throw unavailableDashboard();
    }

    /** 生成应用排行，并逐条读取当前名称；历史应用删除后仍保留稳定兜底标签。 */
    private List<Map<String, Object>> dashboardRanking(CallContext context) {
        List<Map<String, Object>> rows = repository.dashboardRanking(context.tenantId());
        if (rows == null) {
            throw unavailableDashboard();
        }
        List<Map<String, Object>> ranking = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Long appId = dashboardAppId(row.get("dimension_key"));
            if (appId == null) {
                // 非应用 ID 的脏维度不进入前端图表，也不阻断其他有效排行。
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("app_id", appId);
            item.put("app_name", dashboardAppName(context, appId));
            item.put("runs", requiredLong(row.get("runs")));
            item.put("tokens", requiredLong(row.get("tokens")));
            ranking.add(item);
        }
        return List.copyOf(ranking);
    }

    /** 安全解析投影中的应用 ID，拒绝空值、非数字和非正数。 */
    private Long dashboardAppId(Object value) {
        try {
            if (value instanceof Number number) {
                long id = Long.parseLong(number.toString());
                return id > 0 ? id : null;
            }
            if (value instanceof String text && !text.isBlank()) {
                long id = Long.parseLong(text);
                return id > 0 ? id : null;
            }
        } catch (ArithmeticException | NumberFormatException ignored) {
            // 脏维度由调用方跳过，不能导致整个看板失败。
        }
        return null;
    }

    /** 读取应用当前名称；单条查询失败或应用已删除时使用本地化稳定标签。 */
    private String dashboardAppName(CallContext context, long appId) {
        try {
            Map<String, Object> app = internalFirst("enterprise-agent-core", "apps", "app_id", appId);
            Object name = app.get("app_name");
            if (name != null && !String.valueOf(name).isBlank()) {
                return String.valueOf(name);
            }
        } catch (RuntimeException ignored) {
            // 排行名称是展示增强信息，单条失败不应阻断已经可用的核心指标。
        }
        return chinese(context) ? "应用 #" + appId : "App #" + appId;
    }

    /** 生成与单体一致的三类告警，标题按当前请求语言返回。 */
    private List<Map<String, Object>> dashboardAlerts(CallContext context, long approvals, long risks, long tasks) {
        boolean chinese = chinese(context);
        return List.of(
                dashboardAlert("approval", chinese ? "待处理审批" : "Pending approvals", approvals, "normal"),
                dashboardAlert("risk", chinese ? "风控命中" : "Risk hits", risks, "warning"),
                dashboardAlert("task", chinese ? "运行中长任务" : "Running long tasks", tasks, "info"));
    }

    /** 构造稳定告警结构，计数按单体契约输出为字符串。 */
    private Map<String, Object> dashboardAlert(String type, String title, long value, String level) {
        return Map.of("type", type, "title", title, "metric_value", Long.toString(value), "level", level);
    }

    /** 投影租户配额字段；没有配置记录时返回零值，避免前端访问不存在的键。 */
    private Map<String, Object> dashboardQuota(Map<String, Object> quota) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("monthly_token_limit", quotaNumber(quota.get("monthly_token_limit")));
        result.put("used_tokens", quotaNumber(quota.get("used_tokens")));
        result.put("qps_limit", quotaNumber(quota.get("qps_limit")));
        result.put("concurrent_run_limit", quotaNumber(quota.get("concurrent_run_limit")));
        return result;
    }

    /** 配额空值按零处理，非空值仍必须满足统一数值契约。 */
    private long quotaNumber(Object value) {
        return value == null ? 0L : requiredLong(value);
    }

    /** 返回展示基线状态；真实生产探针接入前不得将其解释为实时健康结果。 */
    private Map<String, Object> baselineSystemHealth() {
        return Map.of("api", "UP", "database", "UP", "modelGateway", "UP", "mcpHub", "UP", "rag", "DEGRADED");
    }

    /** 判断当前调用是否使用中文Locale，其余Locale统一回退英文。 */
    private boolean chinese(CallContext context) {
        return context.locale() != null && context.locale().toLowerCase(Locale.ROOT).startsWith("zh");
    }

    /** 构造治理聚合统一的受控依赖不可用错误。 */
    private ApiException unavailableGovernance() {
        return new ApiException(503, "Governance dependency is unavailable", "INTERNAL_ERROR",
                "DEPENDENCY_UNAVAILABLE");
    }

    /** 构造兼容看板统一的受控依赖不可用错误。 */
    private ApiException unavailableDashboard() {
        return new ApiException(503, "Dashboard dependency is unavailable", "INTERNAL_ERROR",
                "DEPENDENCY_UNAVAILABLE");
    }

    /** 返回不含 secret 的 Webhook 配置。 */
    @Override
    public List<WebhookVO> webhooks(CallContext context) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "integration:manage");
        return repository.webhooks(context.tenantId()).stream().map(this::webhook).toList();
    }

    /** 手动测试只入队一次，秘密参与服务端 HMAC 签名而不返回浏览器。 */
    @Override
    @Transactional
    public WebhookDeliveryVO testWebhook(CallContext context, long webhookId, String idempotencyKey) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "integration:manage");
        requireKey(idempotencyKey);
        Map<String, Object> result = enqueueWebhookTest(context, webhookId, idempotencyKey);
        Map<String, Object> delivery = repository.delivery(context.tenantId(), number(result.get("deliveryId")));
        if (delivery == null) {
            throw ApiException.notFound("Webhook delivery not found");
        }
        return delivery(delivery);
    }

    /** 兼容治理页的同步测试；幂等重试读取首次结果，不会再次发送同一投递。 */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Map<String, Object> testGovernanceWebhook(CallContext context, long webhookId, String idempotencyKey) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "integration:manage");
        requireKey(idempotencyKey);
        Map<String, Object> request = idempotency.execute("webhook-compatible-test", idempotencyKey, webhookId, () -> {
            Map<String, Object> queued = enqueueWebhookTest(context, webhookId, idempotencyKey);
            return Map.of("deliveryId", number(queued.get("deliveryId")), "webhookId", webhookId,
                    "state", "PENDING", "success", false, "status", 202);
        });
        long deliveryId = number(request.get("deliveryId"));
        String state = text(request.get("state"));
        // 只有首次占位响应为 PENDING；SUCCESS、FAILED 和 RETRY 都必须原样返回首次结果。
        if (!"PENDING".equals(state)) {
            return webhookTestResponse(request);
        }
        Map<String, Object> candidate = repository.deliveryForSend(context.tenantId(), deliveryId);
        if (candidate == null) {
            throw ApiException.notFound("Webhook delivery not found");
        }
        String currentState = text(candidate.get("state"));
        if ("SUCCESS".equals(currentState)) {
            // 进程在发送成功后、保存幂等响应前退出时，依据持久化投递事实恢复成功且不重发。
            return finishWebhookTest(context, webhookId, deliveryId, "SUCCESS", true, 204, idempotencyKey);
        }
        if ("FAILED".equals(currentState)) {
            return finishWebhookTest(context, webhookId, deliveryId, "FAILED", false, 0, idempotencyKey);
        }
        LocalDateTime leaseUntil = time(candidate.get("lease_until"));
        if ("PROCESSING".equals(currentState) && leaseUntil != null
                && leaseUntil.isAfter(LocalDateTime.now())) {
            return webhookTestResponse(Map.of("webhookId", webhookId, "state", "PROCESSING",
                    "success", false, "status", 202));
        }
        LocalDateTime now = LocalDateTime.now();
        if (repository.claimDelivery(deliveryId, now, now.plusSeconds(30)) != 1) {
            // 并发重试没有取得租约，返回处理中而不触发第二次网络请求。
            return webhookTestResponse(Map.of("webhookId", webhookId, "state", "PROCESSING",
                    "success", false, "status", 202));
        }
        int status = sendClaimedDelivery(candidate);
        Map<String, Object> delivery = repository.delivery(context.tenantId(), deliveryId);
        if (delivery == null) {
            throw ApiException.notFound("Webhook delivery not found");
        }
        String finalState = text(delivery.get("state"));
        boolean success = "SUCCESS".equals(finalState);
        return finishWebhookTest(context, webhookId, deliveryId, finalState, success,
                success ? (status == 0 ? 204 : status) : status, idempotencyKey);
    }

    /** 创建唯一 Webhook 测试事件和投递事实，供异步与同步接口共享。 */
    private Map<String, Object> enqueueWebhookTest(CallContext context, long webhookId, String idempotencyKey) {
        return idempotency.execute("webhook-test", idempotencyKey, webhookId, () -> {
            Map<String, Object> webhook = repository.webhook(context.tenantId(), webhookId, true);
            if (webhook == null) {
                throw ApiException.notFound("Webhook not found");
            }
            if (number(webhook.get("status")) != 1) {
                throw ApiException.conflict("Webhook is disabled");
            }
            DomainEvent test = event("webhook.test.v1", String.valueOf(webhookId), context.tenantId(),
                    Map.of("webhookId", webhookId, "triggeredBy", context.userId()), context.traceId());
            long deliveryId = repository.enqueueDelivery(webhookId, test, integer(webhook.get("retry_count")));
            if (deliveryId == 0) {
                throw ApiException.conflict("Webhook test delivery already exists");
            }
            return Map.of("deliveryId", deliveryId);
        });
    }

    /** 保存首次同步测试的最终响应，后续同一幂等键直接返回该结果。 */
    private Map<String, Object> finishWebhookTest(CallContext context, long webhookId, long deliveryId,
                                                  String state, boolean success, int status, String idempotencyKey) {
        Map<String, Object> result = Map.of("deliveryId", deliveryId, "webhookId", webhookId,
                "state", state, "success", success, "status", status);
        idempotency.updateResponse("webhook-compatible-test", idempotencyKey, result);
        return webhookTestResponse(result);
    }

    /** 只向治理页返回单体兼容的三个字段，不暴露投递 ID 和内部状态。 */
    private Map<String, Object> webhookTestResponse(Map<String, Object> result) {
        return Map.of("success", Boolean.TRUE.equals(result.get("success")),
                "status", number(result.get("status")), "webhookId", number(result.get("webhookId")));
    }

    /** 分页返回投递事实，载荷和秘密均不进入响应。 */
    @Override
    public PageResult<WebhookDeliveryVO> deliveries(CallContext context, int page, int size) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "integration:manage");
        List<WebhookDeliveryVO> records = repository.deliveries(context.tenantId(), page, size).stream()
                .map(this::delivery).toList();
        return PageResult.of(records, repository.countDeliveries(context.tenantId()), page, size);
    }

    /** 外部网络调用不放在数据库事务中；每条投递独立领取、发送和落终态。 */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int deliverPending() {
        LocalDateTime now = LocalDateTime.now();
        int processed = 0;
        for (Map<String, Object> candidate : repository.dueDeliveries(now, properties.getDeliveryBatchSize())) {
            long deliveryId = number(candidate.get("delivery_id"));
            LocalDateTime leaseUntil = now.plusSeconds(30);
            if (repository.claimDelivery(deliveryId, now, leaseUntil) != 1) {
                continue;
            }
            processed++;
            sendClaimedDelivery(candidate);
        }
        return processed;
    }

    /** 扫描审批候选并发布超时请求；IAM 消费后条件更新 PENDING 状态。 */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int requestApprovalTimeouts() {
        int published = 0;
        for (Map<String, Object> approval : repository.expiredApprovals(LocalDateTime.now())) {
            long tenantId = number(approval.get("tenant_id"));
            long approvalId = number(approval.get("approval_id"));
            outbox.append(event("approval.timeout.requested.v1", String.valueOf(approvalId), tenantId,
                    Map.of("approvalId", approvalId, "reason", "APPROVAL_EXPIRED"), IdGenerator.nextHex()));
            published++;
        }
        return published;
    }

    /** 逐策略提交事务；单个策略失败只记录日志，不阻塞其他租户。 */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int runDueLifecyclePolicies() {
        int executed = 0;
        for (Map<String, Object> policy : repository.duePolicies(LocalDateTime.now())) {
            long tenantId = number(policy.get("tenant_id"));
            try {
                transactions.executeWithoutResult(status -> executePolicy(policy,
                        CallContext.system(tenantId, IdGenerator.nextHex())));
                executed++;
            } catch (Exception ex) {
                LOGGER.warn("生命周期策略执行失败 policyId={} tenantId={}",
                        policy.get("policy_id"), tenantId, ex);
            }
        }
        return executed;
    }

    /** 卡住任务补偿采用条件更新，防止覆盖人工刚刚恢复的任务。 */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int compensateStuckTasks() {
        int compensated = 0;
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(properties.getStuckTaskMinutes());
        for (Map<String, Object> task : repository.stuckTasks(cutoff)) {
            long tenantId = number(task.get("tenant_id"));
            long taskId = number(task.get("task_id"));
            try {
                Integer changed = transactions.execute(status -> {
                    LocalDateTime now = LocalDateTime.now();
                    int updated = repository.markStuckFailed(tenantId, taskId, now);
                    if (updated == 1) {
                        outbox.append(event("workflow.compensated.v1", String.valueOf(taskId), tenantId,
                                Map.of("taskId", taskId, "reason", "STUCK_TASK_TIMEOUT"), IdGenerator.nextHex()));
                    }
                    return updated;
                });
                if (changed != null && changed == 1) {
                    compensated++;
                }
            } catch (Exception ex) {
                LOGGER.warn("工作流补偿失败 taskId={} tenantId={}", taskId, tenantId, ex);
            }
        }
        return compensated;
    }

    /** 发送已领取投递，返回真实 HTTP 状态；网络或签名失败时返回零并写入可重试事实。 */
    private int sendClaimedDelivery(Map<String, Object> delivery) {
        long deliveryId = number(delivery.get("delivery_id"));
        long webhookId = number(delivery.get("webhook_id"));
        long tenantId = number(delivery.get("tenant_id"));
        int status = 0;
        try {
            URI uri = safeWebhookUri(String.valueOf(delivery.get("url")));
            String payload = String.valueOf(delivery.get("payload"));
            String timestamp = Long.toString(Instant.now().getEpochSecond());
            String signature = sign(String.valueOf(delivery.getOrDefault("secret", "")), timestamp, payload);
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(properties.getReadTimeout())
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .header("X-Webhook-Event", text(delivery.get("event_type")))
                    .header("X-Webhook-Delivery", Long.toString(deliveryId))
                    .header("X-Webhook-Timestamp", timestamp)
                    .header("X-Webhook-Signature", "sha256=" + signature)
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            status = response.statusCode();
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("Webhook returned HTTP " + status);
            }
            repository.completeDelivery(deliveryId, LocalDateTime.now());
            repository.incrementWebhook(tenantId, webhookId, true, LocalDateTime.now());
            return status;
        } catch (InterruptedException ex) {
            // 线程中断必须恢复标志，同时把租约释放为可重试，避免任务永久丢失。
            Thread.currentThread().interrupt();
            recordDeliveryFailure(delivery, "Webhook delivery interrupted");
            return status;
        } catch (Exception ex) {
            recordDeliveryFailure(delivery, safeError(ex));
            return status;
        }
    }

    /** 计算指数退避；达到最大尝试次数后进入 FAILED 终态。 */
    private void recordDeliveryFailure(Map<String, Object> delivery, String error) {
        long deliveryId = number(delivery.get("delivery_id"));
        long webhookId = number(delivery.get("webhook_id"));
        long tenantId = number(delivery.get("tenant_id"));
        int nextAttempt = integer(delivery.get("attempts")) + 1;
        int maxAttempts = Math.max(1, integer(delivery.get("max_attempts")));
        boolean terminal = nextAttempt >= maxAttempts;
        long delaySeconds = Math.min(300L, 5L * (1L << Math.min(nextAttempt - 1, 4)));
        LocalDateTime now = LocalDateTime.now();
        repository.failDelivery(deliveryId, terminal ? "FAILED" : "RETRY",
                terminal ? now : now.plusSeconds(delaySeconds), error, now);
        repository.incrementWebhook(tenantId, webhookId, false, now);
    }

    /** 校验 Webhook URL，默认阻断回环、私网、链路本地和未指定协议。 */
    private URI safeWebhookUri(String endpoint) throws UnknownHostException {
        URI uri = URI.create(endpoint);
        if (uri.getHost() == null || uri.getUserInfo() != null
                || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getPort() < -1 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("Unsupported webhook endpoint");
        }
        if (!properties.isAllowPrivateWebhooks()) {
            for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
                if (address.isLoopbackAddress() || address.isAnyLocalAddress() || address.isLinkLocalAddress()
                        || address.isSiteLocalAddress() || address.isMulticastAddress()) {
                    throw new IllegalArgumentException("Private webhook addresses are disabled");
                }
            }
        }
        return uri;
    }

    /** 使用 HMAC-SHA256 对时间戳和原始载荷签名，防止重放和内容篡改。 */
    private String sign(String secret, String timestamp, String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal((timestamp + "." + payload).getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte value : digest) {
            hex.append(String.format("%02x", value));
        }
        return hex.toString();
    }

    /** 在单个事务内更新策略水位、写归档证据并发布领域请求。 */
    private void executePolicy(Map<String, Object> policy, CallContext context) {
        long tenantId = number(policy.get("tenant_id"));
        long policyId = number(policy.get("policy_id"));
        String resourceType = text(policy.get("resource_type"));
        String action = text(policy.get("action"));
        if (!LIFECYCLE_ACTIONS.contains(action)) {
            throw ApiException.badRequest("Unsupported lifecycle action");
        }
        if (number(policy.get("status")) != 1) {
            throw ApiException.conflict("Lifecycle policy is disabled");
        }
        LocalDateTime now = LocalDateTime.now();
        int updated = repository.markPolicyRun(tenantId, policyId, now, now.plusDays(1));
        if (updated != 1) {
            throw ApiException.conflict("Lifecycle policy changed during execution");
        }
        repository.insertArchiveLog(tenantId, policyId, resourceType, action,
                "Lifecycle policy execution requested", now);
        outbox.append(event("lifecycle.action.requested.v1", String.valueOf(policyId), tenantId,
                Map.of("policyId", policyId, "resourceType", resourceType, "action", action,
                        "retentionDays", number(policy.get("retention_days")),
                        "archiveAfterDays", number(policy.get("archive_after_days"))), context.traceId()));
    }

    /** 创建带显式租户和追踪标识的事件，避免后台线程误用默认系统租户。 */
    private DomainEvent event(String type, String aggregateId, long tenantId,
                              Map<String, Object> payload, String traceId) {
        return new DomainEvent(IdGenerator.nextHex(), type, aggregateId, tenantId,
                traceId == null || traceId.isBlank() ? IdGenerator.nextHex() : traceId,
                Instant.now(), payload);
    }

    /** 将任务行转换为稳定 VO。 */
    private WorkflowTaskVO workflowTask(Map<String, Object> row) {
        return new WorkflowTaskVO(number(row.get("task_id")), text(row.get("task_type")),
                text(row.get("biz_ref")), integer(row.get("total_items")), integer(row.get("done_items")),
                integer(row.get("failed_items")), text(row.get("state")), integer(row.get("progress")),
                time(row.get("start_time")), time(row.get("end_time")), time(row.get("create_time")));
    }

    /** 将生命周期策略行转换为稳定 VO。 */
    private LifecyclePolicyVO lifecyclePolicy(Map<String, Object> row) {
        Object archiveAfterDays = row.get("archive_after_days");
        return new LifecyclePolicyVO(number(row.get("policy_id")), text(row.get("resource_type")),
                integer(row.get("retention_days")), archiveAfterDays == null ? null : integer(archiveAfterDays),
                text(row.get("action")), integer(row.get("status")), time(row.get("last_run_time")),
                time(row.get("next_run_time")), number(row.get("affected_count")));
    }

    /** 将 Webhook 行转换为不含 secret 的 VO。 */
    private WebhookVO webhook(Map<String, Object> row) {
        return new WebhookVO(number(row.get("webhook_id")), text(row.get("name")), text(row.get("url")),
                text(row.get("events")), integer(row.get("status")), integer(row.get("retry_count")),
                number(row.get("success_count")), number(row.get("failed_count")),
                time(row.get("last_delivery_time")));
    }

    /** 将投递事实转换为稳定 VO。 */
    private WebhookDeliveryVO delivery(Map<String, Object> row) {
        return new WebhookDeliveryVO(number(row.get("delivery_id")), number(row.get("webhook_id")),
                text(row.get("event_id")), text(row.get("event_type")), text(row.get("state")),
                integer(row.get("attempts")), integer(row.get("max_attempts")),
                time(row.get("next_retry_time")), text(row.get("last_error")),
                time(row.get("delivered_time")), time(row.get("create_time")));
    }

    /** 网络异常只返回类别化短文本，避免把 URL、响应体或秘密写入日志。 */
    private String safeError(Exception ex) {
        String message = ex.getMessage();
        if (message == null || message.isBlank()) {
            return ex.getClass().getSimpleName();
        }
        return message.length() <= 300 ? message : message.substring(0, 300);
    }

    /** 手动写接口拒绝空幂等键。 */
    private void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key is required");
        }
    }

    /** 空值安全地读取长整数，并兼容内部响应和幂等 JSON 中的字符串。 */
    private long number(Object value) {
        return JsonNumbers.longValue(value);
    }

    /** 空值安全地读取整数。 */
    private int integer(Object value) {
        return (int) number(value);
    }

    /** 空值安全地读取字符串。 */
    private String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 兼容 JDBC Timestamp、LocalDateTime 和幂等 JSON 中的 ISO 时间。 */
    private LocalDateTime time(Object value) {
        if (value instanceof java.sql.Timestamp timestamp) {
            return timestamp.toLocalDateTime();
        }
        if (value instanceof LocalDateTime dateTime) {
            return dateTime;
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return LocalDateTime.parse(text);
            } catch (DateTimeParseException ignored) {
                return null;
            }
        }
        return null;
    }
}
