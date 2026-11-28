package com.railway.agent.scheduler.vo;

/** 手动触发或后台补偿的统一执行回执。 */
public record SchedulerRunVO(String jobCode, int affected, String state) {
    /** 构造成功回执。 */
    public static SchedulerRunVO success(String jobCode, int affected) {
        return new SchedulerRunVO(jobCode, affected, "SUCCESS");
    }
}
