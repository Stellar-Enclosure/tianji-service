package top.egon.cola.platform.tianji.process.infrastructure.security.tianquan;

import java.util.Set;

/**
 * Verified actor resolved from Tianquan unified session service ({@code /api/v1/tianquan/me/permissions}).
 */
public record TianjiProcessTianquanActor(
        long tenantId,
        String tenantCode,
        boolean superAdmin,
        Long userId,
        String username,
        Set<String> subscribedApps
) {
    public boolean hasApp(String appCode) {
        if (superAdmin) {
            return true;
        }
        return subscribedApps != null && subscribedApps.contains(appCode);
    }
}
