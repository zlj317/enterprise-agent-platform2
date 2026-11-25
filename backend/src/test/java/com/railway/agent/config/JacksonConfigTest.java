package com.railway.agent.config;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 数字 ID 跨越 Java 与 JavaScript 边界的回归测试。 */
class JacksonConfigTest {

    /** 验证 JavaScript 安全整数边界上、下及边界处的精确序列化。 */
    @Test
    void serializesUnsafeLongValuesAsStringsAndSafeValuesAsNumbers() throws Exception {
        JsonMapper.Builder builder = JsonMapper.builder();
        // 对独立映射器应用生产定制器，而不是启动完整 Spring 上下文。
        new JacksonConfig().customize(builder);
        JsonMapper mapper = builder.build();

        // JavaScript 无法精确表示所有 Long；超过 2^53-1 的值必须以文本传输。
        String json = mapper.writeValueAsString(Map.of(
                "safe", 9_007_199_254_740_991L,
                "unsafe", 9_007_199_254_740_992L,
                "negativeUnsafe", -9_007_199_254_740_992L,
                "count", 42L
        ));
        JsonNode node = mapper.readTree(json);

        // 安全 ID 保持数字类型，兼容现有客户端并保留普通计数/排序行为。
        assertThat(node.get("safe").isNumber()).isTrue();
        assertThat(node.get("safe").asLong()).isEqualTo(9_007_199_254_740_991L);
        // 超出安全范围的正负 Snowflake ID 都能以精确十进制字符串往返。
        assertThat(node.get("unsafe").isString()).isTrue();
        assertThat(node.get("unsafe").asString()).isEqualTo("9007199254740992");
        assertThat(node.get("negativeUnsafe").isString()).isTrue();
        assertThat(node.get("negativeUnsafe").asString()).isEqualTo("-9007199254740992");
        assertThat(node.get("count").isNumber()).isTrue();
        assertThat(node.get("count").asLong()).isEqualTo(42L);
    }
}
