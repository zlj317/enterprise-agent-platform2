package com.railway.agent.gateway;

import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.ServiceHeaders;
import com.railway.agent.contract.ServiceTokenCodec;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 汇总部署拓扑；服务探测有严格超时，单个节点不可用不会阻塞整张图。 */
@Service
public class TopologyService {
    /** 健康探针统一使用短超时，避免拓扑刷新演变成长时间等待。 */
    private static final Duration PROBE_TIMEOUT = Duration.ofMillis(1200);
    /** 八个业务服务的稳定顺序与端口；入口单元由前端单独展示。 */
    private static final List<ServiceDefinition> SERVICES = List.of(
            new ServiceDefinition("enterprise-agent-iam", "IDENTITY", 18101),
            new ServiceDefinition("enterprise-agent-core", "ORCHESTRATION", 18102),
            new ServiceDefinition("enterprise-agent-mcp", "TOOLS", 18103),
            new ServiceDefinition("enterprise-agent-rag", "KNOWLEDGE", 18104),
            new ServiceDefinition("enterprise-agent-llm", "MODELS", 18105),
            new ServiceDefinition("enterprise-agent-audit", "SECURITY", 18106),
            new ServiceDefinition("enterprise-agent-quota", "QUOTA", 18107),
            new ServiceDefinition("enterprise-agent-scheduler", "SCHEDULING", 18108));
    /** 内部服务地址从统一配置读取，兼容本机固定地址与 Compose DNS。 */
    private final Environment environment;
    /** 网关签发的短时服务身份，健康接口虽公开仍保持统一身份头。 */
    private final ServiceTokenCodec codec;
    /** 部署元数据配置。 */
    private final TopologyProperties properties;
    /** 可复用的响应式 HTTP 客户端。 */
    private final WebClient webClient;

    /** 注入环境、签名器与拓扑配置并创建受限客户端。 */
    public TopologyService(Environment environment, ServiceTokenCodec codec, TopologyProperties properties) {
        this.environment = environment;
        this.codec = codec;
        this.properties = properties;
        this.webClient = WebClient.builder().build();
    }

    /** 生成一次完整快照；服务并发探测，中间件按配置顺序返回。 */
    public Mono<TopologySnapshot> snapshot() {
        return Flux.fromIterable(SERVICES)
                .flatMapSequential(this::probeService)
                .collectList()
                .flatMap(services -> Flux.fromIterable(properties.getMiddleware().entrySet())
                        .sort(Map.Entry.comparingByKey())
                        .flatMapSequential(entry -> probeMiddleware(entry.getKey(), entry.getValue()))
                        .collectList()
                        .map(middleware -> {
                            // 前端与网关构成其余两个部署单元；网关能生成响应即视为入口存活。
                            long healthy = services.stream().filter(item -> "HEALTHY".equals(item.status())).count() + 2;
                            return new TopologySnapshot(properties.getDeploymentMode(), Instant.now(), healthy,
                                    services, middleware);
                        }));
    }

    /** 探测单个后端 Actuator；任何超时、非 2xx 或解析失败都转换为 DOWN。 */
    private Mono<ServiceStatus> probeService(ServiceDefinition definition) {
        long started = System.nanoTime();
        String baseUrl = serviceUrl(definition);
        String traceId = UUID.randomUUID().toString().replace("-", "");
        String token = codec.issue("enterprise-agent-gateway", CallContext.system(0, traceId));
        return webClient.get()
                .uri(baseUrl + "/actuator/health")
                .accept(MediaType.APPLICATION_JSON)
                .header(ServiceHeaders.SERVICE_NAME, "enterprise-agent-gateway")
                .header(ServiceHeaders.SERVICE_TOKEN, token)
                .header(ServiceHeaders.TENANT_ID, "0")
                .header(ServiceHeaders.TRACE_ID, traceId)
                .retrieve()
                .bodyToMono(HealthResponse.class)
                .map(health -> serviceStatus(definition, health != null ? health.status() : "DOWN", started))
                .defaultIfEmpty(serviceStatus(definition, "DOWN", started))
                .timeout(PROBE_TIMEOUT)
                .onErrorResume(error -> Mono.just(serviceStatus(definition, "DOWN", started)));
    }

    /** 构造服务状态并保留毫秒级探测耗时。 */
    private ServiceStatus serviceStatus(ServiceDefinition definition, String status, long started) {
        String normalized = "UP".equals(status) ? "HEALTHY" : status == null ? "DOWN" : status;
        long latency = (System.nanoTime() - started) / 1_000_000;
        return new ServiceStatus(definition.name(), definition.role(), definition.port(), normalized, latency);
    }

    /** lb:// 地址不能直接被 WebClient 使用，探活回退到 Compose 服务 DNS 与固定端口。 */
    private String serviceUrl(ServiceDefinition definition) {
        String configured = environment.getProperty("app.services." + definition.name(), "");
        if (configured.isBlank()) {
            return "http://127.0.0.1:" + definition.port();
        }
        if (configured.startsWith("lb://")) {
            return "http://" + definition.name() + ":" + definition.port();
        }
        return configured.replaceAll("/+$", "");
    }

    /** HTTP 中间件执行真实探活；TCP 与二进制协议只确认地址已经配置。 */
    private Mono<MiddlewareStatus> probeMiddleware(String name, TopologyProperties.Middleware item) {
        String endpoint = item.getEndpoint() == null ? "" : item.getEndpoint().trim();
        String probePath = item.getProbePath() == null ? "" : item.getProbePath().trim();
        if (endpoint.isEmpty()) {
            return Mono.just(status(name, item, endpoint, "UNKNOWN"));
        }
        if (probePath.isEmpty()) {
            return Mono.just(status(name, item, endpoint, "CONFIGURED"));
        }
        return webClient.get()
                .uri(endpoint + probePath)
                .retrieve()
                .bodyToMono(Void.class)
                .map(response -> status(name, item, endpoint, "HEALTHY"))
                .defaultIfEmpty(status(name, item, endpoint, "DOWN"))
                .timeout(PROBE_TIMEOUT)
                .onErrorResume(error -> Mono.just(status(name, item, endpoint, "DOWN")));
    }

    /** 构造中间件状态，不向上游或浏览器暴露探测异常正文。 */
    private MiddlewareStatus status(String name, TopologyProperties.Middleware item, String endpoint, String state) {
        return new MiddlewareStatus(name, item.getVersion(), item.getProtocol(), endpoint, state);
    }

    /** 拓扑快照的稳定响应契约。 */
    public record TopologySnapshot(String deploymentMode, Instant generatedAt, long healthyCount,
                                   List<ServiceStatus> services, List<MiddlewareStatus> middleware) {
    }

    /** 单个业务服务健康状态。 */
    public record ServiceStatus(String name, String role, int port, String status, long latencyMs) {
    }

    /** 单个中间件配置或 HTTP 探活状态。 */
    public record MiddlewareStatus(String name, String version, String protocol, String endpoint, String status) {
    }

    /** Actuator 最小响应映射，不依赖任何服务的完整健康详情结构。 */
    private record HealthResponse(String status) {
    }

    /** 静态服务目录，避免从数据库或 Nacos 响应中接受任意节点名称。 */
    private record ServiceDefinition(String name, String role, int port) {
    }
}
