package com.railway.agent.gateway;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/** 拓扑页部署元数据；只描述配置，不参与任何业务授权决策。 */
@Component
@ConfigurationProperties(prefix = "app.topology")
public class TopologyProperties {
    /** 当前部署模式，生产 Compose 会显式覆盖为 production。 */
    private String deploymentMode = "demo";
    /** 中间件键及版本、协议、地址和可选 HTTP 探活路径。 */
    private Map<String, Middleware> middleware = new LinkedHashMap<>();

    /** 获取部署模式。 */
    public String getDeploymentMode() {
        return deploymentMode;
    }

    /** 设置部署模式。 */
    public void setDeploymentMode(String deploymentMode) {
        this.deploymentMode = deploymentMode;
    }

    /** 获取中间件目录。 */
    public Map<String, Middleware> getMiddleware() {
        return middleware;
    }

    /** 替换中间件目录。 */
    public void setMiddleware(Map<String, Middleware> middleware) {
        this.middleware = middleware == null ? new LinkedHashMap<>() : new LinkedHashMap<>(middleware);
    }

    /** 单个中间件的展示与探测配置。 */
    public static class Middleware {
        /** 建议版本，仅用于界面和部署核对。 */
        private String version = "";
        /** 协议名称，便于区分 HTTP 探活与仅配置确认。 */
        private String protocol = "";
        /** 内部部署地址；前端只读展示，不会直接访问。 */
        private String endpoint = "";
        /** 非空表示可通过 HTTP GET 探活；空值只报告 CONFIGURED。 */
        private String probePath = "";

        public String getVersion() {
            return version;
        }

        public void setVersion(String version) {
            this.version = version;
        }

        public String getProtocol() {
            return protocol;
        }

        public void setProtocol(String protocol) {
            this.protocol = protocol;
        }

        public String getEndpoint() {
            return endpoint;
        }

        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }

        public String getProbePath() {
            return probePath;
        }

        public void setProbePath(String probePath) {
            this.probePath = probePath;
        }
    }
}
