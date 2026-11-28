package com.railway.agent.audit.service;

import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.PageResult;
import com.railway.agent.audit.vo.AuditLogVO;
import com.railway.agent.audit.vo.AuditPageVO;
import com.railway.agent.audit.vo.AuditRecordVO;
import com.railway.agent.audit.vo.RiskDecisionVO;
import com.railway.agent.audit.vo.RiskInspectVO;
import com.railway.agent.audit.vo.RiskRuleTestVO;

import java.util.Map;

/** 审计与安全领域接口。 */
public interface AuditSecurityService {
    /** 检查输入或输出内容，并持久化每次命中。 */
    RiskDecisionVO inspect(CallContext context, RiskInspectVO request);

    /** 测试规则但不写命中历史。 */
    Map<String, Object> testRule(CallContext context, RiskRuleTestVO request);

    /** 追加租户审计哈希链。 */
    long record(CallContext context, AuditRecordVO request);

    /** 分页查询审计。 */
    AuditPageVO page(CallContext context, String action, Long userId, String resourceType, int page, int size);

    /** 校验审计哈希链。 */
    Map<String, Object> verify(CallContext context);

    /** 导出审计 CSV，并记录导出水印。 */
    String export(CallContext context);

    /** 返回治理页使用的 snake_case 审计分页，不改变安全域既有 VO 契约。 */
    PageResult<Map<String, Object>> compatibleAuditPage(CallContext context, String action, Long userId,
                                                        String resourceType, int page, int size);

    /** 汇总合规控制项和灾备计划状态，供调度域生成治理总览。 */
    Map<String, Object> governanceSummary(CallContext context);

    /** 幂等执行模拟灾备演练，并写入同事务审计链。 */
    Map<String, Object> drill(CallContext context, long planId, String idempotencyKey);

    /** 幂等测试候选风控规则，不保存规则或命中历史。 */
    Map<String, Object> testGovernanceRule(CallContext context, RiskRuleTestVO request, String idempotencyKey);
}
