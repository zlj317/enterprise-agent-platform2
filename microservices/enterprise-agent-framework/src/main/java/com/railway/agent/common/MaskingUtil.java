package com.railway.agent.common;

import java.util.regex.Pattern;

/** 微服务共用的敏感信息脱敏工具；审计、工具日志和导出均使用同一规则。 */
public final class MaskingUtil {
    /** 中国大陆手机号匹配。 */
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");
    /** 18 位居民身份证匹配。 */
    private static final Pattern ID_CARD = Pattern.compile("(?<!\\d)\\d{17}[0-9Xx](?!\\d)");
    /** 邮箱匹配。 */
    private static final Pattern EMAIL = Pattern.compile("(?<=^|[^\\w.-])[\\w.+-]+@[\\w.-]+\\.[A-Za-z]{2,}(?=$|[^\\w.-])");

    /** 禁止实例化工具类。 */
    private MaskingUtil() {
    }

    /** 脱敏身份证、手机号和邮箱本地部分。 */
    public static String mask(String value) {
        if (value == null) {
            return null;
        }
        String result = ID_CARD.matcher(value).replaceAll(match -> maskMiddle(match.group(), 6, 4));
        result = PHONE.matcher(result).replaceAll(match -> maskMiddle(match.group(), 3, 4));
        return EMAIL.matcher(result).replaceAll(match -> {
            String email = match.group();
            int at = email.indexOf('@');
            return maskMiddle(email.substring(0, at), 1, 1) + email.substring(at);
        });
    }

    /** 保留首尾指定长度，中间使用星号遮盖。 */
    private static String maskMiddle(String text, int left, int right) {
        if (text.length() <= left + right) {
            return "*".repeat(text.length());
        }
        return text.substring(0, left) + "*".repeat(text.length() - left - right) + text.substring(text.length() - right);
    }
}
