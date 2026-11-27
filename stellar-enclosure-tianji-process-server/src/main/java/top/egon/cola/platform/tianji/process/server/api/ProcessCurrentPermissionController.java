package top.egon.cola.platform.tianji.process.server.api;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.common.core.pojo.ResultRecord;
import top.egon.cola.platform.tianji.process.server.security.TianjiProcessPermissions;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.EffectivePermissionSnapshot;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceAccess;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.CurrentEffectivePermissionView;

/** Returns the verified Process user's current, deployment-bound console permission view. */
@Slf4j
@RestController("processCurrentPermissionController")
@ConditionalOnProperty(name = {"stellar.tianji.process.api.enabled", "egon.cola.platform.tianquan.jianshen.enabled"},
        havingValue = "true")
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public class ProcessCurrentPermissionController {
    public static final String PATH = "/api/tianji/v1/authorization/effective-permissions";

    @Qualifier("currentEffectivePermissionView") private final CurrentEffectivePermissionView permissions;

    @PermissionResource(key = TianjiProcessPermissions.CURRENT_AUTH_API, type = ResourceType.API,
            labelPage = "tianji.process.permissions", labelKey = "api.authorization.current", access = ResourceAccess.PUBLIC,
            allowedPrincipals = PermissionManifest.PrincipalType.USER)
    @GetMapping(path = PATH, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ResultRecord<EffectivePermissionSnapshot>> current(HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ResultRecord.success(permissions.current(request, TianjiProcessPermissions.CURRENT_AUTH_API)));
    }
}
