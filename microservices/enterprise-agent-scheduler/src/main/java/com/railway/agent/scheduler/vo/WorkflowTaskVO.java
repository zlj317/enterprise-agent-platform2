package com.railway.agent.scheduler.vo;

import java.time.LocalDateTime;

/** 工作流任务稳定响应契约；不直接暴露数据库行或内部 payload。 */
public record WorkflowTaskVO(
        long taskId,
        String taskType,
        String bizRef,
        int totalItems,
        int doneItems,
        int failedItems,
        String state,
        int progress,
        LocalDateTime startTime,
        LocalDateTime endTime,
        LocalDateTime createTime) {
}
