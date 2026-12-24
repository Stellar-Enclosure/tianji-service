package top.egon.cola.platform.tianji.process.adapter.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.contract.orchestration.CancelProcessCommand;
import top.egon.cola.platform.tianji.contract.orchestration.CancelProcessResult;
import top.egon.cola.platform.tianji.contract.orchestration.GetProcessInstanceQuery;
import top.egon.cola.platform.tianji.contract.orchestration.ProcessControlSnapshotDTO;
import top.egon.cola.platform.tianji.process.application.port.ProcessControlUseCase;
import top.egon.cola.platform.tianji.process.application.security.TianjiProcessAccess;
import top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import java.util.Objects;

/** Private owner control and cancellation operations. */
@RestController
@RequestMapping(path = "/api/tianji/v1/process-instances", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(prefix = "stellar.tianji.process", name = {"api.enabled", "cancellation.enabled"}, havingValue = "true")
@Tag(name = "tianji-process")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-process",
        entityDomainName = "天机流程与案例编排实体域",
        interfaceGroupCode = "tianji-process")
@TianquanDataScope(menu = "tianji.page.processInstances", fallbackMenus = {"tianji.page.processCorrelations"})
public class ProcessControlController {
    private final ProcessControlUseCase controls;
    private final TianjiProcessAccess access;

    public ProcessControlController(ProcessControlUseCase controls, TianjiProcessAccess access) {
        this.controls = Objects.requireNonNull(controls, "controls");
        this.access = Objects.requireNonNull(access, "access");
    }

    @Operation(operationId = "tianji.process.control.get", summary = "Get process instance control snapshot")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiProcessPermissions.CONTROL_API, type = ResourceType.API,
            labelPage = "tianji.process.permissions", labelKey = "api.process.control",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = {TianjiProcessPermissions.READ_SCOPE, TianjiProcessPermissions.CANCEL_SCOPE})
    @RequiresPermissions(codes = {TianjiProcessPermissions.READ, TianjiProcessPermissions.CANCEL})
    @GetMapping("/{instanceId}/control")
    public ResponseEntity<ProcessControlSnapshotDTO> control(@PathVariable("instanceId") String instanceId) {
        var actor = access.require(TianjiProcessPermissions.CONTROL_API);
        return noStore(controls.control(actor, new GetProcessInstanceQuery(instanceId)));
    }

    @Operation(operationId = "tianji.process.control.cancel", summary = "Cancel process instance")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiProcessPermissions.CANCEL_API, type = ResourceType.API,
            labelPage = "tianji.process.permissions", labelKey = "api.process.cancel",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = {TianjiProcessPermissions.READ_SCOPE, TianjiProcessPermissions.CANCEL_SCOPE})
    @RequiresPermissions(codes = {TianjiProcessPermissions.READ, TianjiProcessPermissions.CANCEL})
    @TianquanDataScope(menu = "tianji.page.processInstances", fallbackMenus = {"tianji.page.processCorrelations"},
            mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(path = "/{instanceId}/cancellations", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CancelProcessResult> cancel(@PathVariable("instanceId") String instanceId,
                                                       @RequestBody CancelProcessCommand command) {
        var actor = access.require(TianjiProcessPermissions.CANCEL_API);
        if (!instanceId.equals(command.instanceId())) throw new IllegalArgumentException("Process cancellation target is invalid");
        return noStore(controls.cancel(actor, command));
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore()).body(body);
    }
}
