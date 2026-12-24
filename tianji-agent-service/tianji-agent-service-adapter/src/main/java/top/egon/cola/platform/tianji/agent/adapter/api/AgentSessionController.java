package top.egon.cola.platform.tianji.agent.adapter.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.agent.application.port.AgentSessionUseCase;
import top.egon.cola.platform.tianji.agent.application.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.adapter.security.TianjiAgentPermissions;
import top.egon.cola.platform.tianji.contract.agent.AgentSessionDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentSessionListDTO;
import top.egon.cola.platform.tianji.contract.agent.CreateAgentSessionCommand;
import top.egon.cola.platform.tianji.contract.agent.DeleteAgentSessionCommand;
import top.egon.cola.platform.tianji.contract.agent.GetAgentSessionQuery;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import java.util.Objects;

@RestController
@RequestMapping(path = "/api/tianji/v1/agent-sessions", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(prefix = "stellar.tianji.agent.api", name = "enabled", havingValue = "true")
@Tag(name = "tianji-agent")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-agent",
        entityDomainName = "天机智能体运行时实体域",
        interfaceGroupCode = "tianji-agent")
@TianquanDataScope(menu = "tianji.page.runs")
public class AgentSessionController {
    private final AgentSessionUseCase sessions;
    private final TianjiAgentAccess access;

    public AgentSessionController(AgentSessionUseCase sessions, TianjiAgentAccess access) {
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.access = Objects.requireNonNull(access, "access");
    }

    @Operation(operationId = "tianji.agent.session.create", summary = "Create agent session")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.SESSION_CREATE_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.session.create",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = {TianjiAgentPermissions.START_SCOPE, TianjiAgentPermissions.READ_SCOPE})
    @RequiresPermissions(codes = {TianjiAgentPermissions.START, TianjiAgentPermissions.READ})
    @TianquanDataScope(menu = "tianji.page.runs", mode = TianquanDataScope.Mode.WRITE)
    @PutMapping
    public ResponseEntity<AgentSessionDTO> create(@RequestParam String sessionId) {
        var actor = access.require(TianjiAgentPermissions.SESSION_CREATE_API).actor();
        return noStore(sessions.create(actor, new CreateAgentSessionCommand(sessionId)));
    }

    @Operation(operationId = "tianji.agent.session.get", summary = "Get agent session detail")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.SESSION_GET_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.session.get",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping("/detail")
    public ResponseEntity<AgentSessionDTO> get(@RequestParam String sessionId) {
        var actor = access.require(TianjiAgentPermissions.SESSION_GET_API).actor();
        return noStore(sessions.get(actor, new GetAgentSessionQuery(sessionId)));
    }

    @Operation(operationId = "tianji.agent.session.list", summary = "List agent sessions")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.SESSION_LIST_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.session.list",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping
    public ResponseEntity<AgentSessionListDTO> list() {
        return noStore(sessions.list(access.require(TianjiAgentPermissions.SESSION_LIST_API).actor()));
    }

    @Operation(operationId = "tianji.agent.session.delete", summary = "Delete agent session")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.SESSION_DELETE_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.session.delete",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = {TianjiAgentPermissions.READ_SCOPE, TianjiAgentPermissions.SESSION_DELETE_SCOPE})
    @RequiresPermissions(codes = {TianjiAgentPermissions.READ, TianjiAgentPermissions.SESSION_DELETE})
    @TianquanDataScope(menu = "tianji.page.runs", mode = TianquanDataScope.Mode.WRITE)
    @DeleteMapping
    public ResponseEntity<Void> delete(@RequestParam String sessionId) {
        var actor = access.require(TianjiAgentPermissions.SESSION_DELETE_API).actor();
        sessions.delete(actor, new DeleteAgentSessionCommand(sessionId));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
