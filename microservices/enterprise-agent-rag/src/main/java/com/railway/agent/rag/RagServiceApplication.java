package com.railway.agent.rag;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** RAG 服务启动入口。 */
@SpringBootApplication(scanBasePackages = {"com.railway.agent.rag", "com.railway.agent.common"})
public class RagServiceApplication {
    /** 启动知识检索、引用和可选重排旁路。 */
    public static void main(String[] args) {
        SpringApplication.run(RagServiceApplication.class, args);
    }
}
