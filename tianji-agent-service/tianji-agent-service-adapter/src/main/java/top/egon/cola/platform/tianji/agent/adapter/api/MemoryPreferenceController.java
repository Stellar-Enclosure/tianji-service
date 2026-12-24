package top.egon.cola.platform.tianji.agent.adapter.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.agent.application.memory.MemoryPreferenceAdmission;
import top.egon.cola.platform.tianji.agent.common.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.domain.memory.MemoryOperationContext;
import top.egon.cola.platform.tianji.agent.application.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.adapter.security.TianjiAgentPermissions;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;
import top.egon.cola.platform.tianji.contract.memory.ExtractMemoryPreferencesCommand;
import top.egon.cola.platform.tianji.contract.memory.MemoryClient;
import top.egon.cola.platform.tianji.contract.memory.MemoryPreferenceExtractionResultDTO;
import top.egon.cola.platform.tianji.contract.memory.PrepareMemoryPreferencesQuery;
import top.egon.cola.platform.tianji.contract.memory.MemoryPreferencePreparationDTO;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import java.time.Instant;

@Slf4j
@Validated
@RequiredArgsConstructor(onConstructor_ = @Autowired)
@RestController("memoryPreferenceController")
@RequestMapping(path = MemoryClient.PATH, produces = MediaType.APPLICATION_JSON_VALUE, consumes = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(prefix = "stellar.tianji.agent", name = {"api.enabled", "memory.enabled", "memory.http.enabled", "memory.extraction.http.enabled"}, havingValue = "true")
@Tag(name = "tianji-agent")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-agent",
        entityDomainName = "天机智能体运行时实体域",
        interfaceGroupCode = "tianji-agent")
public class MemoryPreferenceController {
    @Qualifier("tianjiMemoryPreferenceAdmission")
    private final MemoryPreferenceAdmission admission;
    @Qualifier("tianjiAgentAccess")
    private final TianjiAgentAccess access;

    @Operation(operationId = "tianji.agent.memory.preparePreferences", summary = "Prepare memory preference extraction")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.MEMORY_PREPARE_PREFERENCES_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.memory.preparePreferences", allowedPrincipals = PermissionManifest.PrincipalType.USER,
            oauthScopes = {TianjiAgentPermissions.MEMORY_WRITE_SCOPE, "tianji:agent:read"})
    @RequiresPermissions(codes = {TianjiAgentPermissions.MEMORY_WRITE, TianjiAgentPermissions.READ})
    @PostMapping("/prepare-preferences")
    public ResponseEntity<MemoryPreferencePreparationDTO> prepare(@Valid @RequestBody PrepareMemoryPreferencesQuery request) {
        access.require(TianjiAgentPermissions.MEMORY_PREPARE_PREFERENCES_API);
        throw new AgentLedgerException(AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND, "Memory preference preparation has retired");
    }

    @Operation(operationId = "tianji.agent.memory.extractPreferences", summary = "Extract memory preferences")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.MEMORY_EXTRACT_PREFERENCES_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.memory.extractPreferences",
            allowedPrincipals = PermissionManifest.PrincipalType.USER,
            oauthScopes = {TianjiAgentPermissions.MEMORY_WRITE_SCOPE, "tianji:agent:read"})
    @RequiresPermissions(codes = {TianjiAgentPermissions.MEMORY_WRITE, TianjiAgentPermissions.READ})
    @PostMapping("/extract-preferences")
    public ResponseEntity<MemoryPreferenceExtractionResultDTO> extract(@Valid @RequestBody ExtractMemoryPreferencesCommand request) {
        var current = access.require(TianjiAgentPermissions.MEMORY_EXTRACT_PREFERENCES_API); Instant maximum = Instant.now().plusSeconds(30);
        var context = new MemoryOperationContext(current.actor(), current.expiresAt().isBefore(maximum) ? current.expiresAt() : maximum, null);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(admission.replayCommittedExtraction(context, request));
    }
}
