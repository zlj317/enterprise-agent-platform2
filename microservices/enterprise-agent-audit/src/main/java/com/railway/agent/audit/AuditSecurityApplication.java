package com.railway.agent.audit;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 审计与安全服务启动入口。 */
@SpringBootApplication(scanBasePackages = {"com.railway.agent.audit", "com.railway.agent.common"})
public class AuditSecurityApplication {
    /** 启动风控、审计哈希链和合规查询服务。 */
    public static void main(String[] args) {
        SpringApplication.run(AuditSecurityApplication.class, args);
    }
}
