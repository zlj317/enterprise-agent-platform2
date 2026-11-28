package com.railway.agent.common;

import com.railway.agent.contract.ApiException;

import java.util.LinkedHashMap;
import java.util.Map;

/** 每个服务独立声明可读写表，杜绝跨域直写和客户端拼接任意表名。 */
public class ResourceCatalog {
    /** 稳定资源键到表定义的映射。 */
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    /** 注册一个领域资源。 */
    public ResourceCatalog register(String key, String table, String idColumn, boolean readOnly) {
        entries.put(key, new Entry(table, idColumn, readOnly));
        return this;
    }

    /** 返回不可变资源目录，供控制器和内部读接口共享。 */
    public Map<String, Entry> entries() {
        return Map.copyOf(entries);
    }

    /** 校验资源键，未知键统一返回 404。 */
    public Entry require(String key) {
        Entry entry = entries.get(key);
        if (entry == null) {
            throw ApiException.notFound("Unsupported resource type");
        }
        return entry;
    }

    /** 白名单资源定义。 */
    public record Entry(String table, String idColumn, boolean readOnly) {
    }
}
