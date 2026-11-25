package com.railway.agent.config;

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Configuration;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.std.StdSerializer;


/** 定制 Jackson 3，避免浏览器端 JavaScript 解析大整数 ID 时丢失精度。 */
@Configuration
public class JacksonConfig implements JsonMapperBuilderCustomizer {
    /** JavaScript Number.MAX_SAFE_INTEGER，超过该范围的值必须序列化为字符串。 */
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;

    /** 为包装类型和基本类型的 Long 注册同一个安全序列化器。 */
    @Override
    public void customize(JsonMapper.Builder builder) {
        SimpleModule module = new SimpleModule();
        module.addSerializer(Long.class, new SafeLongSerializer(Long.class));
        module.addSerializer(long.class, new SafeLongSerializer(long.class));
        builder.addModule(module);
    }

    /** 安全范围内的 ID 输出 JSON 数字，Snowflake 级别的大 ID 输出精确十进制字符串。 */
    private static final class SafeLongSerializer extends StdSerializer<Long> {
        /** 向 Jackson 序列化器基类传入基本类型或包装类型。 */
        private SafeLongSerializer(Class<?> type) {
            super(type);
        }

        @Override
        public void serialize(Long value, JsonGenerator generator, SerializationContext context) {
            if (value < -MAX_SAFE_INTEGER || value > MAX_SAFE_INTEGER) {
                // 字符串编码可保证 JavaScript 解析响应时保留每一位数字。
                generator.writeString(value.toString());
            } else {
                generator.writeNumber(value.longValue());
            }
        }
    }
}
