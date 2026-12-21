package top.egon.cola.platform.tianji.agent.server.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.agent.domain.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentLedgerService;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextService;
import top.egon.cola.platform.tianji.agent.server.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.server.security.TianjiAgentPermissions;
import top.egon.cola.platform.tianji.agent.server.security.TianjiExecutionGrantIssuer;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;
import top.egon.cola.platform.tianji.contract.agent.AgentExecutionResult;
import top.egon.cola.platform.tianji.contract.agent.AgentRunDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentRunPageDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentRunStatusEnum;
import top.egon.cola.platform.tianji.contract.agent.CancelAgentRunCommand;
import top.egon.cola.platform.tianji.contract.agent.CancelAgentRunResult;
import top.egon.cola.platform.tianji.contract.agent.GetAgentRunQuery;
import top.egon.cola.platform.tianji.contract.agent.ListAgentRunsByCorrelationQuery;
import top.egon.cola.platform.tianji.contract.agent.ListAgentRunsQuery;
import top.egon.cola.platform.tianji.contract.agent.StartAgentRunCommand;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import java.util.Objects;
import java.util.Set;

@RestController
@RequestMapping(path = "/api/tianji/v1/agent-runs", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(prefix = "stellar.tianji.agent.api", name = "enabled", havingValue = "true")
@Tag(name = "tianji-agent")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-agent",
        entityDomainName = "天机智能体运行时实体域",
        interfaceGroupCode = "tianji-agent")
@TianquanDataScope(menu = "tianji.page.runs")
public class AgentRunController {
    private static final Set<String> CORRELATION_FILTER = Set.of("correlationId", "fromInclusive", "toExclusive");
    private static final Set<String> CORRELATION_PARAMETERS = Set.of("correlationId", "fromInclusive", "toExclusive", "cursor");

    private final AgentLedgerService ledger;
    private final TianjiAgentAccess access;
    private final TianjiExecutionGrantIssuer executionGrants;
    private final ObjectProvider<TianjiTurnContextService> turnContextServices;
    private final boolean legacyDirectStartEnabled;

    public AgentRunController(AgentLedgerService ledger, TianjiAgentAccess access) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.access = Objects.requireNonNull(access, "access");
        this.executionGrants = null;
        this.turnContextServices = null;
        this.legacyDirectStartEnabled = true;
    }

    public AgentRunController(AgentLedgerService ledger, TianjiAgentAccess access,
                              ObjectProvider<TianjiExecutionGrantIssuer> executionGrants,
                              org.springframework.core.env.Environment environment) {
        this(ledger, access, executionGrants, null, environment);
    }

    @Autowired
    public AgentRunController(AgentLedgerService ledger, TianjiAgentAccess access,
                              ObjectProvider<TianjiExecutionGrantIssuer> executionGrants,
                              ObjectProvider<TianjiTurnContextService> turnContextServices,
                              org.springframework.core.env.Environment environment) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.access = Objects.requireNonNull(access, "access");
        this.turnContextServices = turnContextServices;
        this.legacyDirectStartEnabled = environment.getProperty(
                "stellar.tianji.agent.legacy.direct-start.enabled", Boolean.class, true);
        boolean enabled = environment.getProperty("stellar.tianji.agent.execution-grants.enabled", Boolean.class, false);
        this.executionGrants = enabled ? executionGrants.getIfAvailable() : null;
        if (enabled && this.executionGrants == null) throw new IllegalStateException("TIANJI_EXECUTION_GRANT_ISSUER_REQUIRED");
    }

    @Operation(operationId = "tianji.agent.run.start", summary = "Start agent run")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.START_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.start",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.START_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.START)
    @TianquanDataScope(menu = "tianji.page.runs", mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AgentRunDTO> start(@RequestBody @Valid StartAgentRunCommand command) {
        var authorized = access.require(TianjiAgentPermissions.START_API);
        if (command.sessionId() != null) throw new IllegalArgumentException("session-backed runs use the session start endpoint");
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(start(authorized, command));
    }

    @Operation(operationId = "tianji.agent.run.startWithSession", summary = "Start session-backed agent run")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.SESSION_START_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.startSession",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = {TianjiAgentPermissions.START_SCOPE, TianjiAgentPermissions.READ_SCOPE})
    @RequiresPermissions(codes = {TianjiAgentPermissions.START, TianjiAgentPermissions.READ})
    @TianquanDataScope(menu = "tianji.page.runs", mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(path = "/with-session", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AgentRunDTO> startWithSession(@RequestBody @Valid StartAgentRunCommand command) {
        var authorized = access.require(TianjiAgentPermissions.SESSION_START_API);
        if (command.sessionId() == null) throw new IllegalArgumentException("session identifier is required");
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(start(authorized, command));
    }

    @Operation(operationId = "tianji.agent.run.list", summary = "List agent runs")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.LIST_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.list",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @TianquanDataScope(menu = "tianji.page.runs", fallbackMenus = {"tianji.page.dashboard"})
    @GetMapping
    public ResponseEntity<AgentRunPageDTO> list(@RequestParam(required = false) String cursor,
                                                @RequestParam(defaultValue = "50") int limit,
                                                @RequestParam MultiValueMap<String, String> parameters) {
        var actor = access.require(TianjiAgentPermissions.LIST_API).actor();
        if (CORRELATION_FILTER.stream().noneMatch(parameters::containsKey)) {
            return noStore(ledger.list(actor, new ListAgentRunsQuery(cursor, limit)));
        }
        if (!CORRELATION_PARAMETERS.containsAll(parameters.keySet())
                || parameters.values().stream().anyMatch(values -> values.size() != 1)) {
            throw new IllegalArgumentException("Agent correlation query is invalid");
        }
        var query = new ListAgentRunsByCorrelationQuery(parameters.getFirst("correlationId"),
                ListAgentRunsByCorrelationQuery.parseUtc(parameters.getFirst("fromInclusive")),
                ListAgentRunsByCorrelationQuery.parseUtc(parameters.getFirst("toExclusive")),
                parameters.getFirst("cursor"));
        return noStore(ledger.listByCorrelation(actor, query));
    }

    @Operation(operationId = "tianji.agent.run.get", summary = "Get agent run status")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.GET_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.get",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @TianquanDataScope(menu = "tianji.page.runs", fallbackMenus = {"tianji.page.dashboard"})
    @GetMapping("/{runId}")
    public ResponseEntity<AgentRunDTO> get(@PathVariable String runId) {
        var actor = access.require(TianjiAgentPermissions.GET_API).actor();
        try {
            return noStore(ledger.get(actor, new GetAgentRunQuery(runId)));
        } catch (AgentLedgerException ledgerNotFound) {
            if (ledgerNotFound.code() == AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND
                    && turnContextServices != null) {
                TianjiTurnContextService ctxService = turnContextServices.getIfAvailable();
                if (ctxService != null) {
                    var manifest = ctxService.getOwnedManifest(actor, runId);
                    return noStore(new AgentRunDTO(
                            manifest.runId(),
                            manifest.agentKey(),
                            Math.max(1L, manifest.agentVersion()),
                            manifest.chatId(),
                            AgentRunStatusEnum.COMPLETED,
                            null,
                            false,
                            1,
                            1L,
                            0L,
                            null,
                            manifest.createdAt(),
                            manifest.createdAt()));
                }
            }
            throw ledgerNotFound;
        }
    }

    @Operation(operationId = "tianji.agent.run.result", summary = "Get agent run execution result")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.RESULT_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.result",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @TianquanDataScope(menu = "tianji.page.runs", fallbackMenus = {"tianji.page.dashboard"})
    @GetMapping("/{runId}/result")
    public ResponseEntity<AgentExecutionResult> result(@PathVariable String runId) {
        var actor = access.require(TianjiAgentPermissions.RESULT_API).actor();
        AgentExecutionResult result = ledger.getResult(actor, new GetAgentRunQuery(runId))
                .orElseThrow(() -> new AgentLedgerException(AgentErrorCodeEnum.TIANJI_RESULT_NOT_READY,
                        "Agent result is not available"));
        return noStore(result);
    }

    @Operation(operationId = "tianji.agent.run.cancel", summary = "Cancel agent run")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.CANCEL_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.cancel",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.CANCEL_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.CANCEL)
    @TianquanDataScope(menu = "tianji.page.runs", mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(path = "/{runId}/cancel", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CancelAgentRunResult> cancel(@PathVariable String runId,
                                                       @RequestBody CancelAgentRunCommand command) {
        var actor = access.require(TianjiAgentPermissions.CANCEL_API).actor();
        if (!runId.equals(command.runId())) throw new IllegalArgumentException("run id mismatch");
        return noStore(ledger.cancel(actor, command));
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private AgentRunDTO start(TianjiAgentAccess.Authorized authorized, StartAgentRunCommand command) {
        if (!legacyDirectStartEnabled) {
            return ledger.replayCommittedDirectStart(authorized.actor(), command);
        }
        AgentRunDTO run = ledger.start(authorized.actor(), command);
        return executionGrants == null ? run : executionGrants.ensure(authorized, run);
    }
}
