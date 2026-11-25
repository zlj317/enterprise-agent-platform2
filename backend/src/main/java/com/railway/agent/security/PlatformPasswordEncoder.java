package com.railway.agent.security;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;

/**
 * 控制台认证使用的 Spring Security 密码编码器。
 *
 * <p>新密码显式添加 {@code {bcrypt}} 前缀，使存储格式可自描述。无前缀 BCrypt 和
 * {@code {noop}} 旧演示格式仍可读取以支持迁移；生产种子数据严禁包含 {@code {noop}}。</p>
 */
@Component
public class PlatformPasswordEncoder implements PasswordEncoder {
    /** BCrypt 每次编码都生成新盐，因此相同密码的哈希值也不同。 */
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();

    /** 哈希明文密码，并持久化 BCrypt 算法标识。 */
    @Override
    public String encode(CharSequence rawPassword) {
        return "{bcrypt}" + bcrypt.encode(rawPassword);
    }

    /**
     * 根据存储值中的算法标识校验密码。
     * 存储值为 null 时直接失败，避免认证过程中抛出异常。
     */
    @Override
    public boolean matches(CharSequence rawPassword, String encodedPassword) {
        if (encodedPassword == null) {
            return false;
        }
        if (encodedPassword.startsWith("{noop}")) {
            // 仅兼容内置演示账号；重新初始化真实密码后应删除该分支。
            return MessageDigest.isEqual(encodedPassword.substring(6).getBytes(), rawPassword.toString().getBytes());
        }
        // 去掉可选前缀；Spring 编码器也接受原始 BCrypt 哈希。
        String value = encodedPassword.startsWith("{bcrypt}") ? encodedPassword.substring(8) : encodedPassword;
        return bcrypt.matches(rawPassword, value);
    }
}
