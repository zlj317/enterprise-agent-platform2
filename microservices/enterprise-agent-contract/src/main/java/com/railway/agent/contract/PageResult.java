package com.railway.agent.contract;

import java.util.List;

/** 统一分页响应，避免各领域服务返回不同分页字段。 */
public record PageResult<T>(List<T> records, long total, int page, int size) {
    /** 创建不超过 500 条的安全分页结果。 */
    public static <T> PageResult<T> of(List<T> records, long total, int page, int size) {
        return new PageResult<>(records, total, Math.max(1, page), Math.min(500, Math.max(1, size)));
    }
}
