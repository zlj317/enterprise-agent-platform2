package com.railway.agent.common;

import java.util.List;

/**
 * 通用分页响应结构。
 * @param records 当前页的数据行。
 * @param total 分页前符合条件的总记录数。
 * @param page 规范化后的一基页码。
 * @param size 规范化后的单页最大记录数。
 */
public record PageResult<T>(List<T> records, long total, int page, int size) {}
