package com.railway.agent.common;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 每个业务服务必须显式配置的服务身份和内部签名参数。 */
@ConfigurationProperties("app.service")
public class ServiceProperties {
    /** 当前服务注册名，同时作为 Nacos serviceId 和令牌来源。 */
    private String name;
    /** 至少 32 字节的内部 HMAC 密钥。 */
    private String signingSecret;
    /** 内部令牌有效期，单位秒。 */
    private long tokenTtlSeconds = 60;
    /** 演示模式的事件广播地址；生产模式由 RocketMQ 替代。 */
    private java.util.List<String> peerUrls = java.util.List.of();

    /** 获取服务名。 */
    public String getName() {
        return name;
    }

    /** 设置服务名。 */
    public void setName(String name) {
        this.name = name;
    }

    /** 获取内部签名密钥。 */
    public String getSigningSecret() {
        return signingSecret;
    }

    /** 设置内部签名密钥。 */
    public void setSigningSecret(String signingSecret) {
        this.signingSecret = signingSecret;
    }

    /** 获取令牌有效期。 */
    public long getTokenTtlSeconds() {
        return tokenTtlSeconds;
    }

    /** 设置令牌有效期。 */
    public void setTokenTtlSeconds(long tokenTtlSeconds) {
        this.tokenTtlSeconds = tokenTtlSeconds;
    }

    /** 获取演示事件同级地址。 */
    public java.util.List<String> getPeerUrls() {
        return peerUrls;
    }

    /** 设置演示事件同级地址。 */
    public void setPeerUrls(java.util.List<String> peerUrls) {
        this.peerUrls = peerUrls == null ? java.util.List.of() : java.util.List.copyOf(peerUrls);
    }
}
