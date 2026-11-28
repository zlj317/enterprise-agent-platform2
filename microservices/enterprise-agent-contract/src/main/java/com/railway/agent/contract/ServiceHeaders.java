package com.railway.agent.contract;

/** 网关与服务之间使用的固定协议头名称。 */
public final class ServiceHeaders {
    /** Base64URL 编码的 HMAC 服务身份令牌。 */
    public static final String SERVICE_TOKEN = "X-Service-Token";
    /** 签发令牌的源服务，便于审计和路由诊断。 */
    public static final String SERVICE_NAME = "X-Service-Name";
    /** 租户隔离标识。 */
    public static final String TENANT_ID = "X-Tenant-Id";
    /** 用户隔离标识。 */
    public static final String USER_ID = "X-User-Id";
    /** 全链路追踪标识。 */
    public static final String TRACE_ID = "X-Trace-Id";
    /** 客户端首选语言，只允许 zh-CN 或 en。 */
    public static final String ACCEPT_LANGUAGE = "Accept-Language";
    /** 写操作幂等键。 */
    public static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    /** 禁止实例化协议头常量类。 */
    private ServiceHeaders() {
    }
}
