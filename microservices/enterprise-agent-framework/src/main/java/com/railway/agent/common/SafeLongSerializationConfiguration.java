package com.railway.agent.common;

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Configuration;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.std.StdSerializer;

/**
 * 微服务统一 JSON 序列化配置。
 *
 * <p>Snowflake ID 通常超过 JavaScript Number 的安全整数范围，若直接输出 JSON 数字，
 * 浏览器会在解析阶段舍入末位，随后用错误 ID 请求详情接口并得到 404。这里与单体版
 * 保持完全一致：安全范围内的 {@code long} 仍输出数字，超出范围的正负值输出字符串。</p>
 */
@Configuration
public class SafeLongSerializationConfiguration implements JsonMapperBuilderCustomizer {
    /** JavaScript Number.MAX_SAFE_INTEGER，也是 JSON 数字可被浏览器精确表示的最大整数。 */
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;

    /**
     * 向所有 Servlet 业务服务使用的 Jackson 3 构建器注册安全 Long 序列化器。
     *
     * @param builder Spring Boot 自动配置提供的 JSON 映射器构建器
     */
    @Override
    public void customize(JsonMapper.Builder builder) {
        // 独立模块避免覆盖平台已有的时间、枚举或其他自定义序列化规则。
        SimpleModule module = new SimpleModule();
        // 包装类型和基本类型都需要注册，否则 Map 或记录中的 Long 可能绕过定制。
        module.addSerializer(Long.class, new SafeLongSerializer(Long.class));
        module.addSerializer(long.class, new SafeLongSerializer(long.class));
        builder.addModule(module);
    }

    /**
     * 按 JavaScript 安全整数边界选择 JSON 数字或精确十进制字符串。
     */
    private static final class SafeLongSerializer extends StdSerializer<Long> {
        /**
         * 将实际注册的 Java 类型传递给 Jackson 序列化器基类。
         *
         * @param type {@link Long} 或 {@code long.class}
         */
        private SafeLongSerializer(Class<?> type) {
            super(type);
        }

        /**
         * 序列化单个 Long 值，保证跨 Java 与 JavaScript 边界时不丢失精度。
         *
         * @param value 待序列化数值
         * @param generator Jackson JSON 输出器
         * @param context 当前序列化上下文
         */
        @Override
        public void serialize(Long value, JsonGenerator generator, SerializationContext context) {
            if (value < -MAX_SAFE_INTEGER || value > MAX_SAFE_INTEGER) {
                // 字符串可保留全部十进制位，浏览器解析后不会转换为近似浮点数。
                generator.writeString(value.toString());
            } else {
                // 普通计数和安全范围内 ID 保持数字类型，避免破坏既有前端计算与排序。
                generator.writeNumber(value.longValue());
            }
        }
    }
}
