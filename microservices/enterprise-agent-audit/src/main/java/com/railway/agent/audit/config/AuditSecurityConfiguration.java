package com.railway.agent.audit.config;

import com.railway.agent.common.ResourceCatalog;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 安全域资源目录；规则可管理，命中和审计证据只允许服务追加。 */
@Configuration
public class AuditSecurityConfiguration {
    /** 注册风控规则、审计和合规资源。 */
    @Bean
    public ResourceCatalog resourceCatalog() {
        return new ResourceCatalog()
                .register("risk-rules", "agt_risk_rule", "rule_id", false)
                .register("risk-hits", "agt_risk_hit", "hit_id", true)
                .register("audit-logs", "agt_audit_log", "log_id", true)
                // 前端资源目录使用复数复合键，同时保留旧 compliance 别名兼容已发布调用方。
                .register("compliance-items", "sys_compliance_item", "item_id", false)
                .register("compliance", "sys_compliance_item", "item_id", false)
                // 灾备计划由安全域维护，供治理页和兼容资源端点共同使用。
                .register("dr-plans", "sys_dr_plan", "plan_id", false)
                .register("export-logs", "sys_export_log", "log_id", true);
    }
}
