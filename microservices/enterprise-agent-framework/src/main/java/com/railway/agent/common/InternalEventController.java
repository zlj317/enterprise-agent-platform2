package com.railway.agent.common;

import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.common.event.IdempotentEventProcessor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 独立演示模式的跨服务事件入口；生产 Profile 由 RocketMQ 替代。 */
@RestController
@RequestMapping("/internal/events")
public class InternalEventController {
    /** 持久化幂等事件处理器。 */
    private final IdempotentEventProcessor processor;

    /** 注入事件处理器。 */
    public InternalEventController(IdempotentEventProcessor processor) {
        this.processor = processor;
    }

    /** 接收签名服务事件并返回是否首次处理。 */
    @PostMapping
    public ApiResponse<Map<String, Object>> receive(@RequestBody DomainEvent event) {
        return ApiResponse.ok(Map.of("processed", processor.process(event)));
    }
}
