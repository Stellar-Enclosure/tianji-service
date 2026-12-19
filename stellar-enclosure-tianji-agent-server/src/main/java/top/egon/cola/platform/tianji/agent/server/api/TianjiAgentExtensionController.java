package top.egon.cola.platform.tianji.agent.server.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.Nullable;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiExtensionOnboardingService;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiExtensionOnboardingService.InstallProposalVO;
import top.egon.cola.platform.tianji.agent.server.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.server.security.TianjiAgentPermissions;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Self-onboarding &amp; tenant-isolated visibility governance endpoints for Portal's
 * {@code /agent} workbench ("我的技能与工具" drawer and {@code AgentInstallCard}).
 */
@Slf4j
@RestController("tianjiAgentExtensionController")
@RequestMapping(path = "/api/tianji/v1/agent-runs/extensions", produces = MediaType.APPLICATION_JSON_VALUE)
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
@TianquanDataScope(menu = "portal.page.agent", fallbackMenus = {"tianji.page.runs", "tianji.page.dashboard"})
public class TianjiAgentExtensionController {

    private final TianjiExtensionOnboardingService onboardingService;
    private final TianjiAgentAccess access;

    @Operation(operationId = "tianji.agent.extension.listMine",
            summary = "List visible SI Skills, MCP tools, slash-menu options, and personal share requests")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.EXTENSION_LIST_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.extensionList",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping("/mine")
    public ResponseEntity<Map<String, Object>> listMine() {
        var actor = access.require(TianjiAgentPermissions.EXTENSION_LIST_API).actor();
        Map<String, Object> payload = onboardingService.listUserExtensionsAndRequests(actor);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(payload);
    }

    @Operation(operationId = "tianji.agent.extension.inspect",
            summary = "Inspect an external HTTPS MCP endpoint or GitHub Skill link and emit an install proposal")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.EXTENSION_INSPECT_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.extensionInspect",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.START_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.START)
    @PostMapping(path = "/inspect", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<InstallProposalVO> inspect(@Valid @RequestBody InspectExtensionCommand command) {
        var actor = access.require(TianjiAgentPermissions.EXTENSION_INSPECT_API).actor();
        String kind = command.kind() == null ? "" : command.kind().trim().toUpperCase(Locale.ROOT);
        InstallProposalVO proposal = switch (kind) {
            case "MCP" -> onboardingService.inspectMcpEndpoint(actor, command.url());
            case "SKILL" -> onboardingService.inspectGithubSkill(actor, command.url());
            default -> throw new IllegalArgumentException("Unsupported extension kind: " + command.kind());
        };
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(proposal);
    }

    @Operation(operationId = "tianji.agent.extension.install",
            summary = "Confirm one-click installation of an inspected MCP or Skill into personal SELF visibility")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.EXTENSION_INSTALL_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.extensionInstall",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.START_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.START)
    @TianquanDataScope(menu = "portal.page.agent", fallbackMenus = {"tianji.page.runs", "tianji.page.dashboard"}, mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(path = "/install", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<InstallProposalVO> install(@Valid @RequestBody ConfirmInstallCommand command) {
        var actor = access.require(TianjiAgentPermissions.EXTENSION_INSTALL_API).actor();
        InstallProposalVO installed = onboardingService.confirmSelfInstall(
                actor, command.proposalId(), command.chatId());
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(installed);
    }

    @Operation(operationId = "tianji.agent.extension.lifecycle",
            summary = "Enable, disable, or delete a personal self-installed SI extension")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.EXTENSION_LIFECYCLE_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.extensionLifecycle",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.START_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.START)
    @TianquanDataScope(menu = "portal.page.agent", fallbackMenus = {"tianji.page.runs", "tianji.page.dashboard"}, mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(path = "/{resourceId}/lifecycle", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> updateLifecycle(
            @PathVariable("resourceId") @Positive long resourceId,
            @Valid @RequestBody ExtensionLifecycleCommand command) {
        var actor = access.require(TianjiAgentPermissions.EXTENSION_LIFECYCLE_API).actor();
        Map<String, Object> updated = onboardingService.updatePersonalAssetLifecycle(actor, resourceId, command.action());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(updated);
    }

    @Operation(operationId = "tianji.agent.extension.submitShareRequest",
            summary = "Submit a tenant-isolated share approval request to expand visibility within the current tenant")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.EXTENSION_SHARE_REQUEST_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.extensionShareRequest",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.START_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.START)
    @TianquanDataScope(menu = "portal.page.agent", fallbackMenus = {"tianji.page.runs", "tianji.page.dashboard"}, mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(path = "/{resourceId}/share-requests", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> submitShareRequest(
            @PathVariable("resourceId") @Positive long resourceId,
            @Valid @RequestBody SubmitShareRequestCommand command) {
        var actor = access.require(TianjiAgentPermissions.EXTENSION_SHARE_REQUEST_API).actor();
        Map<String, Object> created = onboardingService.submitTenantShareRequest(
                actor, resourceId, command.targetScope(), command.targetIds(), command.reason());
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(created);
    }

    @Operation(operationId = "tianji.agent.extension.withdrawShareRequest",
            summary = "Withdraw a pending SI visibility share request submitted by the current user")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.EXTENSION_SHARE_REQUEST_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.extensionShareRequest",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.START_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.START)
    @TianquanDataScope(menu = "portal.page.agent", fallbackMenus = {"tianji.page.runs", "tianji.page.dashboard"}, mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(path = "/share-requests/{requestId}/withdraw", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> withdrawShareRequest(
            @PathVariable("requestId") @Positive long requestId,
            @Valid @RequestBody(required = false) WithdrawShareRequestCommand command) {
        var actor = access.require(TianjiAgentPermissions.EXTENSION_SHARE_REQUEST_API).actor();
        Long expectedVersion = command == null ? null : command.expectedVersion();
        Map<String, Object> withdrawn = onboardingService.withdrawTenantShareRequest(actor, requestId, expectedVersion);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(withdrawn);
    }

    public record InspectExtensionCommand(
            @NotBlank @Size(max = 16) String kind,
            @NotBlank @Size(max = 1024) String url) {
    }

    public record ConfirmInstallCommand(
            @NotBlank @Size(max = 128) String proposalId,
            @Nullable @Size(max = 128) String chatId) {
    }

    public record ExtensionLifecycleCommand(
            @NotBlank @Size(max = 32) String action) {
    }

    public record SubmitShareRequestCommand(
            @NotBlank @Size(max = 32) String targetScope,
            @Nullable @Size(max = 50) List<String> targetIds,
            @Nullable @Size(max = 1024) String reason) {
    }

    public record WithdrawShareRequestCommand(
            @Nullable Long expectedVersion) {
    }
}
