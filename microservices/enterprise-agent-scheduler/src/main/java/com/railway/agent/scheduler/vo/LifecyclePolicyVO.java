package com.railway.agent.scheduler.vo;

import java.time.LocalDateTime;

/** 生命周期策略响应契约；执行时间和影响条数用于合规举证。 */
public record LifecyclePolicyVO(
        long policyId,
        String resourceType,
        int retentionDays,
        Integer archiveAfterDays,
        String action,
        int status,
        LocalDateTime lastRunTime,
        LocalDateTime nextRunTime,
        long affectedCount) {
}
