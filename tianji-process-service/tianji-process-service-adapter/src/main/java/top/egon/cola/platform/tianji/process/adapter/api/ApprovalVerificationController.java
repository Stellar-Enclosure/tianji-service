package top.egon.cola.platform.tianji.process.adapter.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.contract.orchestration.ApprovalClient;
import top.egon.cola.platform.tianji.contract.orchestration.OrchestrationRequestDigests;
import top.egon.cola.platform.tianji.contract.orchestration.VerifiedApprovalDTO;
import top.egon.cola.platform.tianji.contract.orchestration.VerifyApprovalQuery;
import top.egon.cola.platform.tianji.process.common.identity.ApprovalVerificationContext;
import top.egon.cola.platform.tianji.process.application.security.TianjiApprovalVerificationAccess;
import top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions;
import top.egon.cola.platform.tianji.process.application.port.ApprovalVerificationUseCase;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import java.util.List;
import java.util.Map;
import java.util.Objects;

@RestController
@RequestMapping(path = ApprovalClient.PATH, produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(prefix = "stellar.tianji.process", name = {"api.enabled", "approval-verification.enabled"}, havingValue = "true")
@Tag(name = "tianji-process")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-process",
        entityDomainName = "天机流程与案例编排实体域",
        interfaceGroupCode = "tianji-process")
public class ApprovalVerificationController {
    private static final Logger log = LoggerFactory.getLogger(ApprovalVerificationController.class);
    private final ApprovalVerificationUseCase approvals;
    private final TianjiApprovalVerificationAccess access;
    public ApprovalVerificationController(ApprovalVerificationUseCase approvals, TianjiApprovalVerificationAccess access) { this.approvals = Objects.requireNonNull(approvals, "approvals"); this.access = Objects.requireNonNull(access, "access"); }

    @Operation(operationId = "tianji.process.approval.verify", summary = "Verify human approval provenance")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.INTERNAL)
    @PermissionResource(key = TianjiProcessPermissions.APPROVAL_VERIFY_API, type = ResourceType.API, labelPage = "tianji.process.permissions", labelKey = "api.task.approval.verify",
            allowedPrincipals = PermissionManifest.PrincipalType.SERVICE, oauthScopes = ApprovalClient.VERIFY_SCOPE)
    @RequiresPermissions(codes = TianjiProcessPermissions.APPROVAL_VERIFY)
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<VerifiedApprovalDTO> verify(@RequestBody VerifyApprovalQuery query) {
        ApprovalVerificationContext context = null;
        try { context = access.require(); return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(approvals.verify(context, query)); }
        catch (RuntimeException failure) {
            String consumer = context == null ? null : OrchestrationRequestDigests.hash(List.of("TIANJI_APPROVAL_CONSUMER_AUDIT_V1", Long.toString(context.actor().tenantId()), context.actor().issuerFingerprint(), context.actor().subjectId()), Map.of());
            log.warn("Approval verification rejected: policy={}, requestSha256={}, consumerSha256={}, stage={}, type={}", query.policyRef(), query.fingerprint(), consumer, context == null ? "AUTHORIZATION" : "PROVENANCE", failure.getClass().getName());
            throw failure;
        }
    }
}
