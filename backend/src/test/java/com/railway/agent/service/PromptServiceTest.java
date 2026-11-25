package com.railway.agent.service;

import com.railway.agent.security.AuthUser;
import com.railway.agent.security.PermissionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;

/** 提示词编译必须保持无副作用的单元测试。 */
@ExtendWith(MockitoExtension.class)
class PromptServiceTest {

    /** 模拟持久化，证明草稿编译不会读写提示词版本。 */
    @Mock
    private JdbcTemplate jdbc;
    /** 模拟授权，让测试聚焦渲染而不是角色配置。 */
    @Mock
    private PermissionService permissions;

    /** Mockito 使用上面声明的协作者构造服务。 */
    @InjectMocks
    private PromptService prompts;

    /** 验证占位符替换、首次出现顺序和缺失变量报告。 */
    @Test
    void compilesUnsavedDraftContentAndReportsMissingVariables() {
        // 纯渲染测试使用合成超级管理员，避免数据库角色查询。
        AuthUser user = new AuthUser(4001L, 1001L, "admin", "Administrator",
                "SUPER_ADMIN", List.of(), Instant.now().plusSeconds(3600));

        Map<String, Object> result = prompts.compile(user, 9201L, null,
                Map.of("question", "How should the bench be isolated?"),
                "Question: {{question}}\nContext: {{context}}");

        assertThat(result.get("content")).isEqualTo("Question: How should the bench be isolated?\nContext: {{context}}");
        // 提示词编译通过 LinkedHashSet 保持变量首次出现顺序。
        assertThat(result.get("variables"))
                .isEqualTo(new LinkedHashSet<>(List.of("question", "context")));
        // 未解析占位符保持可见，并明确标记草稿尚未准备好发布。
        assertThat(result.get("missingVariables")).isEqualTo(List.of("context"));
        assertThat(result.get("ready")).isEqualTo(false);
        // 草稿预览不能增加使用计数或修改已存储提示词版本。
        verifyNoInteractions(jdbc);
    }
}
