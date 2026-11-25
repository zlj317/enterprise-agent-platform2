package com.railway.agent.core;

import com.railway.agent.common.ResourceCatalog;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Agent Core 资源目录；会话、消息和运行只能通过领域 API 修改。 */
@Configuration
public class AgentCoreConfiguration {
    /** 注册编排域独占表，评测和 Prompt 内聚在本服务。 */
    @Bean
    public ResourceCatalog resourceCatalog() {
        return new ResourceCatalog()
                .register("apps", "agt_app", "app_id", false)
                .register("app-versions", "agt_app_version", "version_id", false)
                .register("sessions", "agt_session", "session_id", true)
                .register("runs", "agt_run", "run_id", true)
                .register("messages", "agt_message", "msg_id", true)
                .register("prompt-templates", "agt_prompt_template", "template_id", false)
                .register("prompt-versions", "agt_prompt_version", "version_id", false)
                .register("prompt-fragments", "agt_prompt_fragment", "fragment_id", false)
                .register("prompt-experiments", "agt_prompt_abtest", "experiment_id", false)
                .register("memories", "agt_memory", "memory_id", false)
                .register("eval-cases", "agt_eval_case", "case_id", false)
                .register("eval-runs", "agt_eval_run", "eval_run_id", true)
                .register("eval-results", "agt_eval_result", "result_id", true);
    }
}
