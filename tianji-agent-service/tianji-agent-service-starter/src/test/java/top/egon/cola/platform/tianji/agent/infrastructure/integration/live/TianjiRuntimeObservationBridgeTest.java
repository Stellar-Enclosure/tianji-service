package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import top.egon.cola.platform.tianji.agent.application.run.AgentRuntimeObservation;
import top.egon.cola.platform.tianji.agent.domain.AgentRunAuthorization;
import top.egon.cola.platform.tianji.agent.domain.RuntimeCallReceiptBO;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.contract.agent.AgentRunDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentRunStatusEnum;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

public class TianjiRuntimeObservationBridgeTest {
    private static final Instant NOW = Instant.parse("2026-12-20T01:00:00Z");
    private static final TrustedAgentActor ACTOR = new TrustedAgentActor(25, TrustedAgentActor.SubjectType.SERVICE,
            "workflow-engine", "a".repeat(64));
    private static final AgentRunDTO RUN = new AgentRunDTO("ledger-run", "agent-template", 3, "session-1",
            AgentRunStatusEnum.RUNNING, null, false, 1, 2, 2, NOW.plusSeconds(30), NOW, null);
    private static final AgentRunAuthorization.Request AUTH = new AgentRunAuthorization.Request(ACTOR, RUN.runId(),
            RUN.definitionKey(), RUN.definitionVersion(), "b".repeat(64), "c".repeat(64), "d".repeat(64),
            "policy", false, RUN.deadlineAt());

    @Test
    public void mapsReceiptsToOneCorrelatedRunAndBillsOnlyObservedModelTokens() {
        RecordingSink sink = new RecordingSink();
        var bridge = new TianjiRuntimeObservationBridge(new TianjiObservationService(new ObjectMapper(), sink));
        var attempt = bridge.begin(ACTOR, RUN, AUTH);
        UUID modelId = UUID.randomUUID();
        var model = attempt.call(modelId, RuntimeCallReceiptBO.Kind.MODEL, "model-ref");
        transaction().executeWithoutResult(status -> {
            model.started("e".repeat(64));
            model.finished(new AgentRuntimeObservation.OutcomeVO("SUCCEEDED", "f".repeat(64), 3L, 5L, null));
            assertThat(sink.events).hasSize(1);
        });
        UUID toolId = UUID.randomUUID();
        var tool = attempt.call(toolId, RuntimeCallReceiptBO.Kind.TOOL, "lookup");
        transaction().executeWithoutResult(status -> tool.started("a".repeat(64)));
        transaction().executeWithoutResult(status -> tool.finished(new AgentRuntimeObservation.OutcomeVO(
                "FAILED", null, null, null, "DOWNSTREAM_PERMISSION_DENIED")));
        tool.fallback("FAILED", "IGNORED_DUPLICATE");
        attempt.finish("COMPLETED", 3L, null);
        attempt.finish("COMPLETED", 3L, null);

        assertThat(sink.events).hasSize(6);
        assertThat(sink.events.stream().map(e -> e.path("kind").asText() + ":" + e.path("phase").asText()).toList())
                .containsExactly("RUN:START", "MODEL:START", "MODEL:END", "TOOL:START", "TOOL:END", "RUN:END");
        String observationRunId = sink.events.getFirst().path("runId").asText();
        assertThat(observationRunId).isNotEqualTo(RUN.runId());
        assertThat(sink.events).allSatisfy(event -> {
            assertThat(event.path("runId").asText()).isEqualTo(observationRunId);
            assertThat(event.path("rootRunId").asText()).isEqualTo(observationRunId);
            assertThat(event.path("source").asText()).isEqualTo("RUNTIME_V2");
            assertThat(event.path("tenantId").asText()).isEqualTo("25");
            assertThat(event.path("content").path("ledgerRunId").asText()).isEqualTo(RUN.runId());
        });
        assertThat(sink.events.stream().map(e -> e.path("sequence").asLong()).toList())
                .containsExactly(1L, 2L, 3L, 4L, 5L, 6L);
        var modelEnd = sink.events.get(2);
        assertThat(modelEnd.path("callId").asText()).isEqualTo(modelId.toString());
        assertThat(modelEnd.path("totalTokens").asLong()).isEqualTo(8);
        assertThat(modelEnd.path("content").path("resultSha256").asText()).isEqualTo("f".repeat(64));
        assertThat(sink.events.get(4).path("callId").asText()).isEqualTo(toolId.toString());
        assertThat(sink.events.get(4).path("errorCode").asText()).isEqualTo("DOWNSTREAM_PERMISSION_DENIED");
        assertThat(sink.events.getLast().path("content").path("result").path("status").asText()).isEqualTo("COMPLETED");
        assertThat(sink.events.toString()).doesNotContain("promptText", "arguments", "grantId", "authorization");
    }

    @Test
    public void rolledBackDispatchDoesNotInventAStartAndCancellationClosesOutstandingReceipts() {
        RecordingSink sink = new RecordingSink();
        var bridge = new TianjiRuntimeObservationBridge(new TianjiObservationService(new ObjectMapper(), sink));
        var attempt = bridge.begin(ACTOR, RUN, AUTH);
        var rejected = attempt.call(UUID.randomUUID(), RuntimeCallReceiptBO.Kind.TOOL, "lookup");
        transaction().executeWithoutResult(status -> {
            rejected.started("e".repeat(64));
            status.setRollbackOnly();
        });
        assertThat(sink.events).hasSize(1);
        rejected.fallback("REJECTED", "TIANJI_PERMISSION_DENIED");
        var model = attempt.call(UUID.randomUUID(), RuntimeCallReceiptBO.Kind.MODEL, "model-ref");
        transaction().executeWithoutResult(status -> model.started("f".repeat(64)));
        attempt.finish("CANCELLED", 3L, "CANCELLED");

        assertThat(sink.events.stream().map(e -> e.path("status").asText()).toList())
                .containsExactly("RUNNING", "RUNNING", "REJECTED", "RUNNING", "UNKNOWN", "CANCELLED");
        assertThat(sink.events.get(4).has("inputTokens")).isFalse();
        assertThat(sink.events.get(4).path("errorCode").asText()).isEqualTo("CANCELLED");
    }

    @Test
    public void cancellationWaitsForInFlightReceiptTransactionBeforeClosingTheCall() throws Exception {
        RecordingSink sink = new RecordingSink();
        var bridge = new TianjiRuntimeObservationBridge(new TianjiObservationService(new ObjectMapper(), sink));
        var attempt = bridge.begin(ACTOR, RUN, AUTH);
        var model = attempt.call(UUID.randomUUID(), RuntimeCallReceiptBO.Kind.MODEL, "model-ref");
        var receiptPrepared = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var activeReceipt = workers.submit(() -> transaction().executeWithoutResult(status -> {
                model.started("a".repeat(64));
                receiptPrepared.countDown();
                try {
                    if (!commit.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Fixture timeout");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }));
            assertThat(receiptPrepared.await(3, TimeUnit.SECONDS)).isTrue();
            var cancelling = workers.submit(() -> attempt.finish("CANCELLED", 3L, "CANCELLED"));
            assertThat(sink.events).hasSize(1);
            commit.countDown();
            activeReceipt.get(5, TimeUnit.SECONDS);
            cancelling.get(5, TimeUnit.SECONDS);
        }
        assertThat(sink.events.stream().map(e -> e.path("status").asText()).toList())
                .containsExactly("RUNNING", "RUNNING", "UNKNOWN", "CANCELLED");
        assertThat(sink.events.get(1).path("callId").asText()).isEqualTo(sink.events.get(2).path("callId").asText());
    }

    @Test
    public void configurationIsDisabledByDefault() {
        var runner = new ApplicationContextRunner().withUserConfiguration(TianjiRuntimeObservationConfiguration.class);
        runner.run(context -> assertThat(context).doesNotHaveBean(AgentRuntimeObservation.class));
        runner.withPropertyValues("stellar.tianji.agent.integrated-runtime.enabled=true",
                        "stellar.tianji.agent.integrated-runtime.observations-enabled=true")
                .withBean(TianjiObservationService.class, () -> new TianjiObservationService(new ObjectMapper(), ignored -> {}))
                .run(context -> assertThat(context).hasSingleBean(AgentRuntimeObservation.class));
    }

    private static TransactionTemplate transaction() {
        return new TransactionTemplate(new FixtureTransactionManager());
    }

    private static final class RecordingSink implements Consumer<ObjectNode> {
        private final List<ObjectNode> events = new CopyOnWriteArrayList<>();

        @Override
        public void accept(ObjectNode event) {
            if (!TransactionSynchronizationManager.isActualTransactionActive()) {
                events.add(event);
                return;
            }
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { events.add(event); }
            });
        }
    }

    private static final class FixtureTransactionManager extends AbstractPlatformTransactionManager {
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) { }
        @Override protected void doCommit(DefaultTransactionStatus status) { }
        @Override protected void doRollback(DefaultTransactionStatus status) { }
    }
}
