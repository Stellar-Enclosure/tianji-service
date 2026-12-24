package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/** The sink returns only after the local JDBC outbox has accepted the event. */
@RequiredArgsConstructor(onConstructor_ = @Autowired)
@Slf4j
public final class TianjiObservationService {
    private final ObjectMapper mapper;
    private final Consumer<ObjectNode> sink;

    TianjiObservedRun begin(TrustedAgentActor actor, String source, String agent, @Nullable String session,
                            String userInput, @Nullable String clientMessageId) {
        var current = TianquanDataScopeContext.currentActor();
        boolean scoped = current != null && current.tenantId() == actor.tenantId()
                && actor.subjectType() == TrustedAgentActor.SubjectType.USER;
        String userId = scoped && current.userId() != null ? current.userId().toString() : actor.subjectId();
        var facts = new TurnVO(Long.toString(actor.tenantId()), userId,
                scoped ? String.valueOf(TianquanDataScopeContext.currentOrgId()) : "0",
                scoped ? String.valueOf(TianquanDataScopeContext.currentDeptId()) : "0",
                source, session, UUID.randomUUID().toString(), MDC.get("traceId"));
        return new TianjiObservedRun(this, facts, UUID.randomUUID(), null, null, agent, userInput, clientMessageId);
    }

    ObjectNode event(TurnVO turn, String run, String root, @Nullable String parent,
                     String agent, long sequence, String kind, String phase, String name, String status) {
        var node = mapper.createObjectNode();
        node.put("schemaVersion", 1);
        node.put("tenantId", turn.tenantId());
        node.put("userId", turn.userId());
        node.put("orgId", turn.orgId());
        node.put("deptId", turn.deptId());
        node.put("source", turn.source());
        node.put("turnId", turn.turnId());
        node.put("eventId", UUID.randomUUID().toString());
        node.put("runId", run);
        node.put("rootRunId", root);
        if (parent != null) node.put("parentRunId", parent);
        if (turn.sessionId() != null) node.put("sessionId", turn.sessionId());
        if (turn.traceId() != null && turn.traceId().matches("[a-zA-Z0-9_-]{1,128}")) node.put("traceId", turn.traceId());
        node.put("sequence", sequence);
        node.put("occurredAt", Instant.now().toString());
        node.put("agentKey", TianjiObservationContent.prefix(agent, 128));
        node.put("kind", kind);
        node.put("phase", phase);
        node.put("name", TianjiObservationContent.prefix(name, 256));
        node.put("status", status);
        return node;
    }

    TianjiObservationContent content() {
        return new TianjiObservationContent(mapper);
    }

    void emit(ObjectNode event, Map<String, ?> body) {
        if (!body.isEmpty()) event.set("content", content().bound(body));
        sink.accept(event);
    }

    public record TurnVO(String tenantId, String userId, String orgId, String deptId, String source,
                  String sessionId, String turnId, String traceId) { }
}
