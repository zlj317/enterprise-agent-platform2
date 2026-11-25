package com.railway.agent.api;

import com.railway.agent.common.ApiException;
import com.railway.agent.common.ApiResponse;
import com.railway.agent.common.IdempotencyService;
import com.railway.agent.common.JdbcRepository;
import com.railway.agent.security.AuditService;
import com.railway.agent.security.AuthUser;
import com.railway.agent.security.PermissionService;
import com.railway.agent.security.PlatformPasswordEncoder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 通用资源清洗、密钥和写入校验的安全测试。 */
@ExtendWith(MockitoExtension.class)
class ResourceControllerTest {

    /** 底层 JDBC 模拟，用于在不启动真实数据库的情况下构造仓库 spy。 */
    @Mock
    private JdbcTemplate jdbc;
    /** 模拟授权，让测试聚焦载荷清洗。 */
    @Mock
    private PermissionService permissions;
    /** 模拟审计，让断言集中在仓库参数和响应上。 */
    @Mock
    private AuditService audit;

    /** 每个隔离测试方法都会重建被测控制器。 */
    private ResourceController controller;
    /** spy 捕获清洗后的值，同时保留真实字段转换行为。 */
    private JdbcRepository repository;
    /** 使用真实编码器验证持久化密码确实兼容 BCrypt。 */
    private final PlatformPasswordEncoder passwordEncoder = new PlatformPasswordEncoder();
    /** 固定租户且会话未过期的合成超级管理员。 */
    private final AuthUser user = new AuthUser(4001L, 1001L, "admin", "Administrator",
            "SUPER_ADMIN", List.of(), Instant.now().plusSeconds(3600));

    /** 每个测试都创建全新的控制器/仓库状态和真实内存幂等缓存。 */
    @BeforeEach
    void setUp() {
        repository = spy(new JdbcRepository(jdbc));
        controller = new ResourceController(repository, permissions, audit, new IdempotencyService(),
                JsonMapper.builder().build(), passwordEncoder);
    }

    /** 新建时密码必须先哈希再持久化，并在返回资源中脱敏。 */
    @Test
    @SuppressWarnings("unchecked")
    void createEncodesSecretsAndMasksThemInResponses() {
        doAnswer(invocation -> {
            Map<String, Object> values = new LinkedHashMap<>(invocation.getArgument(3));
            // 模拟数据库生成超出 JavaScript 精确数值范围的 Snowflake ID。
            values.put("userId", 9007199254740993L);
            return values;
        }).when(repository).insert(eq("sys_user"), eq("user_id"), eq(1001L), anyMap());
        Map<String, Object> body = Map.of(
                "username", "smoke-user",
                "password", "Initial@123",
                "display_name", "Smoke User"
        );

        ApiResponse<Map<String, Object>> response = controller.create(user, "users", body, "create-user");

        ArgumentCaptor<Map<String, Object>> values = ArgumentCaptor.forClass(Map.class);
        verify(repository).insert(eq("sys_user"), eq("user_id"), eq(1001L), values.capture());
        String encoded = String.valueOf(values.getValue().get("password"));
        // 证明仓库收到的是可用单向哈希，而不是明文或任意标记。
        assertThat(passwordEncoder.matches("Initial@123", encoded)).isTrue();
        assertThat(encoded).isNotEqualTo("Initial@123");
        assertThat(response.data().get("password")).isEqualTo("********");
        assertThat(response.data().get("display_name")).isEqualTo("Smoke User");
        assertThat(response.data().get("user_id")).isEqualTo(9007199254740993L);
    }

    /** 编辑器传入空值或掩码时必须忽略，避免更新擦除已有凭据。 */
    @Test
    @SuppressWarnings("unchecked")
    void updatePreservesSecretsWhenValuesAreBlankOrMasked() {
        doAnswer(invocation -> new LinkedHashMap<>(invocation.getArgument(4)))
                .when(repository).update(eq("sys_oauth_client"), eq("client_id"), eq(22001L), eq(1001L), anyMap());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("client_name", "Updated client");
        body.put("client_secret", "********");
        body.put("secret", "   ");
        body.put("api_key_ref", "");

        ApiResponse<Map<String, Object>> response = controller.update(user, "oauth-clients", 22001L,
                body, "update-client");

        ArgumentCaptor<Map<String, Object>> values = ArgumentCaptor.forClass(Map.class);
        verify(repository).update(eq("sys_oauth_client"), eq("client_id"), eq(22001L), eq(1001L), values.capture());
        assertThat(values.getValue()).containsEntry("clientName", "Updated client");
        // 未包含的键不会发送给 SQL，仓库因此保留已存储值。
        assertThat(values.getValue()).doesNotContainKeys("clientSecret", "secret", "apiKeyRef");
        assertThat(response.data().get("client_name")).isEqualTo("Updated client");
    }

    /** 租户归属字段在任何插入执行前就会被拒绝。 */
    @Test
    void rejectsReservedFieldsBeforeWriting() {
        assertThatThrownBy(() -> controller.create(user, "users",
                Map.of("username", "smoke-user", "tenant_id", 1002), "reserved-field"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("Reserved field");
        verifyNoInteractions(repository);
    }

    /** 更新不能修改 ID，snake/camel 别名也不能覆盖同一规范化列。 */
    @Test
    void rejectsPrimaryKeyChangesAndDuplicateNormalizedFields() {
        assertThatThrownBy(() -> controller.update(user, "prompt-templates", 9201L,
                Map.of("template_id", 9202L), "change-id"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("ID cannot be changed");

        assertThatThrownBy(() -> controller.create(user, "prompt-templates",
                Map.of("displayName", "one", "display_name", "two"), "duplicate-field"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("Duplicate resource field");
        verifyNoInteractions(repository);
    }

    /** 畸形 ID、非字符串密钥和空幂等键都在持久化前失败。 */
    @Test
    void rejectsInvalidIdsNonStringSecretsAndMissingIdempotencyKeys() {
        assertThatThrownBy(() -> controller.create(user, "prompt-templates",
                Map.of("appId", "not-a-number"), "invalid-id"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("valid numeric ID");

        assertThatThrownBy(() -> controller.create(user, "oauth-clients",
                Map.of("clientSecret", 123), "invalid-secret"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("must be a string");

        assertThatThrownBy(() -> controller.create(user, "prompt-templates", Map.of("name", "test"), " "))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("Idempotency-Key");
        verifyNoInteractions(repository);
    }

    /** 集合响应与单记录响应一样都需要对密钥脱敏。 */
    @Test
    void masksSecretsInListResponses() {
        doReturn(List.of(Map.of("webhookId", 21001L, "secret", "whsec_raw", "apiKeyRef", "key_raw")))
                .when(repository).list("sys_webhook", 1001L, 1, 20);
        doReturn(1L).when(repository).count("sys_webhook", 1001L);

        ApiResponse<com.railway.agent.common.PageResult<Map<String, Object>>> response =
                controller.list(user, "webhooks", 1, 20);
        Map<String, Object> record = response.data().records().get(0);

        // 此时仓库键仍是 snake_case，因此输出脱敏使用数据库列名。
        assertThat(record.get("secret")).isEqualTo("********");
        assertThat(record.get("api_key_ref")).isEqualTo("********");
    }
}
