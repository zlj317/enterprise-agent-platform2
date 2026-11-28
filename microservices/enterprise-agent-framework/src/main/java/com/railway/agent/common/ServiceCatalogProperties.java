package com.railway.agent.common;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashMap;
import java.util.Map;

/** 业务服务目录配置；将 app.services 的嵌套键稳定绑定为服务名到地址的映射。 */
@ConfigurationProperties(prefix = "app")
public class ServiceCatalogProperties {
    /** 内部服务名及其 HTTP 基础地址。 */
    private Map<String, String> services = new HashMap<>();

    /** 获取内部服务目录。 */
    public Map<String, String> getServices() {
        return services;
    }

    /** 替换内部服务目录，供配置绑定器使用。 */
    public void setServices(Map<String, String> services) {
        this.services = services == null ? new HashMap<>() : new HashMap<>(services);
    }
}
