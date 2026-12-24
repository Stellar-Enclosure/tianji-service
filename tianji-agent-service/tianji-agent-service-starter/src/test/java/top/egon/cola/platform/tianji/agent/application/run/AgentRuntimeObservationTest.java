package top.egon.cola.platform.tianji.agent.application.run;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import top.egon.cola.component.agentflow.api.execution.AgentExecutionContextVO;
import top.egon.cola.component.agentflow.api.execution.AgentExecutionHandle;
import top.egon.cola.component.agentflow.api.execution.AgentExecutionResult;
import top.egon.cola.component.agentflow.api.execution.AgentExecutor;
import top.egon.cola.component.common.trace.TraceContext;
import top.egon.cola.platform.tianji.agent.application.context.TianjiHostContextConverter;
import top.egon.cola.platform.tianji.agent.application.tool.AgentRuntimeToolExecutionService;
import top.egon.cola.platform.tianji.agent.domain.AgentRunAuthorization;
import top.egon.cola.platform.tianji.agent.domain.AgentRunLease;
import top.egon.cola.platform.tianji.agent.domain.ClaimedAgentRun;
import top.egon.cola.platform.tianji.agent.domain.LeaseHeartbeat;
import top.egon.cola.platform.tianji.agent.domain.RuntimeCallReceiptBO;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentLedgerService;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentRuntimeCallReceiptStore;
import top.egon.cola.platform.tianji.contract.agent.AgentRunDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentRunStatusEnum;
import top.egon.cola.platform.tianji.contract.agent.GetAgentRunQuery;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AgentRuntimeTemplateCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AgentRuntimeTemplateCommand.TemplateDependencyRefVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.LinkedAgentRuntimeCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.ProcessSchemaVO;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class AgentRuntimeObservationTest {

    private static final Instant NOW = Instant.parse("2026-12-20T01:00:00Z");
    private static final Instant DEADLINE = NOW.plusSeconds(30);
    private static final TrustedAgentActor ACTOR = new TrustedAgentActor(24, TrustedAgentActor.SubjectType.SERVICE,
            "process", "c".repeat(64));
    private static final GetAgentRunQuery QUERY = new GetAgentRunQuery("runtime-run");
    private static final AgentRunLease LEASE = new AgentRunLease(QUERY.runId(), "worker", 1, DEADLINE);

    @Test
    public void publishesModelReceiptEventsInsideTheirTransactionsAndToolEventsOutsideDispatch() {
        Fixture fixture = new Fixture();
        AgentExecutionHandle handle = mock(AgentExecutionHandle.class);
        when(handle.completion()).thenReturn(CompletableFuture.completedFuture(completed()));
        when(fixture.executor.execute(any(), any())).thenAnswer(invocation -> {
            AgentExecutionContextVO context = invocation.getArgument(1);
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            var model = context.modelCallLifecycle().begin(new AgentExecutionContextVO.ModelCallRequestVO(
                    QUERY.runId(), context.scope(), "model", "a".repeat(64), DEADLINE));
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            model.finish(new AgentExecutionContextVO.ModelCallOutcomeVO("b".repeat(64), 12, 4, null));
            var request = new AgentExecutionContextVO.ToolCallRequestVO(
                    QUERY.runId(), context.scope(), new AgentExecutionContextVO.ToolReferenceVO("lookup", 1, "d".repeat(64)),
                    Map.of(), false, DEADLINE);
            assertThat(context.toolCallHandler().call(request, mock(AgentExecutionContextVO.ToolCallBoundary.class))).isEmpty();
            return handle;
        });
        when(fixture.tools.execute(any(), any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat((AgentRuntimeObservation.Call) invocation.getArgument(6)).isSameAs(fixture.toolCall);
            assertThat((UUID) invocation.getArgument(5)).isEqualTo(fixture.toolObservationId);
            return Map.of();
        });
        try (var ignored = mockStatic(TianjiSiExecutionBundleService.class)) {
            assertThat(fixture.runtime.executeQueued(ACTOR, QUERY).status()).isEqualTo(AgentRunStatusEnum.COMPLETED);
        }
        assertThat(fixture.events).containsExactly("RUN_START", "MODEL_START_TX", "MODEL_END_TX",
                "TOOL_FALLBACK_SUCCEEDED", "RUN_END_COMPLETED");
        assertThat(fixture.terminalReceipt.getInputTokens()).isEqualTo(12);
        assertThat(fixture.terminalReceipt.getOutputTokens()).isEqualTo(4);
        assertThat(fixture.terminalReceipt.getResultSha256()).isEqualTo("b".repeat(64));
        verify(fixture.ledger).finish(eq(ACTOR), eq(LEASE), eq(2L), any());
    }

    @Test
    public void cancellationClosesRuntimeAttemptWithoutInventingAModelOutcome() {
        Fixture fixture = new Fixture();
        when(fixture.ledger.heartbeat(eq(ACTOR), eq(LEASE), any())).thenReturn(LeaseHeartbeat.CANCEL_REQUESTED);
        AgentExecutionHandle handle = mock(AgentExecutionHandle.class);
        when(handle.completion()).thenReturn(new CompletableFuture<AgentExecutionResult>());
        when(fixture.executor.execute(any(), any())).thenAnswer(invocation -> {
            AgentExecutionContextVO context = invocation.getArgument(1);
            context.modelCallLifecycle().begin(new AgentExecutionContextVO.ModelCallRequestVO(
                    QUERY.runId(), context.scope(), "model", "a".repeat(64), DEADLINE));
            fixture.heartbeat.run();
            assertThat(context.cancellation().toCompletableFuture()).isCompleted();
            return handle;
        });
        when(fixture.ledger.get(ACTOR, QUERY)).thenReturn(fixture.run(AgentRunStatusEnum.CANCELLED, 3));
        try (var ignored = mockStatic(TianjiSiExecutionBundleService.class)) {
            assertThat(fixture.runtime.executeQueued(ACTOR, QUERY).status()).isEqualTo(AgentRunStatusEnum.CANCELLED);
        }
        assertThat(fixture.events).containsExactly("RUN_START", "MODEL_START_TX", "RUN_END_CANCELLED");
        verify(fixture.receipts, never()).finish(any(), any(), anyLong(), any(), anyLong(), any(), any(), any());
    }

    private static AgentExecutionResult completed() {
        return new AgentExecutionResult(QUERY.runId(), AgentExecutionResult.StatusEnum.COMPLETED, Map.of(),
                null, AgentExecutionResult.SideEffectOutcomeEnum.NONE, NOW);
    }

    private static final class Fixture {
        private final AgentLedgerService ledger = mock(AgentLedgerService.class);
        private final AgentExecutor executor = mock(AgentExecutor.class);
        private final AgentRuntimeToolExecutionService tools = mock(AgentRuntimeToolExecutionService.class);
        private final AgentRuntimeCallReceiptStore receipts = mock(AgentRuntimeCallReceiptStore.class);
        private final List<String> events = new ArrayList<>();
        private final AgentRuntimeObservation.Call modelCall = mock(AgentRuntimeObservation.Call.class);
        private final AgentRuntimeObservation.Call toolCall = mock(AgentRuntimeObservation.Call.class);
        private final AgentRuntimeObservation.Attempt attempt = mock(AgentRuntimeObservation.Attempt.class);
        private final AgentRuntimeExecutionService runtime;
        private RuntimeCallReceiptBO terminalReceipt;
        private UUID toolObservationId;
        private Runnable heartbeat;

        Fixture() {
            var auth = new AgentRunAuthorization.Request(ACTOR, QUERY.runId(), "review", 1,
                    "a".repeat(64), "b".repeat(64), "c".repeat(64), "d".repeat(64), false, DEADLINE);
            var authorization = mock(AgentRunAuthorization.class);
            when(authorization.authorize(any(), any())).thenReturn(AgentRunAuthorization.Decision.ALLOW);
            var limits = new AgentRuntimeTemplateCommand.TechnicalLimitsVO(Duration.ofSeconds(30), Duration.ofSeconds(2),
                    Duration.ofSeconds(2), 2, 1, 1, 8192, 1024);
            var schema = ProcessSchemaVO.fromWire(Map.of("type", "object", "properties", Map.of(),
                    "required", List.of(), "additionalProperties", false));
            var configuration = new AgentRuntimeTemplateCommand.TemplateConfigurationVO(
                    new TemplateDependencyRefVO("instruction", 1, "d".repeat(64)), "model",
                    List.of(new TemplateDependencyRefVO("lookup", 1, "d".repeat(64))), null);
            var template = new AgentRuntimeTemplateCommand("review", 1,
                    AgentRuntimeTemplateCommand.RuntimeProfileEnum.RUNTIME_V2, "registered-executor",
                    schema, schema, schema, configuration, limits);
            var command = new LinkedAgentRuntimeCommand().setInput(Map.of()).setParameters(Map.of()).setLimits(limits)
                    .setNodeExecutionRef("node").setAttemptDeadlineAt(DEADLINE).setTemplateSha256(auth.definitionSha256());
            var running = run(AgentRunStatusEnum.RUNNING, 2);
            var bundle = mock(TianjiSiExecutionBundleService.FrozenSiBundleVO.class);
            when(ledger.runtimeExecutionMaterial(ACTOR, QUERY)).thenReturn(
                    new AgentLedgerService.RuntimeExecutionMaterialVO(run(AgentRunStatusEnum.QUEUED, 1), template, command,
                            auth.snapshotSha256(), auth, bundle),
                    new AgentLedgerService.RuntimeExecutionMaterialVO(running, template, command,
                            auth.snapshotSha256(), auth, bundle));
            when(ledger.claimRuntimeV2(eq(ACTOR), eq(QUERY), eq(1L), anyString(), any())).thenReturn(new ClaimedAgentRun(running, LEASE));
            when(ledger.databaseNow()).thenReturn(NOW);
            when(ledger.get(ACTOR, QUERY)).thenReturn(running);
            when(ledger.renewRuntimeLease(eq(ACTOR), eq(LEASE), any())).thenReturn(LEASE);
            when(ledger.finish(eq(ACTOR), eq(LEASE), eq(2L), any())).thenReturn(run(AgentRunStatusEnum.COMPLETED, 3));

            var converter = mock(TianjiHostContextConverter.class);
            when(converter.toTarget(any())).thenAnswer(invocation -> {
                top.egon.cola.platform.tianji.agent.application.context.TianjiHostContextBO context = invocation.getArgument(0);
                return new AgentExecutionContextVO(context.getVerifiedScope(), context.getDeadline(), context.getCancellation(),
                        context.getContextSource(), context.getSessionStore(), context.getCallPermitProvider(),
                        context.getModelCallLifecycle(), context.getToolCallHandler());
            });
            var control = mock(ScheduledThreadPoolExecutor.class);
            when(control.scheduleWithFixedDelay(any(Runnable.class), eq(1L), eq(1L), eq(TimeUnit.SECONDS)))
                    .thenAnswer(invocation -> {
                        heartbeat = invocation.getArgument(0);
                        return mock(ScheduledFuture.class);
                    });
            when(receipts.prepare(any(), any(), anyLong(), any(), any())).thenAnswer(invocation -> {
                RuntimeCallReceiptBO receipt = invocation.getArgument(3);
                terminalReceipt = receipt.setRevision(1);
                return terminalReceipt;
            });
            when(receipts.markDispatched(any(), any(), anyLong(), any(), anyLong(), any(), any())).thenAnswer(invocation ->
                    terminalReceipt.setRevision(2).setState(RuntimeCallReceiptBO.State.DISPATCHED));
            when(receipts.finish(any(), any(), anyLong(), any(), anyLong(), any(), any(), any())).thenAnswer(invocation -> {
                RuntimeCallReceiptBO.OutcomeVO outcome = invocation.getArgument(6);
                return terminalReceipt.setRevision(3).setState(outcome.state()).setResultSha256(outcome.resultSha256())
                        .setInputTokens(outcome.inputTokens()).setOutputTokens(outcome.outputTokens());
            });

            AgentRuntimeObservation observation = (actor, run, verified) -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(TraceContext.capture().traceId()).isNotBlank();
                events.add("RUN_START");
                return attempt;
            };
            when(attempt.call(any(), eq(RuntimeCallReceiptBO.Kind.MODEL), eq("model"))).thenReturn(modelCall);
            when(attempt.call(any(), eq(RuntimeCallReceiptBO.Kind.TOOL), eq("lookup"))).thenAnswer(invocation -> {
                toolObservationId = invocation.getArgument(0);
                return toolCall;
            });
            doAnswer(invocation -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                events.add("MODEL_START_TX");
                return null;
            }).when(modelCall).started(any(RuntimeCallReceiptBO.class));
            doAnswer(invocation -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                events.add("MODEL_END_TX");
                return null;
            }).when(modelCall).finished(any(RuntimeCallReceiptBO.class));
            doAnswer(invocation -> {
                events.add("TOOL_FALLBACK_" + invocation.getArgument(0));
                return null;
            }).when(toolCall).fallback(anyString(), nullable(String.class));
            doAnswer(invocation -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                events.add("RUN_END_" + invocation.getArgument(0));
                return null;
            }).when(attempt).finish(anyString(), nullable(Long.class), nullable(String.class));

            runtime = new AgentRuntimeExecutionService(ledger, authorization, executor, converter, control, receipts,
                    new TransactionTemplate(new FixtureTransactionManager()), tools, null, observation);
        }

        AgentRunDTO run(AgentRunStatusEnum status, long revision) {
            return new AgentRunDTO(QUERY.runId(), "review", 1, "session", status, null,
                    status == AgentRunStatusEnum.CANCELLED, 1, revision, revision, DEADLINE, NOW, null);
        }
    }

    private static final class FixtureTransactionManager extends AbstractPlatformTransactionManager {
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) { }
        @Override protected void doCommit(DefaultTransactionStatus status) { }
        @Override protected void doRollback(DefaultTransactionStatus status) { }
    }
}
