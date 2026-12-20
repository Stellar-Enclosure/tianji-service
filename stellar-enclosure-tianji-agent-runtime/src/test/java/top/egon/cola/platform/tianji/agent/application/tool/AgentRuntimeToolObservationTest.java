package top.egon.cola.platform.tianji.agent.application.tool;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import top.egon.cola.component.agentflow.api.context.ContextScopeVO;
import top.egon.cola.component.agentflow.api.execution.AgentExecutionContextVO;
import top.egon.cola.platform.tianji.agent.application.run.AgentRuntimeObservation;
import top.egon.cola.platform.tianji.agent.domain.AgentRunAuthorization;
import top.egon.cola.platform.tianji.agent.domain.AgentRunLease;
import top.egon.cola.platform.tianji.agent.domain.RuntimeCallReceiptBO;
import top.egon.cola.platform.tianji.agent.domain.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.domain.tool.ToolDescriptor;
import top.egon.cola.platform.tianji.agent.domain.tool.ToolExecutionAuthorization;
import top.egon.cola.platform.tianji.agent.domain.tool.ToolExecutionGrant;
import top.egon.cola.platform.tianji.agent.domain.tool.ToolPolicy;
import top.egon.cola.platform.tianji.agent.domain.tool.ToolSchema;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentLedgerService;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentRuntimeCallReceiptStore;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.ToolCapabilityStore;
import top.egon.cola.platform.tianji.contract.agent.AgentRunDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentRunStatusEnum;
import top.egon.cola.platform.tianji.contract.agent.GetAgentRunQuery;
import top.egon.cola.platform.tianji.contract.orchestration.DecisionClient;
import top.egon.cola.platform.tianji.contract.orchestration.automation.LinkedAgentRuntimeCommand;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentRuntimeToolObservationTest {

    @Test
    void realReadToolServiceEnqueuesStartAndEndWithMatchingReceiptAndKeepsTransportOutsideTransaction() {
        Instant now = Instant.parse("2026-12-20T01:00:00Z");
        Instant deadline = now.plusSeconds(30);
        var actor = new TrustedAgentActor(24, TrustedAgentActor.SubjectType.USER, "24", "c".repeat(64));
        var executor = new TrustedAgentActor(24, TrustedAgentActor.SubjectType.SERVICE, "decision-engine", "d".repeat(64));
        var authorization = new AgentRunAuthorization.Request(actor, "run", "review", 1,
                "a".repeat(64), "b".repeat(64), "c".repeat(64), "d".repeat(64), false, deadline);
        var run = new AgentRunDTO("run", "review", 1, "session", AgentRunStatusEnum.RUNNING,
                null, false, 1, 2, 2, deadline, now, null);
        var lease = new AgentRunLease("run", "worker", 1, deadline);
        var descriptor = new ToolDescriptor("lookup", 1, "lookup", "Read-only lookup",
                new ToolSchema(Map.of(), Set.of()),
                new ToolSchema(Map.of("value", ToolSchema.ValueType.STRING), Set.of("value")),
                new ToolPolicy(ToolPolicy.Risk.READ_ONLY, "lookup-action", DecisionClient.EXECUTE_RESOURCE_KEY,
                        "e".repeat(64), null));
        var material = new AgentLedgerService.RuntimeExecutionMaterialVO(run, null, new LinkedAgentRuntimeCommand(),
                authorization.snapshotSha256(), authorization, null);
        var ledger = mock(AgentLedgerService.class);
        var scope = mock(AgentLedgerService.ToolRunEvidenceVO.class);
        when(scope.authorization()).thenReturn(authorization);
        when(scope.run()).thenReturn(run);
        when(scope.activeLease()).thenReturn(lease);
        when(scope.toolRefs()).thenReturn(List.of(descriptor.reference()));
        when(scope.maxToolCalls()).thenReturn(1);
        when(ledger.toolRunEvidence(actor, new GetAgentRunQuery("run"))).thenReturn(scope);
        when(ledger.databaseNow()).thenReturn(now);

        var binding = mock(ToolExecutionGrant.BindingVO.class);
        when(binding.run()).thenReturn(authorization);
        when(binding.tool()).thenReturn(descriptor.reference());
        when(binding.backendBindingSha256()).thenReturn(descriptor.policy().bindingSha256());
        when(binding.capabilityId()).thenReturn(UUID.randomUUID().toString());
        when(binding.bindingSha256()).thenReturn("f".repeat(64));
        var reservation = new ToolExecutionGrant.ReservationVO(binding, 1);
        var evidence = mock(ToolExecutionGrant.EvidenceVO.class);
        when(evidence.reservation()).thenReturn(reservation);
        when(evidence.grantId()).thenReturn("9" + "1".repeat(62));
        when(evidence.expiresAt()).thenReturn(deadline);
        var capabilities = mock(ToolCapabilityStore.class);
        when(capabilities.current(binding, descriptor)).thenReturn(Optional.of(evidence));

        var authority = mock(ToolExecutionAuthorization.class);
        when(authority.check(any(), eq(ToolExecutionAuthorization.Boundary.DISPATCH))).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            ToolExecutionAuthorization.Request expected = invocation.getArgument(0);
            var audit = mock(ToolExecutionAuthorization.AuditVO.class);
            when(audit.grantId()).thenReturn("9" + "1".repeat(62));
            when(audit.expiresAt()).thenReturn(deadline);
            var check = mock(ToolExecutionAuthorization.CheckResult.class);
            when(check.request()).thenReturn(expected);
            when(check.boundary()).thenReturn(ToolExecutionAuthorization.Boundary.DISPATCH);
            when(check.decision()).thenReturn(ToolExecutionAuthorization.Decision.ALLOW);
            when(check.audit()).thenReturn(audit);
            return check;
        });

        UUID callId = UUID.randomUUID();
        List<String> order = new ArrayList<>();
        var receipts = mock(AgentRuntimeCallReceiptStore.class);
        var stored = new AtomicReference<RuntimeCallReceiptBO>();
        when(receipts.prepare(any(), any(), anyLong(), any(), any())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            RuntimeCallReceiptBO receipt = invocation.getArgument(3);
            stored.set(receipt.setRevision(1).setState(RuntimeCallReceiptBO.State.PREPARED));
            assertThat(receipt.getCallId()).isEqualTo(callId);
            return receipt;
        });
        when(receipts.markDispatched(any(), any(), anyLong(), any(), anyLong(), any(), any())).thenAnswer(invocation ->
                stored.get().setRevision(2).setState(RuntimeCallReceiptBO.State.DISPATCHED));
        when(receipts.finish(any(), any(), anyLong(), any(), anyLong(), any(), any(), any())).thenAnswer(invocation -> {
            RuntimeCallReceiptBO.OutcomeVO outcome = invocation.getArgument(6);
            return stored.get().setRevision(3).setState(outcome.state()).setResultSha256(outcome.resultSha256());
        });
        var transport = mock(ReadOnlyDecisionToolTransport.class);
        when(transport.withVerifiedCall(any(), any())).thenAnswer(invocation -> {
            ReadOnlyDecisionToolTransport.Request request = invocation.getArgument(0);
            assertThat(request.invocationId()).isEqualTo(callId);
            ReadOnlyDecisionToolTransport.Callback<Map<String, Object>> callback = invocation.getArgument(1);
            return callback.apply(new ReadOnlyDecisionToolTransport.VerifiedExecutor(executor, deadline), () -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                order.add("transport");
                return new ReadOnlyDecisionToolTransport.DecisionObservation(ReadOnlyDecisionToolTransport.Status.MATCHED,
                        UUID.randomUUID().toString(), now, now, Map.of("value", "ok"), "matched");
            });
        });

        var observation = mock(AgentRuntimeObservation.Call.class);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            RuntimeCallReceiptBO receipt = invocation.getArgument(0);
            assertThat(receipt.getCallId()).isEqualTo(callId);
            assertThat(receipt.getInputSha256()).isEqualTo(descriptor.parametersSha256(Map.of()));
            order.add("start");
            return null;
        }).when(observation).started(any(RuntimeCallReceiptBO.class));
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            RuntimeCallReceiptBO receipt = invocation.getArgument(0);
            assertThat(receipt.getCallId()).isEqualTo(callId);
            assertThat(receipt.getState()).isEqualTo(RuntimeCallReceiptBO.State.SUCCEEDED);
            assertThat(receipt.getResultSha256()).matches("[a-f0-9]{64}");
            order.add("end");
            return null;
        }).when(observation).finished(any(RuntimeCallReceiptBO.class));

        var service = new AgentRuntimeToolExecutionService(ledger, capabilities, null, null, authority, transport,
                null, null, null, (source, reference) -> new AgentRuntimeToolExecutionService.SelectedToolVO(descriptor, binding),
                null, null, receipts, new TransactionTemplate(new FixtureTransactionManager()));
        var context = new ContextScopeVO("tianji-agent-runtime", "24", actor.identityFingerprint(), "run", "run", "EXECUTE");
        var request = new AgentExecutionContextVO.ToolCallRequestVO("run", context,
                new AgentExecutionContextVO.ToolReferenceVO(descriptor.key(), descriptor.version(), descriptor.reference().contentSha256()),
                Map.of(), false, deadline);
        var boundary = mock(AgentExecutionContextVO.ToolCallBoundary.class);
        doAnswer(invocation -> invocation.getArgument(0)).when(boundary).verifyOutput(any());
        assertThat(service.execute(material, lease, request, boundary, () -> {}, callId, observation)).containsEntry("value", "ok");
        assertThat(order).containsExactly("start", "transport", "end");
        verify(boundary).beforeSend();
    }

    private static final class FixtureTransactionManager extends AbstractPlatformTransactionManager {
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) { }
        @Override protected void doCommit(DefaultTransactionStatus status) { }
        @Override protected void doRollback(DefaultTransactionStatus status) { }
    }
}
