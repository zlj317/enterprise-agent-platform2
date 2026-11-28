package com.railway.agent.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigInteger;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 动态 JSON 数值兼容回归测试，覆盖安全 Long 字符串、非法值和有限小数。 */
class JsonNumbersTest {
    /** 验证 Number 与 unsafe Long 字符串都能精确读取，不经过 JavaScript 浮点数。 */
    @Test
    void readsNumbersAndUnsafeLongStringsWithoutPrecisionLoss() {
        long unsafeId = 5_811_349_164_979_012_829L;

        assertThat(JsonNumbers.longValue(unsafeId)).isEqualTo(unsafeId);
        assertThat(JsonNumbers.longValue("5811349164979012829")).isEqualTo(unsafeId);
        assertThat(JsonNumbers.longValue(BigInteger.valueOf(unsafeId))).isEqualTo(unsafeId);
        assertThat(JsonNumbers.longValue("  +5811349164979012829  ")).isEqualTo(unsafeId);
    }

    /** 验证空值、空白、溢出和非法文本不会破坏事件处理线程。 */
    @Test
    void usesControlledDefaultsForMissingOrMalformedValues() {
        assertThat(JsonNumbers.longValue(null)).isZero();
        assertThat(JsonNumbers.longValue("")).isZero();
        assertThat(JsonNumbers.longValue("   ")).isZero();
        assertThat(JsonNumbers.longValue("not-a-number")).isZero();
        assertThat(JsonNumbers.longValue("9223372036854775808")).isZero();
        assertThat(JsonNumbers.longValue("invalid", -1L)).isEqualTo(-1L);
        assertThat(JsonNumbers.intValue("invalid", 3)).isEqualTo(3);
        assertThat(JsonNumbers.doubleValue("NaN", 1.5D)).isEqualTo(1.5D);
        assertThat(JsonNumbers.doubleValue(Double.POSITIVE_INFINITY)).isZero();
    }

    /** 验证整数与成本字段兼容数字、十进制文本和科学计数法。 */
    @Test
    void readsIntegerAndFiniteDecimalValues() {
        assertThat(JsonNumbers.intValue("42")).isEqualTo(42);
        assertThat(JsonNumbers.intValue(42L, 7)).isEqualTo(42);
        assertThat(JsonNumbers.doubleValue("1.25")).isEqualTo(1.25D);
        assertThat(JsonNumbers.doubleValue(" 2.5e-2 ")).isEqualTo(0.025D);
        assertThat(JsonNumbers.doubleValue(0.75D, 1D)).isEqualTo(0.75D);
        assertThat(JsonNumbers.doubleValue("invalid")).isZero();
    }

    /**
     * 使用生产安全 Long 序列化器验证 Map JSON 往返后仍能恢复精确 ID。
     *
     * @throws Exception 当测试 JSON 无法写入或读取时抛出
     */
    @Test
    void restoresUnsafeIdAfterSafeLongJsonRoundTrip() throws Exception {
        JsonMapper.Builder builder = JsonMapper.builder();
        new SafeLongSerializationConfiguration().customize(builder);
        JsonMapper mapper = builder.build();
        long taskId = 5_811_349_164_979_012_829L;

        String json = mapper.writeValueAsString(Map.of("taskId", taskId));
        Map<?, ?> restored = mapper.readValue(json, Map.class);

        assertThat(restored.get("taskId")).isInstanceOf(String.class);
        assertThat(JsonNumbers.longValue(restored.get("taskId"))).isEqualTo(taskId);
    }
}
