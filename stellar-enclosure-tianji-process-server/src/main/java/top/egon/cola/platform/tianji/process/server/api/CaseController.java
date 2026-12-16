package top.egon.cola.platform.tianji.process.server.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.contract.orchestration.ActOnPlanItemCommand;
import top.egon.cola.platform.tianji.contract.orchestration.CaseInstanceDTO;
import top.egon.cola.platform.tianji.contract.orchestration.CaseInstanceQuery;
import top.egon.cola.platform.tianji.contract.orchestration.CaseOperationResult;
import top.egon.cola.platform.tianji.contract.orchestration.StartCaseCommand;
import top.egon.cola.platform.tianji.process.server.execution.FlowableCaseService;
import top.egon.cola.platform.tianji.process.server.security.TianjiCaseAccess;
import top.egon.cola.platform.tianji.process.server.security.TianjiProcessPermissions;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import java.util.Objects;

/** Private Case operations use the existing fixed contract and trusted current operation context. */
@RestController
@RequestMapping(path = "/api/tianji/v1/cases", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(prefix = "stellar.tianji.process", name = {"api.enabled", "cases.enabled"}, havingValue = "true")
@Tag(name = "tianji-process")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-process",
        entityDomainName = "天机流程与案例编排实体域",
        interfaceGroupCode = "tianji-process")
@TianquanDataScope(menu = "tianji.page.cases")
public class CaseController {
    private final FlowableCaseService cases;
    private final TianjiCaseAccess access;
    public CaseController(FlowableCaseService cases, TianjiCaseAccess access) { this.cases = Objects.requireNonNull(cases, "cases"); this.access = Objects.requireNonNull(access, "access"); }
    @Operation(operationId = "tianji.process.case.start", summary = "Start CMMN case instance")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiProcessPermissions.CASE_START_API, type = ResourceType.API, labelPage = "tianji.process.permissions", labelKey = "api.case.start",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE}, oauthScopes = TianjiProcessPermissions.CASE_START_SCOPE)
    @RequiresPermissions(codes = TianjiProcessPermissions.CASE_START)
    @TianquanDataScope(menu = "tianji.page.cases", mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(path = "/start", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CaseInstanceDTO> start(@RequestBody StartCaseCommand command) {
        var context = access.require(TianjiProcessPermissions.CASE_START_API);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore()).body(cases.start(context, command));
    }
    @Operation(operationId = "tianji.process.case.get", summary = "Get CMMN case instance")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiProcessPermissions.CASE_GET_API, type = ResourceType.API, labelPage = "tianji.process.permissions", labelKey = "api.case.get",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE}, oauthScopes = TianjiProcessPermissions.CASE_READ_SCOPE)
    @RequiresPermissions(codes = TianjiProcessPermissions.CASE_READ)
    @PostMapping(path = "/get", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CaseInstanceDTO> get(@RequestBody CaseInstanceQuery query) {
        var context = access.require(TianjiProcessPermissions.CASE_GET_API);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore()).body(cases.get(context, query));
    }
    @Operation(operationId = "tianji.process.case.actOnPlanItem", summary = "Act on CMMN case plan item")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiProcessPermissions.CASE_PLAN_ITEM_ACT_API, type = ResourceType.API, labelPage = "tianji.process.permissions", labelKey = "api.case.actPlanItem",
            allowedPrincipals = PermissionManifest.PrincipalType.USER, oauthScopes = TianjiProcessPermissions.CASE_PLAN_ITEM_ACT_SCOPE)
    @RequiresPermissions(codes = TianjiProcessPermissions.CASE_PLAN_ITEM_ACT)
    @TianquanDataScope(menu = "tianji.page.cases", mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(path = "/act-plan-item", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CaseOperationResult> actOnPlanItem(@RequestBody ActOnPlanItemCommand command) {
        var context = access.require(TianjiProcessPermissions.CASE_PLAN_ITEM_ACT_API);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore()).body(cases.actOnPlanItem(context, command));
    }
}
