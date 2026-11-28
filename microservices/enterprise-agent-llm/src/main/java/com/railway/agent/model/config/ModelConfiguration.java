package com.railway.agent.model.config;

import com.railway.agent.common.ResourceCatalog;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 模型域资源目录；配置可管理，Token 事实只能由模型服务追加。 */
@Configuration
public class ModelConfiguration {
    /** 注册模型、路由和只读用量资源。 */
    @Bean
    public ResourceCatalog resourceCatalog() {
        return new ResourceCatalog()
                .register("models", "agt_model_config", "model_id", false)
                // 对外资源名与单体控制台保持一致，旧 routes 键保留为内部兼容别名。
                .register("model-routes", "agt_model_route", "route_id", false)
                .register("routes", "agt_model_route", "route_id", false)
                // Token 明细由模型网关独占写入，浏览器侧始终通过只读资源键查询。
                .register("token-usage", "agt_token_usage", "usage_id", true)
                .register("usage", "agt_token_usage", "usage_id", true);
    }
}
