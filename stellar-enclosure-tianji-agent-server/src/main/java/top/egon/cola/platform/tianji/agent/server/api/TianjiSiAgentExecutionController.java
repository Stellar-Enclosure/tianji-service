package top.egon.cola.platform.tianji.agent.server.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentFlowExecutionService;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentFlowExecutionService.ExecuteSiAgentCommand;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentFlowExecutionService.SiAgentExecutionResultVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianshuSiCatalogHttpClient.SiAgentSummaryVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.YaoguangKnowledgeHttpClient.YaoguangKnowledgeBaseVO;
import top.egon.cola.platform.tianji.agent.server.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.server.security.TianjiAgentPermissions;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Exposes Tianshu SI Agent catalog, accessible Yaoguang knowledge bases, and interactive /
 * Flowable-bridged Agent execution powered by {@code agent-flow-starter}.
 */
@RestController
@RequestMapping(path = "/api/tianji/v1/agent-runs", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(prefix = "stellar.tianji.agent.integrated-runtime", name = "enabled", havingValue = "true")
@Tag(name = "tianji-agent")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-agent",
        entityDomainName = "天机智能体运行时实体域",
        interfaceGroupCode = "tianji-agent")
@TianquanDataScope(menu = "tianji.page.runs")
public class TianjiSiAgentExecutionController {

    private final TianjiSiAgentFlowExecutionService executionService;
    private final TianjiAgentAccess access;

    public TianjiSiAgentExecutionController(
            TianjiSiAgentFlowExecutionService executionService,
            TianjiAgentAccess access) {
        this.executionService = Objects.requireNonNull(executionService, "executionService");
        this.access = Objects.requireNonNull(access, "access");
    }

    @Operation(operationId = "tianji.agent.catalog.siAgents", summary = "List published Tianshu SI Agents")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.SI_CATALOG_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.siCatalog",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @TianquanDataScope(menu = "tianji.page.runs", fallbackMenus = {"tianji.page.dashboard", "portal.page.agent"})
    @GetMapping("/catalog/si-agents")
    public ResponseEntity<Map<String, Object>> listSiAgents() {
        var actor = access.require(TianjiAgentPermissions.SI_CATALOG_API).actor();
        List<SiAgentSummaryVO> items = executionService.listPublishedAgents(actor.tenantId());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(Map.of("items", items, "total", items.size()));
    }

    @Operation(operationId = "tianji.agent.catalog.knowledgeBases", summary = "List accessible Yaoguang knowledge bases")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.KNOWLEDGE_BASES_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.knowledgeBases",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @TianquanDataScope(menu = "tianji.page.runs", fallbackMenus = {"tianji.page.dashboard", "portal.page.agent"})
    @GetMapping("/catalog/knowledge-bases")
    public ResponseEntity<Map<String, Object>> listKnowledgeBases() {
        var actor = access.require(TianjiAgentPermissions.KNOWLEDGE_BASES_API).actor();
        List<YaoguangKnowledgeBaseVO> items = executionService.listKnowledgeBases(actor.tenantId());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(Map.of("items", items, "total", items.size()));
    }

    @Operation(operationId = "tianji.agent.run.executeSi", summary = "Execute a published Tianshu SI Agent via Agent Flow")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.SI_EXECUTE_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.siExecute",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.START_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.START)
    @TianquanDataScope(menu = "tianji.page.runs", mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(path = "/execute-si", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<SiAgentExecutionResultVO> executeSi(@RequestBody ExecuteSiAgentCommand command) {
        var actor = access.require(TianjiAgentPermissions.SI_EXECUTE_API).actor();
        SiAgentExecutionResultVO result = executionService.execute(actor, command);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(result);
    }
}
