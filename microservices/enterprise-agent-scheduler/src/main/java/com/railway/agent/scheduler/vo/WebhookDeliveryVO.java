package com.railway.agent.scheduler.vo;

import java.time.LocalDateTime;

/** Webhook 投递事实响应；错误只保留截断后的安全文本。 */
public record WebhookDeliveryVO(
        long deliveryId,
        long webhookId,
        String eventId,
        String eventType,
        String state,
        int attempts,
        int maxAttempts,
        LocalDateTime nextRetryTime,
        String lastError,
        LocalDateTime deliveredTime,
        LocalDateTime createTime) {
}
