package com.railway.agent.common;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;

/** 服务端的统一动作权限校验，不依赖前端隐藏按钮。 */
public final class AccessControl {
    /** 禁止实例化权限工具。 */
    private AccessControl() {
    }

    /** 缺失权限时返回稳定 403，避免继续访问领域数据。 */
    public static void require(CallContext context, String permission) {
        if (!context.hasPermission(permission)) {
            throw new ApiException(403, permission, "PERMISSION_DENIED", "PERMISSION_DENIED");
        }
    }

    /** 拒绝平台公开接口之外的匿名或系统跨租户访问。 */
    public static void requireTenant(CallContext context) {
        if (context.tenantId() <= 0) {
            throw new ApiException(403, "Tenant context is required", "PERMISSION_DENIED", "TENANT_REQUIRED");
        }
    }
}
