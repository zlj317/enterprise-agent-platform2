package com.railway.agent.quota;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 配额服务独立启动入口；只扫描配额领域和微服务公共运行时。 */
@SpringBootApplication(scanBasePackages = {"com.railway.agent.quota", "com.railway.agent.common"})
public class ResourceQuotaApplication {
    /** 启动配额预占、结算、释放和账单服务。 */
    public static void main(String[] args) {
        SpringApplication.run(ResourceQuotaApplication.class, args);
    }
}
