package com.railway.agent.core;

import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

/** Agent Core v2 异步运行、取消和持久事件续收接口。 */
@RestController
@RequestMapping("/api/v2/agent")
public class RunEventController {
    /** 终态集合，用于停止 SSE 轮询。 */
    private static final Set<String> TERMINAL = Set.of("SUCCESS", "BLOCKED", "FAILED", "CANCELLED");
    /** Agent 编排运行时。 */
    private final AgentRuntimeService runtime;
    /** 有界异步执行器。 */
    private final Executor executor;
    /** SSE 数据序列化。 */
    private final ObjectMapper mapper;

    /** 注入运行时、执行器和 JSON。 */
    public RunEventController(AgentRuntimeService runtime, @Qualifier("agentExecutor") Executor executor,
                              ObjectMapper mapper) {
        this.runtime = runtime;
        this.executor = executor;
        this.mapper = mapper;
    }

    /** 异步创建运行，立即返回运行 ID；实际编排在后台继续。 */
    @PostMapping("/runs")
    public ApiResponse<Map<String, Object>> create(@RequestAttribute("callContext") CallContext context,
            @RequestBody AgentRuntimeService.RunRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        AgentRuntimeService.PreparedRun prepared = runtime.prepare(context, request, key);
        executor.execute(() -> {
            try {
                runtime.executePrepared(context, prepared, null);
            } catch (RuntimeException ignored) {
                // 运行时已持久化 FAILED/error 事件，HTTP 创建请求不需要再次失败。
            }
        });
        return ApiResponse.ok(runtime.runState(context, prepared.runId()));
    }

    /** 从 Last-Event-ID 之后读取事件；传 0 可完整回放。 */
    @GetMapping(value = "/runs/{runId}/events", produces = "text/event-stream")
    public SseEmitter events(@RequestAttribute("callContext") CallContext context, @PathVariable long runId,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        AtomicLong cursor = new AtomicLong(parseCursor(lastEventId));
        runtime.runState(context, runId);
        SseEmitter emitter = new SseEmitter(65000L);
        executor.execute(() -> {
            long deadline = System.currentTimeMillis() + 60000L;
            try {
                while (System.currentTimeMillis() < deadline) {
                    List<Map<String, Object>> batch = runtime.eventsAfter(context, runId, cursor.get());
                    for (Map<String, Object> event : batch) {
                        long id = ((Number) event.get("id")).longValue();
                        emitter.send(SseEmitter.event().id(String.valueOf(id))
                                .name(String.valueOf(event.get("type")))
                                .data(mapper.writeValueAsString(event.get("data"))));
                        cursor.set(id);
                    }
                    Map<String, Object> run = runtime.runState(context, runId);
                    if (TERMINAL.contains(String.valueOf(run.get("state"))) && batch.isEmpty()) {
                        emitter.complete();
                        return;
                    }
                    emitter.send(SseEmitter.event().comment("heartbeat"));
                    Thread.sleep(1000L);
                }
                emitter.complete();
            } catch (IOException ex) {
                emitter.complete();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                emitter.complete();
            } catch (RuntimeException ex) {
                try {
                    emitter.send(SseEmitter.event().name("error").data(Map.of("message", ex.getMessage())));
                } catch (IOException ignored) {
                    // 客户端断开。
                }
                emitter.complete();
            }
        });
        return emitter;
    }

    /** 取消仍在 INIT/RUNNING 的运行，幂等返回最终状态。 */
    @PostMapping("/runs/{runId}/cancel")
    public ApiResponse<Map<String, Object>> cancel(@RequestAttribute("callContext") CallContext context,
                                                   @PathVariable long runId) {
        return ApiResponse.ok(runtime.cancel(context, runId));
    }

    /** 严格解析数字游标，非法值回退到 0 以便安全回放。 */
    private long parseCursor(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            return Math.max(0L, Long.parseLong(value));
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }
}
