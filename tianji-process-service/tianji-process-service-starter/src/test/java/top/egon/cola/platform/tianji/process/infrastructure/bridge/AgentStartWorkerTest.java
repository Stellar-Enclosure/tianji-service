package top.egon.cola.platform.tianji.process.infrastructure.bridge;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import top.egon.cola.platform.tianji.contract.agent.AgentRunDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentRunStatusEnum;
import top.egon.cola.platform.tianji.contract.orchestration.*;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AgentRuntimeTemplateCommand.TechnicalLimitsVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.LinkedAgentRuntimeCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.LinkedAgentRuntimeDTO;
import top.egon.cola.platform.tianji.process.common.error.ProcessConflictException;
import top.egon.cola.platform.tianji.process.infrastructure.worker.FlowableWorkerService;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static top.egon.cola.platform.tianji.process.infrastructure.bridge.AgentDispatchStoreTest.*;

public class AgentStartWorkerTest {
    private final FlowableWorkerService workers = mock(FlowableWorkerService.class);
    private final AgentDispatchStore store = mock(AgentDispatchStore.class);
    private final LinkedAgentClient client = mock(LinkedAgentClient.class);
    private final AgentStartWorker worker = new AgentStartWorker(binding(), workers, store, client);
    private final AgentDispatchStore.Intent pending = intent("job-one", AgentDispatchStore.State.PENDING, null);
    private final AgentDispatchStore.Intent submitted = intent("job-one", AgentDispatchStore.State.SUBMITTED, "run-one");

    @Test
    public void intent_commits_before_resolve_submit_and_native_acknowledgement() {
        var task = acquired();
        when(store.refresh(eq(pending.seed().key()), anyBoolean())).thenReturn(pending, pending, submitted);
        when(client.resolve(pending.query())).thenReturn(new LinkedAgentLookupResult(pending.query(), false, null));
        when(client.submit(pending.command())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return new LinkedAgentStartResult(pending.query(), run());
        });
        when(store.record(pending.seed().key(), pending.query(), new LinkedAgentSubmissionDTO(false, run()))).thenReturn(submitted);
        assertEquals(AgentStartWorker.Outcome.ACKNOWLEDGED, worker.runOnce());
        var order = inOrder(workers, store, client);
        order.verify(workers).acquireAgentDispatch(binding());
        order.verify(workers).prepareAgentDispatch(ACTOR, task, binding(), store);
        order.verify(workers).isAgentDispatchActive(pending);
        order.verify(store).refresh(pending.seed().key(), false);
        order.verify(client).resolve(pending.query());
        order.verify(workers).isAgentDispatchActive(pending);
        order.verify(store).refresh(pending.seed().key(), false);
        order.verify(client).submit(pending.command());
        order.verify(store).record(pending.seed().key(), pending.query(), new LinkedAgentSubmissionDTO(false, run()));
        order.verify(workers).isAgentDispatchActive(submitted);
        order.verify(store).refresh(pending.seed().key(), false);
        order.verify(workers).completeAgentDispatch(ACTOR, task, binding(), store, "run-one");
    }

    @Test
    public void unknown_submit_outcome_is_resolved_on_a_later_lease_without_a_new_deadline() {
        var task = acquired();
        when(store.refresh(eq(pending.seed().key()), anyBoolean())).thenReturn(pending);
        when(client.resolve(pending.query())).thenReturn(new LinkedAgentLookupResult(pending.query(), false, null));
        when(client.submit(pending.command())).thenThrow(new IllegalStateException("controlled lost response"))
                .thenReturn(new LinkedAgentStartResult(pending.query(), run()));
        assertThrows(IllegalStateException.class, worker::runOnce);
        verify(workers, never()).completeAgentDispatch(any(), any(), any(), any(), any());
        when(client.resolve(pending.query())).thenReturn(new LinkedAgentLookupResult(pending.query(), true,
                new LinkedAgentSubmissionDTO(false, run())));
        when(store.record(pending.seed().key(), pending.query(), new LinkedAgentSubmissionDTO(false, run()))).thenReturn(submitted);
        when(store.refresh(eq(pending.seed().key()), anyBoolean())).thenReturn(pending, submitted);
        assertEquals(AgentStartWorker.Outcome.ACKNOWLEDGED, worker.runOnce());
        verify(client, times(2)).submit(pending.command());
        verify(workers).completeAgentDispatch(ACTOR, task, binding(), store, "run-one");
    }

    @Test
    public void expiry_during_resolve_closes_the_unknown_submission_instead_of_submitting_again() {
        acquired();
        var closing = intent("job-one", AgentDispatchStore.State.CLOSING, null);
        when(store.refresh(eq(pending.seed().key()), anyBoolean())).thenReturn(pending, closing, closing);
        when(client.resolve(pending.query())).thenReturn(new LinkedAgentLookupResult(pending.query(), false, null));
        when(client.close(pending.query())).thenReturn(new LinkedAgentCloseResult(pending.query(), new LinkedAgentSubmissionDTO(true, null)));
        assertEquals(AgentStartWorker.Outcome.CLOSED, worker.runOnce());
        verify(client, never()).submit(any());
        verify(store).record(pending.seed().key(), pending.query(), new LinkedAgentSubmissionDTO(true, null));
        verify(workers).failAgentDispatch(eq(ACTOR), argThat(command -> command.kind() == WorkerFailureKindEnum.UNKNOWN));
    }

    @Test
    public void a_failed_close_remains_retryable_and_does_not_block_other_occurrences() {
        var first = intent("job-one", AgentDispatchStore.State.CLOSING, null);
        var second = intent("job-two", AgentDispatchStore.State.CLOSING, null);
        when(store.due(binding(), 2, Duration.ofSeconds(10))).thenReturn(List.of(first, second));
        when(store.refresh(first.seed().key(), false)).thenReturn(first);
        when(store.refresh(second.seed().key(), false)).thenReturn(second);
        when(client.close(first.query())).thenThrow(new IllegalStateException("controlled dependency unavailable"));
        when(client.close(second.query())).thenReturn(new LinkedAgentCloseResult(second.query(), new LinkedAgentSubmissionDTO(true, null)));
        assertEquals(new AgentStartWorker.Reconciliation(2, 1, 1), worker.reconcileOnce(2, Duration.ofSeconds(10)));
        verify(store, never()).record(eq(first.seed().key()), any(), any());
        verify(store).record(second.seed().key(), second.query(), new LinkedAgentSubmissionDTO(true, null));
        verify(client, never()).submit(any());
    }

    @Test
    public void acknowledgement_failure_leaves_submission_evidence_for_replay() {
        var task = acquired();
        var running = run(AgentRunStatusEnum.RUNNING);
        when(store.refresh(eq(pending.seed().key()), anyBoolean())).thenReturn(pending, submitted);
        when(client.resolve(pending.query())).thenReturn(new LinkedAgentLookupResult(pending.query(), true, new LinkedAgentSubmissionDTO(false, running)));
        when(store.record(pending.seed().key(), pending.query(), new LinkedAgentSubmissionDTO(false, running))).thenReturn(submitted);
        when(workers.completeAgentDispatch(ACTOR, task, binding(), store, "run-one")).thenThrow(new ProcessConflictException());
        assertThrows(ProcessConflictException.class, worker::runOnce);
        verify(store).record(pending.seed().key(), pending.query(), new LinkedAgentSubmissionDTO(false, running));
        verify(client, never()).submit(any());
        verify(client, never()).close(any());
    }

    @Test
    public void resolving_a_queued_run_does_not_ack_until_idempotent_submission_confirms_admission() {
        var task = acquired();
        when(store.refresh(eq(pending.seed().key()), anyBoolean())).thenReturn(pending, submitted);
        when(client.resolve(pending.query())).thenReturn(new LinkedAgentLookupResult(pending.query(), true, new LinkedAgentSubmissionDTO(false, run())));
        when(store.record(pending.seed().key(), pending.query(), new LinkedAgentSubmissionDTO(false, run()))).thenReturn(submitted);
        when(client.submit(pending.command())).thenThrow(new IllegalStateException("controlled admission unavailable"));
        assertThrows(IllegalStateException.class, worker::runOnce);
        verify(store).record(pending.seed().key(), pending.query(), new LinkedAgentSubmissionDTO(false, run()));
        verify(client).submit(pending.command());
        verify(workers, never()).completeAgentDispatch(ACTOR, task, binding(), store, "run-one");
    }

    @Test
    public void resolving_a_completed_run_keeps_its_reference_without_requesting_new_admission() {
        var task = acquired();
        var completed = run(AgentRunStatusEnum.COMPLETED);
        when(store.refresh(eq(pending.seed().key()), anyBoolean())).thenReturn(pending, submitted);
        when(client.resolve(pending.query())).thenReturn(new LinkedAgentLookupResult(pending.query(), true, new LinkedAgentSubmissionDTO(false, completed)));
        when(store.record(pending.seed().key(), pending.query(), new LinkedAgentSubmissionDTO(false, completed))).thenReturn(submitted);
        assertEquals(AgentStartWorker.Outcome.ACKNOWLEDGED, worker.runOnce());
        verify(client, never()).submit(any());
        verify(workers).completeAgentDispatch(ACTOR, task, binding(), store, "run-one");
    }

    @Test
    public void caller_transaction_and_mismatched_query_are_rejected_before_side_effects() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThrows(IllegalStateException.class, worker::runOnce);
            assertThrows(IllegalStateException.class, () -> worker.reconcileOnce(1, Duration.ofSeconds(1)));
            verifyNoInteractions(workers, store, client);
        } finally { TransactionSynchronizationManager.setActualTransactionActive(false); }
        acquired();
        when(store.refresh(eq(pending.seed().key()), anyBoolean())).thenReturn(pending);
        when(client.resolve(pending.query())).thenReturn(new LinkedAgentLookupResult(intent("different", AgentDispatchStore.State.PENDING, null).query(), false, null));
        assertThrows(ProcessConflictException.class, worker::runOnce);
        verify(client, never()).submit(any());
    }

    @Test
    public void empty_acquisition_does_not_contact_agent() {
        when(workers.acquireAgentDispatch(any())).thenReturn(new AcquireWorkerTaskResult(WorkerAcquireStatusEnum.EMPTY, null));
        assertEquals(AgentStartWorker.Outcome.EMPTY, worker.runOnce());
        verifyNoInteractions(store, client);
    }

    @Test
    public void closed_admission_defers_before_acquisition_or_queued_submission_without_erasing_the_intent() {
        assertEquals(AgentStartWorker.Outcome.DEFERRED, worker.runOnce(() -> false));
        verifyNoInteractions(workers, store, client);
        acquired();
        when(store.refresh(eq(pending.seed().key()), anyBoolean())).thenReturn(pending);
        when(client.resolve(pending.query())).thenReturn(new LinkedAgentLookupResult(pending.query(), false, null));
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        assertEquals(AgentStartWorker.Outcome.DEFERRED, worker.runOnce(() -> checks.getAndIncrement() == 0));
        verify(client, never()).submit(any());
        verify(workers, never()).completeAgentDispatch(any(), any(), any(), any(), any());
    }

    @Test
    public void typed_submit_recovers_the_original_run_after_a_lost_response_without_replacing_its_deadline() {
        var route = new AgentDispatchStore.TypedRoute(ACTOR, "process-east", Duration.ofSeconds(30), Duration.ofMinutes(1));
        var task = acquired();
        var requested = typedCommand(route);
        var original = requested.intent();
        var command = requested.command();
        var recorded = new AgentDispatchStore.Intent(original.seed(), original.createdAt(), original.dispatchNotAfter(),
                AgentDispatchStore.State.SUBMITTED, "run-one", null);
        var completed = new LinkedAgentSubmissionDTO(false, run(AgentRunStatusEnum.COMPLETED));
        when(workers.acquireTypedAgentDispatch(route)).thenReturn(new AcquireWorkerTaskResult(WorkerAcquireStatusEnum.ACQUIRED, task));
        when(workers.prepareTypedAgentDispatch(route, task, store)).thenReturn(requested);
        when(workers.isTypedAgentDispatchActive(any())).thenReturn(true);
        when(store.refresh(original.seed().key(), true)).thenReturn(original, original, original, recorded);
        when(client.resolve(original.query())).thenReturn(new LinkedAgentLookupResult(original.query(), false, null),
                new LinkedAgentLookupResult(original.query(), true, completed));
        when(client.submitRuntime(any())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            LinkedAgentRuntimeCommand sent = call.getArgument(0);
            assertEquals(original.query().idempotencyKey(), sent.getIdempotencyKey());
            assertEquals(original.query().link(), sent.getLink());
            assertEquals(NOW.plusSeconds(75), sent.getAttemptDeadlineAt());
            assertEquals(Map.of("case", Map.of("amount", 17)), sent.getInput());
            assertEquals(Map.of("lane", "supervisor"), sent.getParameters());
            throw new IllegalStateException("fixture dropped the committed Agent response");
        });
        when(store.record(original.seed().key(), original.query(), completed)).thenReturn(recorded);
        var beforeRestart = new AgentStartWorker(route, workers, store, client);
        assertThrows(IllegalStateException.class, beforeRestart::runOnce);
        verify(workers, never()).completeTypedAgentDispatch(any(), any(), any(), anyString());

        var afterRestart = new AgentStartWorker(route, workers, store, client);
        assertEquals(AgentStartWorker.Outcome.ACKNOWLEDGED, afterRestart.runOnce());
        verify(client, times(2)).resolve(original.query());
        verify(client).submitRuntime(eq(command));
        verify(client, never()).submit(any());
        verify(workers).completeTypedAgentDispatch(route, task, store, "run-one");
    }

    @Test
    public void typed_queued_submit_rejects_a_response_for_another_sidecar() {
        var route = new AgentDispatchStore.TypedRoute(ACTOR, "process-east", Duration.ofSeconds(30), Duration.ofMinutes(1));
        var task = acquired();
        var prepared = typedCommand(route);
        var key = prepared.intent().seed().key();
        when(workers.acquireTypedAgentDispatch(route)).thenReturn(new AcquireWorkerTaskResult(WorkerAcquireStatusEnum.ACQUIRED, task));
        when(workers.prepareTypedAgentDispatch(route, task, store)).thenReturn(prepared);
        when(workers.isTypedAgentDispatchActive(any())).thenReturn(true);
        when(store.refresh(key, true)).thenReturn(prepared.intent());
        when(client.resolve(prepared.intent().query())).thenReturn(new LinkedAgentLookupResult(prepared.intent().query(), false, null));
        when(client.submitRuntime(eq(prepared.command()))).thenReturn(new LinkedAgentRuntimeDTO("run-one", "node-foreign",
                "QUEUED", 1, prepared.intent().seed().idempotencyKey()));

        assertThrows(ProcessConflictException.class, () -> new AgentStartWorker(route, workers, store, client).runOnce());
        verify(store, never()).recordTyped(any(), any());
        verify(workers, never()).completeTypedAgentDispatch(any(), any(), any(), anyString());
    }

    private AgentStartWorker.TypedDispatch typedCommand(AgentDispatchStore.TypedRoute route) {
        var legacy = pending.seed();
        var chosen = route.binding("research", 2, "a".repeat(64));
        var seed = new AgentDispatchStore.Seed(chosen, legacy.instanceId(), legacy.occurrenceId(), legacy.releaseKey(),
                legacy.processDefinitionId(), legacy.processModelSha256(), legacy.elementId(), legacy.workerInputSha256(),
                legacy.businessKey(), legacy.correlationId(), Map.of("nodeExecutionRef", "node-fixture",
                        "inputSha256", legacy.workerInputSha256(), "configurationSha256", "c".repeat(64)));
        var original = new AgentDispatchStore.Intent(seed, NOW, NOW.plusSeconds(60), AgentDispatchStore.State.PENDING, null, null);
        var limits = new TechnicalLimitsVO(Duration.ofSeconds(70), Duration.ofSeconds(10), Duration.ofSeconds(5), 2, 2, 1, 2000, 100);
        var command = new LinkedAgentRuntimeCommand(seed.idempotencyKey(), original.query().link(), "node-fixture", "research", 2,
                chosen.definitionContentSha256(), "c".repeat(64), "d".repeat(64), "e".repeat(64), Map.of("case", Map.of("amount", 17)),
                Map.of("lane", "supervisor"), limits, NOW.plusSeconds(75), seed.correlationId());
        return new AgentStartWorker.TypedDispatch(original, command);
    }

    private WorkerTaskDTO acquired() {
        var task = new WorkerTaskDTO("job-one", "job-one", WorkerScopeTypeEnum.BPMN, "instance-one", null, 20,
                "agent-start", "1", WorkerEffectSafetyEnum.EXTERNAL_IDEMPOTENT,
                Map.of("question", ProcessValueTypeEnum.STRING, "amount", ProcessValueTypeEnum.INTEGER),
                Map.of("runId", ProcessValueTypeEnum.STRING), "order-123", "correlation-one", "worker-key", NOW, NOW.plusSeconds(30),
                pending.seed().inputs(), "A".repeat(43));
        when(workers.acquireAgentDispatch(binding()))
                .thenReturn(new AcquireWorkerTaskResult(WorkerAcquireStatusEnum.ACQUIRED, task));
        when(workers.prepareAgentDispatch(ACTOR, task, binding(), store)).thenReturn(pending);
        return task;
    }
    public static AgentRunDTO run() {
        return run(AgentRunStatusEnum.QUEUED);
    }
    public static AgentRunDTO run(AgentRunStatusEnum status) {
        boolean terminal = status == AgentRunStatusEnum.COMPLETED || status == AgentRunStatusEnum.FAILED
                || status == AgentRunStatusEnum.CANCELLED || status == AgentRunStatusEnum.TIMED_OUT;
        return new AgentRunDTO("run-one", "research", 2, null, status, null, false,
                status == AgentRunStatusEnum.QUEUED ? 0 : 1, terminal ? 2 : 1, 0, NOW.plusSeconds(600), NOW, terminal ? NOW.plusSeconds(2) : null);
    }
}
