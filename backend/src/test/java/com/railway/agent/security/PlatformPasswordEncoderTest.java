package com.railway.agent.security;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** BCrypt 输出和旧密码哈希格式的兼容性测试。 */
class PlatformPasswordEncoderTest {

    /** 使用真实编码器实例，验证哈希格式和密码匹配。 */
    private final PlatformPasswordEncoder encoder = new PlatformPasswordEncoder();

    /** 新哈希是自带标识的 BCrypt 值，并拒绝错误密码。 */
    @Test
    void encodesNewPasswordsWithBcrypt() {
        String encoded = encoder.encode("Admin@123");

        assertThat(encoded).startsWith("{bcrypt}$2");
        assertThat(encoder.matches("Admin@123", encoded)).isTrue();
        assertThat(encoder.matches("wrong-password", encoded)).isFalse();
    }

    /** 迁移期间仍可验证内置 noop 哈希和无前缀 BCrypt 哈希。 */
    @Test
    void acceptsLegacyNoopAndRawBcryptValues() {
        assertThat(encoder.matches("Admin@123", "{noop}Admin@123")).isTrue();
        assertThat(encoder.matches("wrong-password", "{noop}Admin@123")).isFalse();

        // 仅移除显式标记，模拟旧平台版本写入的哈希。
        String bcrypt = encoder.encode("Admin@123").substring("{bcrypt}".length());
        assertThat(encoder.matches("Admin@123", bcrypt)).isTrue();
    }

    /** 已存储哈希缺失时失败关闭，不抛出异常。 */
    @Test
    void rejectsMissingEncodedPasswords() {
        assertThat(encoder.matches("Admin@123", null)).isFalse();
    }
}
