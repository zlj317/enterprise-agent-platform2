package com.railway.agent.iam;

import com.railway.agent.contract.CallContext;

/** 不透明 Bearer 会话存储契约；生产实现必须跨 IAM 实例共享。 */
public interface SessionStore {
    /** 按 Token 读取未过期的上下文，不存在时返回 null。 */
    CallContext load(String token);

    /** 保存上下文，并按上下文过期时间设置 TTL。 */
    void save(String token, CallContext context);

    /** 注销时删除会话。 */
    void delete(String token);
}
