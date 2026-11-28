package com.railway.agent.scheduler.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/** 调度与 Webhook 的可运行参数；所有阈值都可通过环境变量覆盖。 */
@ConfigurationProperties(prefix = "app.scheduler")
public class SchedulerProperties {
    /** 是否启用后台定时任务；集成测试可关闭以避免线程干扰。 */
    private boolean enabled = true;
    /** RUNNING 工作流超过该分钟数后进入失败补偿流程。 */
    private long stuckTaskMinutes = 30;
    /** Webhook 单次连接超时。 */
    private Duration connectTimeout = Duration.ofSeconds(5);
    /** Webhook 单次读取超时。 */
    private Duration readTimeout = Duration.ofSeconds(10);
    /** 每轮最多领取的投递数量，避免慢下游拖垮调度线程。 */
    private int deliveryBatchSize = 20;
    /** 演示本地测试端点是否允许回环和私有地址；生产默认禁止 SSRF。 */
    private boolean allowPrivateWebhooks = false;

    /** 返回后台任务开关。 */
    public boolean isEnabled() {
        return enabled;
    }

    /** 设置后台任务开关。 */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /** 返回卡住任务阈值。 */
    public long getStuckTaskMinutes() {
        return stuckTaskMinutes;
    }

    /** 设置卡住任务阈值。 */
    public void setStuckTaskMinutes(long stuckTaskMinutes) {
        this.stuckTaskMinutes = Math.max(1, stuckTaskMinutes);
    }

    /** 返回连接超时。 */
    public Duration getConnectTimeout() {
        return connectTimeout;
    }

    /** 设置连接超时。 */
    public void setConnectTimeout(Duration connectTimeout) {
        this.connectTimeout = connectTimeout;
    }

    /** 返回读取超时。 */
    public Duration getReadTimeout() {
        return readTimeout;
    }

    /** 设置读取超时。 */
    public void setReadTimeout(Duration readTimeout) {
        this.readTimeout = readTimeout;
    }

    /** 返回单批投递上限。 */
    public int getDeliveryBatchSize() {
        return deliveryBatchSize;
    }

    /** 设置单批投递上限并限制在一到一百之间。 */
    public void setDeliveryBatchSize(int deliveryBatchSize) {
        this.deliveryBatchSize = Math.min(100, Math.max(1, deliveryBatchSize));
    }

    /** 返回是否允许私有 Webhook 地址。 */
    public boolean isAllowPrivateWebhooks() {
        return allowPrivateWebhooks;
    }

    /** 设置私有地址白名单开关。 */
    public void setAllowPrivateWebhooks(boolean allowPrivateWebhooks) {
        this.allowPrivateWebhooks = allowPrivateWebhooks;
    }
}
