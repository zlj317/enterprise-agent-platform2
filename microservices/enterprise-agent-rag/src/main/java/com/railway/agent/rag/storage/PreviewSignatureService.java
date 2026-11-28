package com.railway.agent.rag.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

/** 本地文档预览签名；把租户、文档和过期时间绑定，避免公开内容接口被枚举。 */
@Component
public class PreviewSignatureService {
    /** 平台服务签名密钥，生产必须通过环境变量替换演示默认值。 */
    private final byte[] secret;

    /** 注入服务签名密钥。 */
    public PreviewSignatureService(@Value("${app.service.signing-secret}") String secret) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    /** 生成租户、文档和过期时间对应的 HMAC-SHA256 签名。 */
    public String sign(long tenantId, long docId, long expiresAt) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(
                    (tenantId + ":" + docId + ":" + expiresAt).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to sign document preview", ex);
        }
    }

    /** 校验签名、有效期和最长有效期，所有比较使用常量时间签名比较。 */
    public boolean valid(long tenantId, long docId, long expiresAt, String signature) {
        long now = Instant.now().getEpochSecond();
        if (tenantId <= 0 || docId <= 0 || expiresAt <= now || expiresAt > now + 86_400L) {
            return false;
        }
        String expected = sign(tenantId, docId, expiresAt);
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                (signature == null ? "" : signature).getBytes(StandardCharsets.UTF_8));
    }
}
