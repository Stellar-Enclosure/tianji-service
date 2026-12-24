package top.egon.cola.platform.tianji.agent.adapter.api;


import top.egon.cola.platform.tianji.agent.application.stream.AgentRunEventStream;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.agent.application.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.adapter.security.TianjiAgentPermissions;
import top.egon.cola.platform.tianji.contract.agent.AgentEventsQuery;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import java.util.Objects;
import java.io.IOException;

@RestController
@RequestMapping("/api/tianji/v1/agent-runs")
@ConditionalOnProperty(prefix = "stellar.tianji.agent.api", name = "enabled", havingValue = "true")
@Tag(name = "tianji-agent")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-agent",
        entityDomainName = "天机智能体运行时实体域",
        interfaceGroupCode = "tianji-agent")
@TianquanDataScope(menu = "tianji.page.runs")
public class AgentRunSseController {
    private final TianjiAgentAccess access;
    private final AgentRunEventStream streams;

    public AgentRunSseController(TianjiAgentAccess access, AgentRunEventStream streams) {
        this.access = Objects.requireNonNull(access, "access");
        this.streams = Objects.requireNonNull(streams, "streams");
    }

    @Operation(operationId = "tianji.agent.run.eventsSse", summary = "Stream agent run SSE events")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.EVENTS_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.events",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping(path = "/{runId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public void events(@PathVariable String runId,
            @RequestParam(defaultValue = "0") long afterSequence, @RequestParam(defaultValue = "100") int limit,
            @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId,
            HttpServletResponse response) throws IOException {
        TianjiAgentAccess.Authorized actor = access.require(TianjiAgentPermissions.EVENTS_API);
        long cursor = lastEventId == null || lastEventId.isBlank() ? afterSequence : Long.parseLong(lastEventId);
        streams.stream(actor, new AgentEventsQuery(runId, cursor, limit), response);
    }
}
