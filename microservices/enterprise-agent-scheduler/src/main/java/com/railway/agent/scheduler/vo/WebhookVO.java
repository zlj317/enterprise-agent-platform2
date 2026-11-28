package com.railway.agent.scheduler.vo;

import java.time.LocalDateTime;

/** Webhook 配置响应；secret 永不进入响应，测试签名由服务端完成。 */
public record WebhookVO(
        long webhookId,
        String name,
        String url,
        String events,
        int status,
        int retryCount,
        long successCount,
        long failedCount,
        LocalDateTime lastDeliveryTime) {
}
