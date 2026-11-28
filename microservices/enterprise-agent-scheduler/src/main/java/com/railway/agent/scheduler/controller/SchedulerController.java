package com.railway.agent.scheduler.controller;

import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.PageResult;
import com.railway.agent.contract.ServiceHeaders;
import com.railway.agent.scheduler.service.SchedulerService;
import com.railway.agent.scheduler.vo.DashboardVO;
import com.railway.agent.scheduler.vo.LifecyclePolicyVO;
import com.railway.agent.scheduler.vo.SchedulerRunVO;
import com.railway.agent.scheduler.vo.WebhookDeliveryVO;
import com.railway.agent.scheduler.vo.WebhookVO;
import com.railway.agent.scheduler.vo.WorkflowTaskVO;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 调度域对外 API；控制器只做参数绑定、上下文传递和统一响应包装。 */
@RestController
@RequestMapping("/api/v1")
public class SchedulerController {
    /** 调度领域服务。 */
    private final SchedulerService scheduler;

    /** 注入调度服务。 */
    public SchedulerController(SchedulerService scheduler) {
        this.scheduler = scheduler;
    }

    /** 分页查询工作流任务。 */
    @GetMapping("/workflows/tasks")
    public ApiResponse<PageResult<WorkflowTaskVO>> tasks(@RequestParam(required = false) String state,
                                                         @RequestParam(defaultValue = "1") int page,
                                                         @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(scheduler.tasks(context(), state, page, size));
    }

    /** 读取当前租户工作流任务详情。 */
    @GetMapping("/workflows/{taskId}")
    public ApiResponse<Map<String, Object>> task(@PathVariable long taskId) {
        return ApiResponse.ok(scheduler.task(context(), taskId));
    }

    /** 幂等暂停运行中的工作流。 */
    @PostMapping("/workflows/{taskId}/pause")
    public ApiResponse<Map<String, Object>> pause(@PathVariable long taskId,
                                                  @RequestHeader(ServiceHeaders.IDEMPOTENCY_KEY) String key) {
        return ApiResponse.ok(scheduler.pauseTask(context(), taskId, key));
    }

    /** 幂等恢复已暂停的工作流。 */
    @PostMapping("/workflows/{taskId}/resume")
    public ApiResponse<Map<String, Object>> resume(@PathVariable long taskId,
                                                   @RequestHeader(ServiceHeaders.IDEMPOTENCY_KEY) String key) {
        return ApiResponse.ok(scheduler.resumeTask(context(), taskId, key));
    }

    /** 幂等取消运行中或已暂停的工作流。 */
    @PostMapping("/workflows/{taskId}/cancel")
    public ApiResponse<Map<String, Object>> cancel(@PathVariable long taskId,
                                                   @RequestHeader(ServiceHeaders.IDEMPOTENCY_KEY) String key) {
        return ApiResponse.ok(scheduler.cancelTask(context(), taskId, key));
    }

    /** 幂等重试失败工作流。 */
    @PostMapping("/workflows/tasks/{taskId}/retry")
    public ApiResponse<SchedulerRunVO> retryTask(@PathVariable long taskId,
                                                 @RequestHeader(ServiceHeaders.IDEMPOTENCY_KEY) String key) {
        return ApiResponse.ok(scheduler.retryTask(context(), taskId, key));
    }

    /** 返回工作流状态概览。 */
    @GetMapping("/workflows/overview")
    public ApiResponse<Map<String, Object>> workflowOverview() {
        return ApiResponse.ok(scheduler.workflowOverview(context()));
    }

    /** 查询生命周期策略。 */
    @GetMapping("/lifecycle/policies")
    public ApiResponse<List<LifecyclePolicyVO>> policies() {
        return ApiResponse.ok(scheduler.policies(context()));
    }

    /** 幂等触发生命周期策略。 */
    @PostMapping("/lifecycle/policies/{policyId}/run")
    public ApiResponse<SchedulerRunVO> runPolicy(@PathVariable long policyId,
                                                 @RequestHeader(ServiceHeaders.IDEMPOTENCY_KEY) String key) {
        return ApiResponse.ok(scheduler.runPolicy(context(), policyId, key));
    }

    /** 查询归档证据。 */
    @GetMapping("/lifecycle/archive-logs")
    public ApiResponse<List<Map<String, Object>>> archiveLogs() {
        return ApiResponse.ok(scheduler.archiveLogs(context()));
    }

    /** 查询与单体控制台兼容的运营看板。 */
    @GetMapping("/dashboard")
    public ApiResponse<Map<String, Object>> compatibleDashboard() {
        return ApiResponse.ok(scheduler.compatibleDashboard(context()));
    }

    /** 查询调度聚合看板。 */
    @GetMapping("/reports/dashboard")
    public ApiResponse<DashboardVO> dashboard(@RequestParam(defaultValue = "14") int days) {
        return ApiResponse.ok(scheduler.dashboard(context(), days));
    }

    /** 查询与单体治理页一致的总览。 */
    @GetMapping("/governance/reports/overview")
    public ApiResponse<Map<String, Object>> governanceReport() {
        return ApiResponse.ok(scheduler.governanceReport(context()));
    }

    /** 查询治理页 Token 用量，天数在一到九十之间收敛。 */
    @GetMapping("/governance/usage")
    public ApiResponse<Map<String, Object>> governanceUsage(@RequestParam(defaultValue = "30") int days) {
        return ApiResponse.ok(scheduler.governanceUsage(context(), days));
    }

    /** 幂等请求全部启用生命周期策略；真实处理数量异步回传。 */
    @PostMapping("/governance/lifecycle/run")
    public ApiResponse<Map<String, Object>> runLifecycle(@RequestHeader(ServiceHeaders.IDEMPOTENCY_KEY) String key) {
        return ApiResponse.ok(scheduler.runLifecycle(context(), key));
    }

    /** 查询 Webhook 配置。 */
    @GetMapping("/webhooks")
    public ApiResponse<List<WebhookVO>> webhooks() {
        return ApiResponse.ok(scheduler.webhooks(context()));
    }

    /** 幂等创建 Webhook 测试投递。 */
    @PostMapping("/webhooks/{webhookId}/test")
    public ApiResponse<WebhookDeliveryVO> testWebhook(@PathVariable long webhookId,
                                                      @RequestHeader(ServiceHeaders.IDEMPOTENCY_KEY) String key) {
        return ApiResponse.ok(scheduler.testWebhook(context(), webhookId, key));
    }

    /** 幂等创建并立即尝试 Webhook 测试投递。 */
    @PostMapping("/governance/webhooks/{webhookId}/test")
    public ApiResponse<Map<String, Object>> testGovernanceWebhook(@PathVariable long webhookId,
                                                                 @RequestHeader(ServiceHeaders.IDEMPOTENCY_KEY) String key) {
        return ApiResponse.ok(scheduler.testGovernanceWebhook(context(), webhookId, key));
    }

    /** 分页查询 Webhook 投递事实。 */
    @GetMapping("/webhooks/deliveries")
    public ApiResponse<PageResult<WebhookDeliveryVO>> deliveries(@RequestParam(defaultValue = "1") int page,
                                                                 @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(scheduler.deliveries(context(), page, size));
    }

    /** 从认证过滤器恢复的线程上下文读取当前租户和用户。 */
    private CallContext context() {
        return CallContextHolder.current();
    }
}
