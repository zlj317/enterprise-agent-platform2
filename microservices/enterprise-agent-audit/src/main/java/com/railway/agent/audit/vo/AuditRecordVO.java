package com.railway.agent.audit.vo;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.Map;

/** 其他微服务提交的审计事件。 */
public record AuditRecordVO(@NotBlank @Size(max = 64) String action,
                            @NotBlank @Size(max = 32) String resourceType,
                            @Size(max = 128) String resourceId,
                            Map<String, Object> detail,
                            @Size(max = 32) String source) {
}
