package com.railway.agent.model.service;

import com.railway.agent.contract.CallContext;
import com.railway.agent.model.vo.ModelGenerationVO;
import com.railway.agent.model.vo.ModelGenerateVO;
import com.railway.agent.model.vo.ModelTestVO;

import java.util.List;
import java.util.Map;

/** 模型网关领域接口；路由、用量事实和供应商凭据均在本服务内处理。 */
public interface ModelGatewayService {
    /** 按主备链生成答案，并写入一次运行用量事实。 */
    ModelGenerationVO generate(CallContext context, ModelGenerateVO request);

    /** 测试指定模型的连通性并更新健康状态。 */
    Map<String, Object> test(CallContext context, ModelTestVO request);

    /** 汇总最近若干天的模型和应用用量。 */
    Map<String, Object> usage(CallContext context, int days);

    /** 返回指定 YYYY-MM 月份的账单分组，供配额域生成确定性账单。 */
    List<Map<String, Object>> billingGroups(CallContext context, String month);
}
