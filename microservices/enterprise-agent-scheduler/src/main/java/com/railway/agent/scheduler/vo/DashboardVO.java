package com.railway.agent.scheduler.vo;

import java.util.List;
import java.util.Map;

/** 调度域聚合看板；summary 返回任务/策略/投递计数，metrics 返回事件投影。 */
public record DashboardVO(Map<String, Object> summary, List<Map<String, Object>> metrics) {
}
