package com.railway.agent.api;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 带签名知识库预览 URL 的启动配置测试。 */
class KnowledgeControllerTest {

    /** 非演示模式拒绝过短密钥和公开已知的演示签名密钥。 */
    @Test
    void rejectsWeakPreviewSecretsOutsideDemoMode() {
        // 密钥校验有意发生在端点使用前，因此依赖可以传 null。
        assertThatThrownBy(() -> new KnowledgeController(null, null, null, null, null, "short", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PREVIEW_SIGNING_SECRET");
        assertThatThrownBy(() -> new KnowledgeController(null, null, null, null, null,
                "railway-demo-preview-secret", false))
                .isInstanceOf(IllegalStateException.class);
    }

    /** 演示模式允许内置密钥；生产模式允许足够长的显式密钥。 */
    @Test
    void acceptsTheDocumentedDemoSecretOnlyInDemoMode() {
        assertThatCode(() -> new KnowledgeController(null, null, null, null, null,
                "railway-demo-preview-secret", true)).doesNotThrowAnyException();
        assertThatCode(() -> new KnowledgeController(null, null, null, null, null,
                "a-production-secret-with-at-least-32-characters", false)).doesNotThrowAnyException();
    }
}
