package top.egon.cola.platform.tianji.process.adapter.api;

import io.opentelemetry.api.OpenTelemetry;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.contract.orchestration.AgentResultReceipt;
import top.egon.cola.platform.tianji.process.application.port.AgentResultInboxUseCase;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;
import top.egon.cola.platform.tianji.process.application.security.TianjiProcessAccess;
import top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import java.util.Objects;

@RestController
@RequestMapping(path = "/api/tianji/v1/agent-result-inbox", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(prefix = "stellar.tianji.process", name = {"api.enabled", "agent-results.enabled"}, havingValue = "true")
@Tag(name = "tianji-process")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-process",
        entityDomainName = "天机流程与案例编排实体域",
        interfaceGroupCode = "tianji-process")
public class AgentResultInboxController {
    private final AgentResultInboxUseCase inbox;
    private final TianjiProcessAccess access;
    private final AgentResultInboxReceiveObservation observation;

    public AgentResultInboxController(AgentResultInboxUseCase inbox, TianjiProcessAccess access) {
        this(inbox, access, AgentResultInboxReceiveObservation.disabled());
    }

    @Autowired
    public AgentResultInboxController(AgentResultInboxUseCase inbox, TianjiProcessAccess access, Environment environment,
                                      ObjectProvider<OpenTelemetry> telemetry) {
        this(inbox, access, environment.getProperty(AgentResultInboxReceiveObservation.FLAG, Boolean.class, false)
                ? AgentResultInboxReceiveObservation.enabled(telemetry::getIfUnique)
                : AgentResultInboxReceiveObservation.disabled());
    }

    AgentResultInboxController(AgentResultInboxUseCase inbox, TianjiProcessAccess access,
                               AgentResultInboxReceiveObservation observation) {
        this.inbox = Objects.requireNonNull(inbox, "inbox");
        this.access = Objects.requireNonNull(access, "access");
        this.observation = Objects.requireNonNull(observation, "observation");
    }

    @Operation(operationId = "tianji.process.agentResultInbox.receive", summary = "Receive linked agent result receipt")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.INTERNAL)
    @PermissionResource(key = TianjiProcessPermissions.AGENT_RESULT_RECEIVE_API, type = ResourceType.API,
            labelPage = "tianji.process.permissions", labelKey = "api.agent.result.receive",
            allowedPrincipals = PermissionManifest.PrincipalType.SERVICE, oauthScopes = TianjiProcessPermissions.AGENT_RESULT_RECEIVE_SCOPE)
    @RequiresPermissions(codes = TianjiProcessPermissions.AGENT_RESULT_RECEIVE)
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AgentResultReceipt> receive(@RequestBody JsonNode body) {
        ProcessActor producer = access.require(TianjiProcessPermissions.AGENT_RESULT_RECEIVE_API);
        if (producer.subjectType() != ProcessActor.SubjectType.SERVICE) throw new AccessDeniedException("service identity required");
        var event = ProcessRequestBodyAdvice.decodeAgentResult(body);
        var receipt = event.v2() == null ? inbox.receive(producer, event.v1()) : inbox.receiveV2(producer, event.v2());
        observation.afterReceive();
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(receipt);
    }
}
