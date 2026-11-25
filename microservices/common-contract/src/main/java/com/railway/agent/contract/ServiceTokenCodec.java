package com.railway.agent.contract;

import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;

/** 使用 HMAC-SHA256 签发和验证短时服务身份，不在令牌中存放密钥。 */
public class ServiceTokenCodec {
    /** JSON 序列化器由契约模块统一提供。 */
    private final ObjectMapper mapper;
    /** 服务间共享密钥，生产环境必须由密钥管理系统注入。 */
    private final byte[] secret;
    /** 令牌最长有效期，内部调用应保持很短。 */
    private final long ttlSeconds;

    /** 创建编码器并拒绝空密钥。 */
    public ServiceTokenCodec(ObjectMapper mapper, String secret, long ttlSeconds) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("Service signing secret must contain at least 32 bytes");
        }
        this.mapper = mapper;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.ttlSeconds = Math.max(30, ttlSeconds);
    }

    /** 为当前调用上下文签发带源服务名的短时令牌。 */
    public String issue(String serviceName, CallContext context) {
        try {
            long now = Instant.now().getEpochSecond();
            String payload = mapper.writeValueAsString(Map.of(
                    "service", serviceName,
                    "context", context,
                    "expiresAt", now + ttlSeconds));
            String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
            return encoded + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sign(encoded));
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to issue service identity", ex);
        }
    }

    /** 验证签名、有效期和服务来源，任何不匹配都转换为统一 401。 */
    public Verified verify(String token) {
        if (token == null || token.isBlank()) {
            throw ApiException.unauthorized("AUTHENTICATION_REQUIRED", "SERVICE_TOKEN_MISSING");
        }
        try {
            String[] parts = token.split("\\.", -1);
            if (parts.length != 2 || !MessageDigest.isEqual(sign(parts[0]), decode(parts[1]))) {
                throw ApiException.unauthorized("AUTHENTICATION_REQUIRED", "SERVICE_TOKEN_INVALID");
            }
            Map<?, ?> payload = mapper.readValue(decode(parts[0]), Map.class);
            long expiresAt = ((Number) payload.get("expiresAt")).longValue();
            if (expiresAt < Instant.now().getEpochSecond()) {
                throw ApiException.unauthorized("AUTHENTICATION_REQUIRED", "SERVICE_TOKEN_EXPIRED");
            }
            Map<?, ?> rawContext = (Map<?, ?>) payload.get("context");
            CallContext context = mapper.convertValue(rawContext, CallContext.class);
            String service = String.valueOf(payload.get("service"));
            return new Verified(service, context);
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.unauthorized("AUTHENTICATION_REQUIRED", "SERVICE_TOKEN_INVALID");
        }
    }

    /** 对 Base64URL 载荷计算 HMAC，防止载荷在传输中被篡改。 */
    private byte[] sign(String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
    }

    /** 解码 Base64URL 片段。 */
    private byte[] decode(String value) {
        return Base64.getUrlDecoder().decode(value);
    }

    /** 验证后的服务来源及原始用户上下文。 */
    public record Verified(String service, CallContext context) {
    }
}
