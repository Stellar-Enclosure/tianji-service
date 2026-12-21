package top.egon.cola.platform.tianji.agent.server.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiContextContentCryptoService.TurnContextContentVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiObservabilityAdminService;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiObservabilityAdminService.AgentsObservabilitySummaryVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiObservabilityAdminService.AuditedMemoryInspectionResultVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiObservabilityAdminService.DesensitizedObservedTurnVO;
import top.egon.cola.platform.tianji.agent.server.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.server.security.TianjiAgentPermissions;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import java.util.List;
import java.util.Map;

/**
 * Phase 4 admin context & memory observability and opt-in audited content inspection endpoints
 * mounted under {@code /api/tianji/v1/agent-runs/observability} (§5.4 & §6 P4).
 *
 * <p>Explicitly enforces {@code tianji.page.agentContextOverview} page access and opt-in RBAC3
 * action grants ({@code tianji:agent:context:read-content} and {@code tianji:agent:memory:audit})
 * inside {@link TianjiObservabilityAdminService} without {@code TENANT_ADMIN} bypass.
 */
@Validated
@RestController("tianjiObservabilityAdminController")
@RequestMapping(path = "/api/tianji/v1/agent-runs/observability", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(prefix = "stellar.tianji.agent.integrated-runtime", name = "enabled", havingValue = "true")
@RequiredArgsConstructor(onConstructor_ = @Autowired)
@Tag(name = "tianji-agent")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-agent",
        entityDomainName = "天机智能体运行时实体域",
        interfaceGroupCode = "tianji-agent")
public class TianjiObservabilityAdminController {

    private final TianjiObservabilityAdminService observabilityService;
    private final TianjiAgentAccess access;

    @Operation(operationId = "tianji.agent.observability.agentsSummary",
            summary = "Read desensitized per-Agent context and memory metrics within data scope")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.OBSERVABILITY_SUMMARY_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.observabilitySummary",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping("/agents-summary")
    public ResponseEntity<AgentsObservabilitySummaryVO> agentsSummary() {
        var actor = access.require(TianjiAgentPermissions.OBSERVABILITY_SUMMARY_API).actor();
        return noStore(observabilityService.getAgentsSummary(actor));
    }

    @Operation(operationId = "tianji.agent.observability.listRuns",
            summary = "List desensitized turn context manifests within data scope")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.OBSERVABILITY_RUNS_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.observabilityRuns",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping("/runs")
    public ResponseEntity<Map<String, Object>> listRuns(
            @RequestParam(name = "agentKey", required = false) @Size(max = 128) String agentKey,
            @RequestParam(name = "limit", defaultValue = "50") @Min(1) @Max(200) int limit) {
        var actor = access.require(TianjiAgentPermissions.OBSERVABILITY_RUNS_API).actor();
        List<DesensitizedObservedTurnVO> items = observabilityService.listDesensitizedRuns(actor, agentKey, limit);
        return noStore(Map.of("items", items, "total", items.size()));
    }

    @Operation(operationId = "tianji.agent.observability.inspectContent",
            summary = "Audited high-privilege inspection of redacted turn context payload")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.OBSERVABILITY_INSPECT_CONTENT_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.observabilityInspectContent",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @PostMapping(path = "/runs/{runId}/inspect-content", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<TurnContextContentVO> inspectContent(
            @PathVariable("runId") @NotBlank @Size(max = 128) String runId,
            @Valid @RequestBody AuditedInspectRequest request) {
        var actor = access.require(TianjiAgentPermissions.OBSERVABILITY_INSPECT_CONTENT_API).actor();
        return noStore(observabilityService.inspectRunContent(actor, runId, request.reason()));
    }

    @Operation(operationId = "tianji.agent.observability.inspectMemories",
            summary = "Audited high-privilege inspection of user long-term memories")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.OBSERVABILITY_INSPECT_MEMORIES_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.observabilityInspectMemories",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @PostMapping(path = "/runs/{runId}/inspect-memories", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AuditedMemoryInspectionResultVO> inspectMemories(
            @PathVariable("runId") @NotBlank @Size(max = 128) String runId,
            @Valid @RequestBody AuditedInspectMemoriesRequest request) {
        var actor = access.require(TianjiAgentPermissions.OBSERVABILITY_INSPECT_MEMORIES_API).actor();
        return noStore(observabilityService.inspectRunMemories(actor, runId, request.scopeId(), request.reason()));
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    public record AuditedInspectRequest(
            @NotBlank @Size(max = 500) String reason) {
    }

    public record AuditedInspectMemoriesRequest(
            @Size(max = 128) String scopeId,
            @NotBlank @Size(max = 500) String reason) {
    }
}
