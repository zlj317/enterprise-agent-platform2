package com.railway.agent.common;

import java.util.regex.Pattern;

/** 用于日志、审计明细和预览内容的无状态敏感信息脱敏工具。 */
public final class MaskingUtil {
    /** 中国大陆手机号正则，通过数字边界避免误匹配长号码片段。 */
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");
    /** 18 位居民身份证正则，允许末位为 X。 */
    private static final Pattern ID_CARD = Pattern.compile("(?<!\\d)\\d{17}[0-9Xx](?!\\d)");
    /** 邮箱正则，通过边界避免匹配到更长 token 的内部。 */
    private static final Pattern EMAIL = Pattern.compile("(?<=^|[^\\w.-])[\\w.+-]+@[\\w.-]+\\.[A-Za-z]{2,}(?=$|[^\\w.-])");

    /** 工具类不允许实例化。 */
    private MaskingUtil() {
    }

    /** 脱敏身份证、手机号和邮箱本地部分，同时保留有助于识别的格式特征。 */
    public static String mask(String value) {
        if (value == null) {
            return null;
        }
        String result = ID_CARD.matcher(value).replaceAll(m -> maskMiddle(m.group(), 6, 4));
        result = PHONE.matcher(result).replaceAll(m -> maskMiddle(m.group(), 3, 4));
        return EMAIL.matcher(result).replaceAll(m -> {
            String email = m.group();
            int at = email.indexOf('@');
            return maskMiddle(email.substring(0, at), 1, 1) + email.substring(at);
        });
    }

    /** 将字符串中间部分替换为星号；过短的值直接全部隐藏。 */
    private static String maskMiddle(String text, int left, int right) {
        if (text.length() <= left + right) {
            return "*".repeat(text.length());
        }
        return text.substring(0, left) + "*".repeat(text.length() - left - right) + text.substring(text.length() - right);
    }
}
