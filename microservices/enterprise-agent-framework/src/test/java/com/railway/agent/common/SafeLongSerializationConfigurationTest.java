package com.railway.agent.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 微服务 JSON 大整数边界回归测试，防止浏览器再次收到被舍入的 Snowflake ID。 */
class SafeLongSerializationConfigurationTest {
    /**
     * 验证安全边界上的普通计数保持数字，超出边界的正负 Long 输出精确字符串。
     *
     * @throws Exception 当测试 JSON 无法写入或读取时抛出
     */
    @Test
    void serializesUnsafeLongValuesAsStringsAndSafeValuesAsNumbers() throws Exception {
        // 使用与生产相同的定制器构造独立映射器，避免为了一个序列化规则启动完整服务。
        JsonMapper.Builder builder = JsonMapper.builder();
        new SafeLongSerializationConfiguration().customize(builder);
        JsonMapper mapper = builder.build();

        // 同时覆盖正向上界、下一个不安全整数、负向边界和普通计数。
        String json = mapper.writeValueAsString(Map.of(
                "safe", 9_007_199_254_740_991L,
                "unsafe", 5_811_349_164_979_012_829L,
                "negativeUnsafe", -9_007_199_254_740_992L,
                "count", 42L
        ));
        JsonNode node = mapper.readTree(json);

        // 安全范围内的值保持 JSON 数字，兼容原有计数、比较和排序逻辑。
        assertThat(node.get("safe").isNumber()).isTrue();
        assertThat(node.get("safe").asLong()).isEqualTo(9_007_199_254_740_991L);
        // 超出 Number.MAX_SAFE_INTEGER 的值必须逐位保留为十进制文本。
        assertThat(node.get("unsafe").isString()).isTrue();
        assertThat(node.get("unsafe").asString()).isEqualTo("5811349164979012829");
        assertThat(node.get("negativeUnsafe").isString()).isTrue();
        assertThat(node.get("negativeUnsafe").asString()).isEqualTo("-9007199254740992");
        assertThat(node.get("count").isNumber()).isTrue();
        assertThat(node.get("count").asLong()).isEqualTo(42L);
    }
}
