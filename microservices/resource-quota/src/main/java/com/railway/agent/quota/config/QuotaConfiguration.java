package com.railway.agent.quota.config;

import com.railway.agent.common.ResourceCatalog;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 配额领域 Bean 配置；通用管理端只能读取计数和预占，不能直接篡改账单。 */
@Configuration
public class QuotaConfiguration {
    /** 注册配额服务独占的资源白名单。 */
    @Bean
    public ResourceCatalog resourceCatalog() {
        return new ResourceCatalog()
                .register("quotas", "sys_tenant_quota", "quota_id", true)
                .register("bills", "sys_bill", "bill_id", true)
                .register("reservations", "ms_quota_reservation", "reservation_id", true);
    }
}
