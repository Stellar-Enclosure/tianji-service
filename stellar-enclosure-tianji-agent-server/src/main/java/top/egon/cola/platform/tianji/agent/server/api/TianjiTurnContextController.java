package top.egon.cola.platform.tianji.agent.server.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiContextContentCryptoService.TurnContextContentVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextService;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextService.TurnContextManifestViewVO;
import top.egon.cola.platform.tianji.agent.server.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.server.security.TianjiAgentPermissions;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

/**
 * Owner-isolated turn context manifest and decrypted 7-day payload endpoints (§5.1 & §5.5).
 */
@RestController("tianjiTurnContextController")
@RequestMapping(path = "/api/tianji/v1/agent-runs/{runId}", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(prefix = "stellar.tianji.agent.integrated-runtime", name = "enabled", havingValue = "true")
@Validated
@RequiredArgsConstructor(onConstructor_ = @Autowired)
@Tag(name = "tianji-agent")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-agent",
        entityDomainName = "天机智能体运行时实体域",
        interfaceGroupCode = "tianji-agent")
@TianquanDataScope(menu = "tianji.page.runs", fallbackMenus = {"tianji.page.dashboard", "portal.page.agent"})
public class TianjiTurnContextController {

    private final TianjiTurnContextService turnContextService;
    private final TianjiAgentAccess access;

    @Operation(operationId = "tianji.agent.run.getContextManifest", summary = "Read owned turn context manifest and zone token breakdown")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.CONTEXT_MANIFEST_SELF_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.contextManifestSelf",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping("/context-manifest")
    public ResponseEntity<TurnContextManifestViewVO> getContextManifest(
            @PathVariable("runId") @NotBlank @Size(max = 64) String runId) {
        var actor = access.require(TianjiAgentPermissions.CONTEXT_MANIFEST_SELF_API).actor();
        TurnContextManifestViewVO manifest = turnContextService.getOwnedManifest(actor, runId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(manifest);
    }

    @Operation(operationId = "tianji.agent.run.getContextContent", summary = "Read owned decrypted 7-day turn context payload")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.CONTEXT_CONTENT_SELF_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.contextContentSelf",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping("/context-content")
    public ResponseEntity<TurnContextContentVO> getContextContent(
            @PathVariable("runId") @NotBlank @Size(max = 64) String runId) {
        var actor = access.require(TianjiAgentPermissions.CONTEXT_CONTENT_SELF_API).actor();
        TurnContextContentVO content = turnContextService.getOwnedContent(actor, runId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(content);
    }
}
