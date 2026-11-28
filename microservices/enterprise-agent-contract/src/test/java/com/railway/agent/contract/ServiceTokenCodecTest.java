package com.railway.agent.contract;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 验证服务令牌的上下文保真、签名防篡改和缺失令牌拒绝行为。 */
class ServiceTokenCodecTest {
    /** 使用测试专用固定密钥，不使用任何生产凭据。 */
    private final ServiceTokenCodec codec = new ServiceTokenCodec(
            new ObjectMapper(), "test-only-service-secret-32-bytes", 60);

    /** 正常签发的令牌应完整还原租户、用户和权限。 */
    @Test
    void roundTripsSignedContext() {
        CallContext context = new CallContext(1, 2, "u", "User", List.of("ADMIN"),
                List.of("chat:use"), "trace", "zh-CN", null);
        ServiceTokenCodec.Verified verified = codec.verify(codec.issue("enterprise-agent-core", context));
        assertEquals("enterprise-agent-core", verified.service());
        assertEquals(2, verified.context().tenantId());
        assertEquals("chat:use", verified.context().permissions().get(0));
    }

    /** 修改任一令牌片段都会破坏 HMAC 校验。 */
    @Test
    void rejectsTamperedToken() {
        String token = codec.issue("enterprise-agent-core", CallContext.system(1, "trace"));
        assertThrows(ApiException.class, () -> codec.verify(token + "x"));
        assertThrows(ApiException.class, () -> codec.verify(null));
    }
}
