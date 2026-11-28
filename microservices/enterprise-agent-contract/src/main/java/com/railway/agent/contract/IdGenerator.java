package com.railway.agent.contract;

import java.util.UUID;

/** 使用 UUID 生成正长整数 ID，避免多服务时钟回拨造成 Snowflake 冲突。 */
public final class IdGenerator {
    /** 禁止实例化 ID 工具。 */
    private IdGenerator() {
    }

    /** 生成可安全写入 BIGINT 的正数主键。 */
    public static long next() {
        return UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE;
    }

    /** 生成不带连字符的事件标识。 */
    public static String nextHex() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
