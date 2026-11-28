package com.railway.agent.gateway;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** 网关固定窗口限流配置；生产环境通过环境变量覆盖，不在代码中写死业务阈值。 */
@Component
@ConfigurationProperties(prefix = "app.gateway.rate-limit")
public class GatewayRateLimitProperties {
    /** 是否启用限流；关闭时完全跳过 Redis 调用。 */
    private boolean enabled = true;
    /** Redis 不可用时是否拒绝请求；生产建议开启，演示环境可放行。 */
    private boolean failClosed;
    /** 固定窗口长度，单位秒。 */
    private int windowSeconds = 60;
    /** 单个客户端 IP 在每窗口内的最大请求数。 */
    private int ipLimit = 300;
    /** 单个租户在每窗口内的最大请求数。 */
    private int tenantLimit = 1200;
    /** 单个用户在每窗口内的最大请求数。 */
    private int userLimit = 600;
    /** 是否信任上游代理写入的转发头；仅限受信任 Nginx 场景。 */
    private boolean trustForwardedHeaders;

    /** 获取限流开关。 */
    public boolean isEnabled() {
        return enabled;
    }

    /** 设置限流开关。 */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /** 获取 Redis 故障时是否拒绝请求。 */
    public boolean isFailClosed() {
        return failClosed;
    }

    /** 设置 Redis 故障策略。 */
    public void setFailClosed(boolean failClosed) {
        this.failClosed = failClosed;
    }

    /** 获取窗口秒数。 */
    public int getWindowSeconds() {
        return windowSeconds;
    }

    /** 设置窗口秒数。 */
    public void setWindowSeconds(int windowSeconds) {
        this.windowSeconds = windowSeconds;
    }

    /** 获取 IP 维度阈值。 */
    public int getIpLimit() {
        return ipLimit;
    }

    /** 设置 IP 维度阈值。 */
    public void setIpLimit(int ipLimit) {
        this.ipLimit = ipLimit;
    }

    /** 获取租户维度阈值。 */
    public int getTenantLimit() {
        return tenantLimit;
    }

    /** 设置租户维度阈值。 */
    public void setTenantLimit(int tenantLimit) {
        this.tenantLimit = tenantLimit;
    }

    /** 获取用户维度阈值。 */
    public int getUserLimit() {
        return userLimit;
    }

    /** 设置用户维度阈值。 */
    public void setUserLimit(int userLimit) {
        this.userLimit = userLimit;
    }

    /** 获取代理转发头信任开关。 */
    public boolean isTrustForwardedHeaders() {
        return trustForwardedHeaders;
    }

    /** 设置代理转发头信任开关。 */
    public void setTrustForwardedHeaders(boolean trustForwardedHeaders) {
        this.trustForwardedHeaders = trustForwardedHeaders;
    }
}
