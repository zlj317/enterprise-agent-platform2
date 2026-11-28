package com.railway.agent.core;

import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.PageResult;

import java.util.List;
import java.util.Map;

/** Agent Core 用户记忆领域接口；兼容单体版查询、词法召回和显式生命周期操作。 */
public interface MemoryService {
    /** 按类型统计当前用户活跃记忆，并保留单体版总量包含过期记录的口径。 */
    Map<String, Object> summary(CallContext context);

    /** 分页查询活跃记忆；拥有清理权限的身份可查看租户内全部用户。 */
    PageResult<Map<String, Object>> page(CallContext context, Long appId, String type, int page, int size);

    /** 仅在当前用户范围内执行有界词法召回，并返回兼容评分字段。 */
    List<Map<String, Object>> search(CallContext context, String query, Long appId, int topK);

    /** 新建当前用户记忆，规范化类型和重要度并可设置过期时间。 */
    Map<String, Object> create(CallContext context, Long appId, String type, String content,
                               double importance, Integer expiresInDays);

    /** 更新当前用户记忆；用户管理员可在租户范围内管理其他用户记录。 */
    Map<String, Object> update(CallContext context, long id, Long appId, String type,
                               String content, Double importance);

    /** 软删除单条记忆，并返回可持久化的幂等结果。 */
    Map<String, Object> delete(CallContext context, long id);

    /** 清空当前用户全部记忆或指定应用范围，并返回实际删除数量。 */
    Map<String, Object> clear(CallContext context, Long appId);
}
