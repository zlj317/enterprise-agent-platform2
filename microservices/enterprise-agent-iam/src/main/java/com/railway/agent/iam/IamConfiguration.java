package com.railway.agent.iam;

import com.railway.agent.common.ResourceCatalog;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** IAM 领域 Bean；资源目录严格限定身份服务可写的表。 */
@Configuration
public class IamConfiguration {
    /** 兼容 {bcrypt}、裸 BCrypt 和仅限演示种子的 {noop} 密码格式。 */
    @Bean
    public PasswordEncoder passwordEncoder() {
        BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();
        return new PasswordEncoder() {
            /** 新密码始终使用带盐 BCrypt，并保存自描述算法前缀。 */
            @Override
            public String encode(CharSequence rawPassword) {
                return "{bcrypt}" + bcrypt.encode(rawPassword);
            }

            /** 常量时间校验演示密码，其他格式委托 BCrypt。 */
            @Override
            public boolean matches(CharSequence rawPassword, String encodedPassword) {
                if (encodedPassword == null) {
                    return false;
                }
                if (encodedPassword.startsWith("{noop}")) {
                    return MessageDigest.isEqual(encodedPassword.substring(6).getBytes(StandardCharsets.UTF_8),
                            rawPassword.toString().getBytes(StandardCharsets.UTF_8));
                }
                String value = encodedPassword.startsWith("{bcrypt}") ? encodedPassword.substring(8) : encodedPassword;
                return bcrypt.matches(rawPassword, value);
            }
        };
    }

    /** 身份域独占表清单；工具授权和配额表由对应服务注册。 */
    @Bean
    public ResourceCatalog resourceCatalog() {
        return new ResourceCatalog()
                .register("tenants", "sys_tenant", "tenant_id", false)
                .register("orgs", "sys_org", "org_id", false)
                .register("depts", "sys_dept", "dept_id", false)
                .register("users", "sys_user", "user_id", false)
                .register("groups", "sys_user_group", "group_id", false)
                .register("roles", "sys_role", "role_id", false)
                .register("data-scopes", "sys_data_scope", "scope_id", false)
                .register("approvals", "sys_approval", "approval_id", false)
                .register("approval-nodes", "sys_approval_node", "node_id", false)
                .register("oauth-clients", "sys_oauth_client", "client_id", false)
                .register("dicts", "sys_dict", "dict_id", false)
                .register("changes", "sys_change_record", "change_id", false);
    }
}
