package top.egon.cola.platform.tianji.process.adapter.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.contract.orchestration.GetProcessInstanceQuery;
import top.egon.cola.platform.tianji.contract.orchestration.ProcessWorkerFailuresDTO;
import top.egon.cola.platform.tianji.contract.orchestration.RecoverProcessWorkerCommand;
import top.egon.cola.platform.tianji.contract.orchestration.RecoverProcessWorkerResult;
import top.egon.cola.platform.tianji.process.application.port.ProcessWorkerRecoveryUseCase;
import top.egon.cola.platform.tianji.process.application.security.TianjiProcessAccess;
import top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import java.util.Objects;

/** Private owner observation and Worker recovery operations. */
@RestController
@RequestMapping(path = "/api/tianji/v1/process-instances", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(prefix = "stellar.tianji.process",
        name = {"api.enabled", "worker.enabled", "worker-recovery.enabled"}, havingValue = "true")
@Tag(name = "tianji-process")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-process",
        entityDomainName = "天机流程与案例编排实体域",
        interfaceGroupCode = "tianji-process")
@TianquanDataScope(menu = "tianji.page.workerFailures")
public class ProcessWorkerRecoveryController {
    private final ProcessWorkerRecoveryUseCase service;
    private final TianjiProcessAccess access;

    public ProcessWorkerRecoveryController(@Qualifier("processWorkerRecoveryService") ProcessWorkerRecoveryUseCase service,
                                           TianjiProcessAccess access) {
        this.service = Objects.requireNonNull(service, "service");
        this.access = Objects.requireNonNull(access, "access");
    }

    @Operation(operationId = "tianji.process.workerRecovery.listFailures", summary = "List process worker failures")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiProcessPermissions.WORKER_FAILURES_API, type = ResourceType.API,
            labelPage = "tianji.process.permissions", labelKey = "api.process.workerFailures",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = {TianjiProcessPermissions.READ_SCOPE, TianjiProcessPermissions.WORKER_RECOVER_SCOPE})
    @RequiresPermissions(codes = {TianjiProcessPermissions.READ, TianjiProcessPermissions.WORKER_RECOVER})
    @GetMapping("/{instanceId}/worker-failures")
    public ResponseEntity<ProcessWorkerFailuresDTO> failures(@PathVariable("instanceId") String instanceId) {
        var actor = access.require(TianjiProcessPermissions.WORKER_FAILURES_API);
        return noStore(service.workerFailures(actor, new GetProcessInstanceQuery(instanceId)));
    }

    @Operation(operationId = "tianji.process.workerRecovery.recover", summary = "Recover failed process worker task")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiProcessPermissions.WORKER_RECOVERIES_API, type = ResourceType.API,
            labelPage = "tianji.process.permissions", labelKey = "api.process.workerRecoveries",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = {TianjiProcessPermissions.READ_SCOPE, TianjiProcessPermissions.WORKER_RECOVER_SCOPE})
    @RequiresPermissions(codes = {TianjiProcessPermissions.READ, TianjiProcessPermissions.WORKER_RECOVER})
    @TianquanDataScope(menu = "tianji.page.workerFailures", mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(path = "/{instanceId}/worker-recoveries", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<RecoverProcessWorkerResult> recover(@PathVariable("instanceId") String instanceId,
                                                              @RequestBody RecoverProcessWorkerCommand command) {
        var actor = access.require(TianjiProcessPermissions.WORKER_RECOVERIES_API);
        if (!instanceId.equals(command.instanceId())) throw new IllegalArgumentException("Process Worker recovery target is invalid");
        return noStore(service.recoverWorker(actor, command));
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore()).body(body);
    }
}
