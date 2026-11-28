package com.railway.agent.common.event;

import com.railway.agent.common.ServiceProperties;
import org.springframework.stereotype.Component;

/** 从配置属性读取服务名，避免事件模块直接依赖 Web 请求。 */
@Component
public class ServicePropertiesLocator {
    /** 当前服务配置。 */
    private final ServiceProperties properties;

    /** 注入服务配置。 */
    public ServicePropertiesLocator(ServiceProperties properties) {
        this.properties = properties;
    }

    /** 返回 Nacos 注册名。 */
    public String name() {
        return properties.getName();
    }
}
