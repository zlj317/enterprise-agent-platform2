package com.railway.agent.common.event;

import com.railway.agent.common.ServiceProperties;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.contract.ServiceHeaders;
import com.railway.agent.contract.ServiceTokenCodec;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** 无中间件演示模式使用签名 HTTP 广播模拟消息总线，仍由各服务 Inbox 去重。 */
@Component
@Profile("demo")
public class DemoEventBus implements EventBus {
    /** 当前服务配置和同级服务地址。 */
    private final ServiceProperties properties;
    /** 服务身份编码器。 */
    private final ServiceTokenCodec codec;

    /** 注入服务配置和签名器。 */
    public DemoEventBus(ServiceProperties properties, ServiceTokenCodec codec) {
        this.properties = properties;
        this.codec = codec;
    }

    /** 向所有同级服务广播；任一失败都会触发 Outbox 重试。 */
    @Override
    public void publish(DomainEvent event) {
        String token = codec.issue(properties.getName(), CallContext.system(event.tenantId(), event.traceId()));
        for (String peer : properties.getPeerUrls()) {
            RestClient.create().post()
                    .uri(peer + "/internal/events")
                    .header(ServiceHeaders.SERVICE_NAME, properties.getName())
                    .header(ServiceHeaders.SERVICE_TOKEN, token)
                    .header(ServiceHeaders.TENANT_ID, String.valueOf(event.tenantId()))
                    .header(ServiceHeaders.TRACE_ID, event.traceId() == null ? "" : event.traceId())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(event)
                    .retrieve()
                    .toBodilessEntity();
        }
    }
}
