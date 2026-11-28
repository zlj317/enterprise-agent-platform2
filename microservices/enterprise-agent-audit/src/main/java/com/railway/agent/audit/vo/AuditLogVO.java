package com.railway.agent.audit.vo;

import java.time.LocalDateTime;

/** 审计日志响应，不暴露可变数据库行。 */
public record AuditLogVO(long logId, long userId, String action, String resourceType, String resourceId,
                         String detail, String source, String ip, String prevHash, String curHash,
                         LocalDateTime createTime) {
}
