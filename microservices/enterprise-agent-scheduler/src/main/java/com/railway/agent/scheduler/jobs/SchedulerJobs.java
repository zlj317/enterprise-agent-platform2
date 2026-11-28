package com.railway.agent.scheduler.jobs;

import com.railway.agent.scheduler.service.SchedulerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 后台调度入口；生产可统一关闭，保留手动 API 和事件消费能力。 */
@Component
@ConditionalOnProperty(name = "app.scheduler.enabled", havingValue = "true", matchIfMissing = true)
public class SchedulerJobs {
    /** 日志器只记录数量和安全异常，不输出租户业务正文。 */
    private static final Logger LOGGER = LoggerFactory.getLogger(SchedulerJobs.class);
    /** 调度领域服务。 */
    private final SchedulerService scheduler;

    /** 注入调度服务。 */
    public SchedulerJobs(SchedulerService scheduler) {
        this.scheduler = scheduler;
    }

    /** 每分钟扫描一次过期审批，失败不会中断下一轮。 */
    @Scheduled(initialDelay = 10_000, fixedDelay = 60_000)
    public void approvalTimeout() {
        run("APPROVAL_TIMEOUT", scheduler::requestApprovalTimeouts);
    }

    /** 每天凌晨两点执行到期生命周期策略；Spring 7 的 cron 触发器不支持 initialDelay。 */
    @Scheduled(cron = "${app.scheduler.lifecycle-cron:0 0 2 * * *}")
    public void lifecycle() {
        run("LIFECYCLE", scheduler::runDueLifecyclePolicies);
    }

    /** 每五分钟补偿卡住任务，阈值由服务配置控制。 */
    @Scheduled(initialDelay = 30_000, fixedDelay = 300_000)
    public void workflowCompensation() {
        run("WORKFLOW_COMPENSATION", scheduler::compensateStuckTasks);
    }

    /** 每五秒领取一批 Webhook，慢下游不会阻塞其他后台任务。 */
    @Scheduled(initialDelay = 5_000, fixedDelay = 5_000)
    public void webhookDelivery() {
        run("WEBHOOK_DELIVERY", scheduler::deliverPending);
    }

    /** 统一包裹后台调用，单次异常只记录日志并保留后续执行。 */
    private void run(String jobCode, java.util.function.IntSupplier action) {
        try {
            int affected = action.getAsInt();
            if (affected > 0) {
                LOGGER.info("调度任务完成 jobCode={} affected={}", jobCode, affected);
            }
        } catch (Exception ex) {
            LOGGER.warn("调度任务失败 jobCode={}", jobCode, ex);
        }
    }
}
