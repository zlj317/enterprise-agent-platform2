package com.railway.agent.scheduler.service;

import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.PageResult;
import com.railway.agent.scheduler.vo.DashboardVO;
import com.railway.agent.scheduler.vo.LifecyclePolicyVO;
import com.railway.agent.scheduler.vo.SchedulerRunVO;
import com.railway.agent.scheduler.vo.WebhookDeliveryVO;
import com.railway.agent.scheduler.vo.WebhookVO;
import com.railway.agent.scheduler.vo.WorkflowTaskVO;

import java.util.List;
import java.util.Map;

/** 调度领域接口；控制器只依赖本接口，任务与事件实现不直接访问 HTTP 请求。 */
public interface SchedulerService {
    /** 分页查询当前租户工作流任务。 */
    PageResult<WorkflowTaskVO> tasks(CallContext context, String state, int page, int size);

    /** 为 RAG 上传批次创建权威工作流任务；只有调度服务可以写任务表。 */
    Map<String, Object> createDocumentBatch(CallContext context, long datasetId, int totalItems, String idempotencyKey);

    /** RAG 本地文档事务失败时取消尚未收到任何回执的文档批次。 */
    boolean cancelDocumentBatch(CallContext context, long taskId);

    /** 读取租户拥有的工作流详情，供页面轮询和任务控制使用。 */
    Map<String, Object> task(CallContext context, long taskId);

    /** 幂等暂停运行中的任务；RAG 在解析检查点观察到权威状态。 */
    Map<String, Object> pauseTask(CallContext context, long taskId, String idempotencyKey);

    /** 幂等恢复暂停任务，并通过事件让 RAG 重新排队未完成文档。 */
    Map<String, Object> resumeTask(CallContext context, long taskId, String idempotencyKey);

    /** 幂等取消活跃任务，并通过事件清理 RAG 未完成文档和切片。 */
    Map<String, Object> cancelTask(CallContext context, long taskId, String idempotencyKey);

    /** 内部只读任务状态，供 RAG 在解析前后执行协作式检查。 */
    Map<String, Object> taskState(CallContext context, long taskId);

    /** 幂等重试失败任务，并发布工作流重试事件。 */
    SchedulerRunVO retryTask(CallContext context, long taskId, String idempotencyKey);

    /** 返回任务状态分布和失败任务数量。 */
    Map<String, Object> workflowOverview(CallContext context);

    /** 查询当前租户生命周期策略。 */
    List<LifecyclePolicyVO> policies(CallContext context);

    /** 幂等触发指定生命周期策略，实际资源处理由领域事件完成。 */
    SchedulerRunVO runPolicy(CallContext context, long policyId, String idempotencyKey);

    /** 查询当前租户归档证据。 */
    List<Map<String, Object>> archiveLogs(CallContext context);

    /** 查询事件聚合看板；天数限制在一到九十之间。 */
    DashboardVO dashboard(CallContext context, int days);

    /** 返回与单体前端一致的运营看板；存量来自内部只读摘要，趋势来自本地投影。 */
    Map<String, Object> compatibleDashboard(CallContext context);

    /** 返回与单体治理页一致的总览；存量来自各域内部摘要，用量来自模型域投影。 */
    Map<String, Object> governanceReport(CallContext context);

    /** 返回有界 Token 用量，并补齐应用名称和租户配额。 */
    Map<String, Object> governanceUsage(CallContext context, int days);

    /** 幂等请求全部启用生命周期策略；真实影响条数由领域完成事件异步回传。 */
    Map<String, Object> runLifecycle(CallContext context, String idempotencyKey);

    /** 查询当前租户 Webhook 配置，响应不包含秘密。 */
    List<WebhookVO> webhooks(CallContext context);

    /** 幂等创建一条 Webhook 测试投递，由后台投递器异步发送。 */
    WebhookDeliveryVO testWebhook(CallContext context, long webhookId, String idempotencyKey);

    /** 幂等创建并立即尝试一次 Webhook 测试投递，返回治理页兼容结果。 */
    Map<String, Object> testGovernanceWebhook(CallContext context, long webhookId, String idempotencyKey);

    /** 分页查询当前租户 Webhook 投递事实。 */
    PageResult<WebhookDeliveryVO> deliveries(CallContext context, int page, int size);

    /** 后台领取并发送一批到期 Webhook，返回本次成功或失败处理条数。 */
    int deliverPending();

    /** 扫描过期审批并发布超时请求事件，返回发布数量。 */
    int requestApprovalTimeouts();

    /** 执行到期生命周期策略，返回成功发布数量。 */
    int runDueLifecyclePolicies();

    /** 补偿卡住的工作流任务，返回状态变更数量。 */
    int compensateStuckTasks();
}
