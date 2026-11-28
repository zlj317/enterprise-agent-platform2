package com.railway.agent.quota.vo;

import jakarta.validation.constraints.Size;

/** 月度账单生成请求；空月份沿用单体语义并取当前业务月。 */
public record BillGenerateVO(@Size(max = 7) String month) {
}
