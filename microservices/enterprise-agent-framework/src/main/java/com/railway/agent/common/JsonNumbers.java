package com.railway.agent.common;

/**
 * 动态 JSON 数值读取工具。
 *
 * <p>安全 Long 序列化器会把超出 JavaScript 安全整数范围的 ID 写成 JSON 字符串。
 * 内部 HTTP、Outbox 事件和幂等响应反序列化为 {@code Map} 后，这些值仍然是字符串，
 * 因此所有动态读取端都必须同时兼容 {@link Number} 和十进制文本。</p>
 */
public final class JsonNumbers {
    /** 工具类只提供静态方法，不允许实例化。 */
    private JsonNumbers() {
    }

    /**
     * 读取长整数，缺失、空白或非法文本返回零。
     *
     * @param value 动态 JSON 值
     * @return 精确长整数；无法解析时返回零
     */
    public static long longValue(Object value) {
        return longValue(value, 0L);
    }

    /**
     * 读取长整数，并允许调用方指定受控默认值。
     *
     * @param value 动态 JSON 值
     * @param defaultValue 缺失或非法时使用的默认值
     * @return 精确长整数或默认值
     */
    public static long longValue(Object value, long defaultValue) {
        // Number 包含 Long、Integer、BigInteger 和 JDBC 常见数值类型，直接转换不会经过浮点数。
        if (value instanceof Number number) {
            return number.longValue();
        }
        // 文本可能来自安全 Long 序列化，也可能来自外部系统；统一去除首尾空白。
        if (value instanceof CharSequence text) {
            String normalized = text.toString().trim();
            if (!normalized.isEmpty()) {
                try {
                    // Long.parseLong 保留全部十进制位，并拒绝溢出和小数，避免静默精度损失。
                    return Long.parseLong(normalized);
                } catch (NumberFormatException ignored) {
                    // 动态事件允许缺字段，非法值由调用方按零或指定默认值处理。
                    return defaultValue;
                }
            }
        }
        return defaultValue;
    }

    /**
     * 读取整数，缺失或非法文本返回零。
     *
     * @param value 动态 JSON 值
     * @return 整数值；无法解析时返回零
     */
    public static int intValue(Object value) {
        return intValue(value, 0);
    }

    /**
     * 读取整数，并允许调用方指定受控默认值。
     *
     * @param value 动态 JSON 值
     * @param defaultValue 缺失或非法时使用的默认值
     * @return 整数值或默认值
     */
    public static int intValue(Object value, int defaultValue) {
        // 先按 long 解析可复用完整边界校验，再按既有调用语义转换为 int。
        return (int) longValue(value, defaultValue);
    }

    /**
     * 读取有限双精度数值，缺失、非法文本或非有限值返回零。
     *
     * @param value 动态 JSON 值
     * @return 双精度数值；无法解析时返回零
     */
    public static double doubleValue(Object value) {
        return doubleValue(value, 0D);
    }

    /**
     * 读取有限双精度数值，并允许调用方指定受控默认值。
     *
     * @param value 动态 JSON 值
     * @param defaultValue 缺失、非法或非有限时使用的默认值
     * @return 双精度数值或默认值
     */
    public static double doubleValue(Object value, double defaultValue) {
        // 普通 JSON 数字直接读取，避免不必要的文本往返。
        if (value instanceof Number number) {
            double result = number.doubleValue();
            return Double.isFinite(result) ? result : defaultValue;
        }
        // 成本等字段可能由外部系统以字符串传输，也必须接受标准十进制和科学计数法。
        if (value instanceof CharSequence text) {
            String normalized = text.toString().trim();
            if (!normalized.isEmpty()) {
                try {
                    double result = Double.parseDouble(normalized);
                    // NaN 和无穷大会破坏聚合与配额计算，统一按受控默认值处理。
                    return Double.isFinite(result) ? result : defaultValue;
                } catch (NumberFormatException ignored) {
                    // 非法动态值不向事件消费线程抛出未处理异常。
                    return defaultValue;
                }
            }
        }
        return defaultValue;
    }
}
