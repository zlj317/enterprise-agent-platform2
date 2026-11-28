package com.railway.agent.audit.vo;

import java.util.List;

/** 审计分页响应。 */
public record AuditPageVO(List<AuditLogVO> records, long total, int page, int size) {
}
