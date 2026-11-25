package com.railway.agent.iam;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** IAM 独立启动入口；同时扫描微服务公共运行时而不加载任何单体业务包。 */
@SpringBootApplication(scanBasePackages = {"com.railway.agent.iam", "com.railway.agent.common"})
public class IamServiceApplication {
    /** 启动身份、组织、权限和审批服务。 */
    public static void main(String[] args) {
        SpringApplication.run(IamServiceApplication.class, args);
    }
}
