package top.egon.cola.platform.tianji.process.adapter.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.MediaType;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.contract.orchestration.CaseInstanceDTO;
import top.egon.cola.platform.tianji.contract.orchestration.CaseInstanceQuery;
import top.egon.cola.platform.tianji.process.domain.execution.CaseQueryService;
import top.egon.cola.platform.tianji.process.application.security.TianjiCaseAccess;
import top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import java.util.Objects;

/** Case query is available independently of the Case execution and maintenance feature. */
@RestController
@RequestMapping(path = "/api/tianji/v1/cases", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnExpression("${stellar.tianji.process.api.enabled:false} && "
        + "(${stellar.tianji.process.cases.enabled:false} || ${stellar.tianji.process.api.case-read-enabled:false})")
@Tag(name = "tianji-process")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-process",
        entityDomainName = "天机流程与案例编排实体域",
        interfaceGroupCode = "tianji-process")
@TianquanDataScope(menu = "tianji.page.cases")
public class CaseQueryController {
    private final CaseQueryService cases;
    private final TianjiCaseAccess access;

    public CaseQueryController(CaseQueryService cases, TianjiCaseAccess access) {
        this.cases = Objects.requireNonNull(cases, "cases");
        this.access = Objects.requireNonNull(access, "access");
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
}
