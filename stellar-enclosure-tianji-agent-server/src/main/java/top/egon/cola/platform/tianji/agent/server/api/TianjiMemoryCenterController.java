package top.egon.cola.platform.tianji.agent.server.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiLiveMemoryRepository.MemoryAccessLogVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiLiveMemoryRepository.ProfilePreferenceVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiLiveMemoryService;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiLiveMemoryService.MemoryCenterItemVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiLiveMemoryService.MemoryCenterOverviewVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiLiveMemoryService.UndoRunResultVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiObservabilityAdminService;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiObservabilityAdminService.ObservabilityAccessAuditVO;
import top.egon.cola.platform.tianji.agent.server.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.server.security.TianjiAgentPermissions;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import java.util.List;
import java.util.Map;

/**
 * Personal Memory Center REST endpoints mounted under {@code /api/tianji/v1/memories/center}
 * so the existing Gateway HTTPRoute prefix {@code /tianji/api/tianji/v1/memories} routes directly
 * to {@code tianji-agent-api}. Every endpoint operates exclusively on the authenticated caller's
 * own {@code OwnerKey} ({@code agent:{agentKey}} and {@code user:profile} scopes).
 */
@Slf4j
@Validated
@RestController("tianjiMemoryCenterController")
@RequestMapping(path = "/api/tianji/v1/memories/center", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(prefix = "stellar.tianji.agent.integrated-runtime", name = "enabled", havingValue = "true")
@RequiredArgsConstructor(onConstructor_ = @Autowired)
@Tag(name = "tianji-agent")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-agent",
        entityDomainName = "天机智能体运行时实体域",
        interfaceGroupCode = "tianji-agent")
@TianquanDataScope(menu = "tianji.page.memoryCenter", fallbackMenus = {"portal.page.agent", "tianji.page.runs", "tianji.page.dashboard"})
public class TianjiMemoryCenterController {

    private final TianjiLiveMemoryService memoryService;
    private final TianjiAgentAccess access;
    private final ObjectProvider<TianjiObservabilityAdminService> observabilityAdminServices;

    @Operation(operationId = "tianji.agent.memoryCenter.overview",
            summary = "Read personal dual-scope memory overview and cross-Agent profile toggle")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.MEMORY_CENTER_OVERVIEW_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.memoryCenterOverview",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping("/overview")
    public ResponseEntity<MemoryCenterOverviewVO> overview() {
        var actor = access.require(TianjiAgentPermissions.MEMORY_CENTER_OVERVIEW_API).actor();
        return noStore(memoryService.getOverview(actor));
    }

    @Operation(operationId = "tianji.agent.memoryCenter.list",
            summary = "List personal long-term memories across profile and Agent scopes")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.MEMORY_CENTER_LIST_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.memoryCenterList",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping("/items")
    public ResponseEntity<Map<String, Object>> listItems(
            @RequestParam(name = "scopeId", required = false) @Size(max = 128) String scopeId,
            @RequestParam(name = "state", defaultValue = "ACTIVE") @Size(max = 32) String state,
            @RequestParam(name = "keyword", required = false) @Size(max = 200) String keyword,
            @RequestParam(name = "limit", defaultValue = "100") @Min(1) @Max(500) int limit) {
        var actor = access.require(TianjiAgentPermissions.MEMORY_CENTER_LIST_API).actor();
        List<MemoryCenterItemVO> items = memoryService.listCenterItems(actor, scopeId, state, keyword, limit);
        return noStore(Map.of("items", items, "total", items.size()));
    }

    @Operation(operationId = "tianji.agent.memoryCenter.update",
            summary = "Edit and correct a personal long-term memory entry")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.MEMORY_CENTER_UPDATE_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.memoryCenterUpdate",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @TianquanDataScope(menu = "tianji.page.memoryCenter",
            fallbackMenus = {"portal.page.agent", "tianji.page.runs", "tianji.page.dashboard"},
            mode = TianquanDataScope.Mode.WRITE)
    @PutMapping(path = "/items/{memoryId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<MemoryCenterItemVO> updateItem(
            @PathVariable("memoryId") @NotBlank @Size(max = 128) String memoryId,
            @RequestParam(name = "scopeId") @NotBlank @Size(max = 128) String scopeId,
            @Valid @RequestBody UpdateMemoryTextRequest request) {
        var actor = access.require(TianjiAgentPermissions.MEMORY_CENTER_UPDATE_API).actor();
        return noStore(memoryService.editOwnedItem(actor, scopeId, memoryId, request.text()));
    }

    @Operation(operationId = "tianji.agent.memoryCenter.forget",
            summary = "Forget and redact a personal long-term memory entry")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.MEMORY_CENTER_FORGET_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.memoryCenterForget",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @TianquanDataScope(menu = "tianji.page.memoryCenter",
            fallbackMenus = {"portal.page.agent", "tianji.page.runs", "tianji.page.dashboard"},
            mode = TianquanDataScope.Mode.WRITE)
    @DeleteMapping("/items/{memoryId}")
    public ResponseEntity<Void> forgetItem(
            @PathVariable("memoryId") @NotBlank @Size(max = 128) String memoryId,
            @RequestParam(name = "scopeId") @NotBlank @Size(max = 128) String scopeId) {
        var actor = access.require(TianjiAgentPermissions.MEMORY_CENTER_FORGET_API).actor();
        memoryService.forgetOwnedItem(actor, scopeId, memoryId);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @Operation(operationId = "tianji.agent.memoryCenter.undoRun",
            summary = "Undo automatic memories written by an owned Agent turn")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.MEMORY_CENTER_UNDO_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.memoryCenterUndo",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @TianquanDataScope(menu = "tianji.page.memoryCenter",
            fallbackMenus = {"portal.page.agent", "tianji.page.runs", "tianji.page.dashboard"},
            mode = TianquanDataScope.Mode.WRITE)
    @PostMapping("/runs/{runId}/undo")
    public ResponseEntity<UndoRunResultVO> undoRun(
            @PathVariable("runId") @NotBlank @Size(max = 128) String runId) {
        var actor = access.require(TianjiAgentPermissions.MEMORY_CENTER_UNDO_API).actor();
        return noStore(memoryService.undoAutoWrittenForRun(actor, runId));
    }

    @Operation(operationId = "tianji.agent.memoryCenter.profilePreference",
            summary = "Update personal cross-Agent user profile memory sharing toggle")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.MEMORY_CENTER_PROFILE_PREF_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.memoryCenterProfilePref",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @TianquanDataScope(menu = "tianji.page.memoryCenter",
            fallbackMenus = {"portal.page.agent", "tianji.page.runs", "tianji.page.dashboard"},
            mode = TianquanDataScope.Mode.WRITE)
    @PutMapping(path = "/profile-preference", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ProfilePreferenceVO> updateProfilePreference(
            @Valid @RequestBody UpdateProfilePreferenceRequest request) {
        var actor = access.require(TianjiAgentPermissions.MEMORY_CENTER_PROFILE_PREF_API).actor();
        return noStore(memoryService.updateProfilePreference(actor, Boolean.TRUE.equals(request.profileEnabled())));
    }

    @Operation(operationId = "tianji.agent.memoryCenter.accessLogs",
            summary = "List personal memory recall, write, override, and gate decision logs")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.MEMORY_CENTER_ACCESS_LOGS_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.memoryCenterAccessLogs",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping("/access-logs")
    public ResponseEntity<Map<String, Object>> listAccessLogs(
            @RequestParam(name = "scopeId", required = false) @Size(max = 128) String scopeId,
            @RequestParam(name = "runId", required = false) @Size(max = 128) String runId,
            @RequestParam(name = "action", required = false) @Size(max = 32) String action,
            @RequestParam(name = "limit", defaultValue = "50") @Min(1) @Max(200) int limit) {
        var actor = access.require(TianjiAgentPermissions.MEMORY_CENTER_ACCESS_LOGS_API).actor();
        List<MemoryAccessLogVO> items = memoryService.listOwnedAccessLogs(actor, scopeId, runId, action, limit);
        return noStore(Map.of("items", items, "total", items.size()));
    }

    @Operation(operationId = "tianji.agent.memoryCenter.auditTrail",
            summary = "List personal immutable audit records of admin content and memory inspections")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.MEMORY_CENTER_AUDIT_TRAIL_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.memoryCenterAuditTrail",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping("/audit-trail")
    public ResponseEntity<Map<String, Object>> listAuditTrail(
            @RequestParam(name = "limit", defaultValue = "50") @Min(1) @Max(200) int limit) {
        var actor = access.require(TianjiAgentPermissions.MEMORY_CENTER_AUDIT_TRAIL_API).actor();
        TianjiObservabilityAdminService adminService = observabilityAdminServices.getIfAvailable();
        if (adminService == null) {
            return noStore(Map.of("items", List.of(), "total", 0));
        }
        List<ObservabilityAccessAuditVO> rows = adminService.listOwnedAuditTrail(actor, limit);
        List<Map<String, Object>> viewItems = rows.stream().map(r -> {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("auditId", r.auditId());
            m.put("viewerSubject", r.viewerSubject());
            m.put("resourceKind", r.resourceKind());
            m.put("targetRunId", r.targetRunId());
            m.put("targetScopeId", r.targetScopeId());
            m.put("targetMemoryId", r.targetMemoryId());
            m.put("reason", r.reason());
            m.put("createdAt", r.createdAt());
            return m;
        }).toList();
        return noStore(Map.of("items", viewItems, "total", viewItems.size()));
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    public record UpdateMemoryTextRequest(
            @NotBlank @Size(min = 1, max = 2_000) String text) {
    }

    public record UpdateProfilePreferenceRequest(
            @NotNull Boolean profileEnabled) {
    }
}
