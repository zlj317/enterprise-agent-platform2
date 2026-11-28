package com.railway.agent.security;

import com.railway.agent.common.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 授权单元测试：覆盖失败关闭、角色快捷路径、审计员策略和缓存。 */
@ExtendWith(MockitoExtension.class)
class PermissionServiceTest {

    /** 模拟角色权限查询；快捷路径测试不应访问它。 */
    @Mock
    private JdbcTemplate jdbc;

    /** Mockito 将模拟持久化依赖注入真实授权服务。 */
    @InjectMocks
    private PermissionService permissions;

    /** 缺少主体时必须返回 401，而不是空指针或放行。 */
    @Test
    void rejectsMissingAuthentication() {
        assertThatThrownBy(() -> permissions.require(null, "kb:manage"))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getCode())
                .isEqualTo(401);
    }

    /** 超级管理员通配符和 Token 签发时权限可避免数据库往返。 */
    @Test
    void superAdminAndExplicitPermissionsBypassDatabaseLookup() {
        AuthUser superAdmin = user(1L, "SUPER_ADMIN", List.of());
        AuthUser explicit = user(2L, "USER", List.of("kb:manage"));

        assertThat(permissions.has(superAdmin, "any:permission")).isTrue();
        assertThat(permissions.has(explicit, "kb:manage")).isTrue();
    }

    /** 审计员可查看审计/用量，但不能通过 require() 获得写权限。 */
    @Test
    void auditorCanOnlyUseReadOnlyGovernancePermissions() {
        AuthUser auditor = user(3L, "AUDITOR", List.of("audit:log:query", "usage:view"));

        assertThatCode(() -> permissions.require(auditor, "audit:log:query")).doesNotThrowAnyException();
        assertThatCode(() -> permissions.require(auditor, "usage:view")).doesNotThrowAnyException();
        assertThatThrownBy(() -> permissions.require(auditor, "agent:app:edit"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("read-only");
    }

    /** 第二次检查命中缓存；显式失效后会重新加载已变化的数据库决策。 */
    @Test
    void cachesDecisionsUntilInvalidated() {
        AuthUser user = user(7L, "USER", List.of());
        // 首次 SQL 结果允许访问；缓存失效后的结果撤销权限。
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq(7L), eq("kb:manage")))
                .thenReturn(1L, 0L);

        assertThat(permissions.has(user, "kb:manage")).isTrue();
        assertThat(permissions.has(user, "kb:manage")).isTrue();
        verify(jdbc, times(1)).queryForObject(anyString(), eq(Long.class), eq(7L), eq("kb:manage"));

        permissions.invalidate(7L);
        assertThat(permissions.has(user, "kb:manage")).isFalse();
        verify(jdbc, times(2)).queryForObject(anyString(), eq(Long.class), eq(7L), eq("kb:manage"));
    }

    /** 构建租户/用户身份确定且未过期的合成主体。 */
    private AuthUser user(long userId, String roleCodes, List<String> permissions) {
        return new AuthUser(userId, 1001L, "user-" + userId, "Test User", roleCodes,
                permissions, Instant.now().plusSeconds(3600));
    }
}
