package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import top.egon.cola.platform.tianji.agent.application.run.AgentRuntimeObservation;
import top.egon.cola.platform.tianji.agent.domain.AgentRunAuthorization;
import top.egon.cola.platform.tianji.agent.domain.RuntimeCallReceiptBO;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.contract.agent.AgentRunDTO;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Projects the authorized runtime receipt boundary into the shared durable observation stream. */
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public final class TianjiRuntimeObservationBridge implements AgentRuntimeObservation {

    private final TianjiObservationService service;

    @Override
    public Attempt begin(TrustedAgentActor actor, AgentRunDTO run, AgentRunAuthorization.Request authorization) {
        if (!actor.equals(authorization.actor()) || !run.runId().equals(authorization.runId())
                || !run.definitionKey().equals(authorization.definitionKey())
                || run.definitionVersion() != authorization.definitionVersion()) {
            throw new IllegalArgumentException("Invalid Runtime V2 observation binding");
        }
        var current = TianquanDataScopeContext.currentActor();
        boolean scoped = current != null && current.tenantId() == actor.tenantId()
                && actor.subjectType() == TrustedAgentActor.SubjectType.USER;
        String userId = scoped && current.userId() != null ? current.userId().toString() : actor.subjectId();
        var turn = new TianjiObservationService.TurnVO(Long.toString(actor.tenantId()), userId,
                scoped ? String.valueOf(TianquanDataScopeContext.currentOrgId()) : "0",
                scoped ? String.valueOf(TianquanDataScopeContext.currentDeptId()) : "0", "RUNTIME_V2",
                run.sessionId(), UUID.randomUUID().toString(), MDC.get("traceId"));
        var observed = new RuntimeAttempt(turn, run);
        var body = new LinkedHashMap<String, Object>();
        body.put("ledgerRunId", run.runId());
        body.put("attempt", run.attempt());
        body.put("requestSha256", authorization.requestSha256());
        body.put("snapshotSha256", authorization.snapshotSha256());
        service.emit(observed.event("RUN", "START", run.definitionKey(), "RUNNING"), body);
        return observed;
    }

    private final class RuntimeAttempt implements Attempt {
        private final TianjiObservationService.TurnVO turn;
        private final AgentRunDTO run;
        private final String runId = UUID.randomUUID().toString();
        private final long startNanos = System.nanoTime();
        private final AtomicLong sequence = new AtomicLong();
        private final AtomicBoolean ended = new AtomicBoolean();
        private final Map<UUID, RuntimeCall> calls = new ConcurrentHashMap<>();

        private RuntimeAttempt(TianjiObservationService.TurnVO turn, AgentRunDTO run) {
            this.turn = turn;
            this.run = run;
        }

        private ObjectNode event(String kind, String phase, String name, String status) {
            var event = service.event(turn, runId, runId, null, run.definitionKey(),
                    sequence.incrementAndGet(), kind, phase, name, status);
            event.put("agentVersion", run.definitionVersion());
            return event;
        }

        @Override
        public Call call(UUID id, RuntimeCallReceiptBO.Kind kind, String name) {
            Objects.requireNonNull(id, "call identifier");
            Objects.requireNonNull(kind, "call kind");
            if (ended.get()) throw new IllegalStateException("Runtime V2 observation attempt has ended");
            var call = new RuntimeCall(id, kind == RuntimeCallReceiptBO.Kind.MODEL ? "MODEL" : "TOOL", name);
            if (calls.putIfAbsent(id, call) != null) throw new IllegalStateException("Duplicate Runtime V2 observation call");
            if (ended.get()) {
                calls.remove(id, call);
                throw new IllegalStateException("Runtime V2 observation attempt has ended");
            }
            return call;
        }

        @Override
        public void finish(String status, @Nullable Long revision, @Nullable String errorCode) {
            if (!ended.compareAndSet(false, true)) return;
            // Known completed receipts have already joined their transactions. Calls left open by
            // a lost lease or stopped execution cannot claim a successful provider/tool outcome.
            String unresolved = switch (status) {
                case "CANCELLED" -> "CANCELLED";
                case "TIMED_OUT" -> "TIANJI_RUN_TIMED_OUT";
                default -> errorCode == null ? "RUNTIME_OUTCOME_UNKNOWN" : errorCode;
            };
            int pendingTransactions = 0;
            long closeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            for (RuntimeCall call : calls.values()) {
                // Never publish an END for a START that may still be rolled back. The
                // receipt transaction templates are bounded; use one shared close deadline.
                if (call.awaitReceiptCommit(closeDeadline)) call.fallback("UNKNOWN", unresolved);
                else pendingTransactions++;
            }
            var event = event("RUN", "END", run.definitionKey(), status);
            event.put("durationMs", elapsed(startNanos));
            if (errorCode != null) event.put("errorCode", errorCode);
            var body = new LinkedHashMap<String, Object>();
            body.put("ledgerRunId", run.runId());
            var result = new LinkedHashMap<String, Object>();
            result.put("status", status);
            if (revision != null) result.put("revision", revision);
            if (errorCode != null) result.put("errorCode", errorCode);
            if (pendingTransactions > 0) result.put("pendingObservationTransactions", pendingTransactions);
            body.put("result", result);
            service.emit(event, body);
        }

        private final class RuntimeCall implements Call {
            private final UUID id;
            private final String kind;
            private final String name;
            private final long startNanos = System.nanoTime();
            private boolean startPending;
            private boolean startCommitted;
            private boolean endPending;
            private boolean endCommitted;

            private RuntimeCall(UUID id, String kind, String name) {
                this.id = id;
                this.kind = kind;
                this.name = name;
            }

            private ObjectNode callEvent(String phase, String status) {
                var event = RuntimeAttempt.this.event(kind, phase, name, status);
                event.put("callId", id.toString());
                if ("MODEL".equals(kind)) event.put("model", TianjiObservationContent.prefix(name, 256));
                return event;
            }

            @Override
            public synchronized void started(@Nullable String inputSha256) {
                if (startPending || startCommitted) return;
                var body = new LinkedHashMap<String, Object>();
                body.put("ledgerRunId", run.runId());
                if (digest(inputSha256)) body.put("inputSha256", inputSha256);
                service.emit(callEvent("START", "RUNNING"), body);
                register(true);
            }

            @Override
            public synchronized void finished(OutcomeVO outcome) {
                Objects.requireNonNull(outcome, "runtime call outcome");
                if (endPending || endCommitted) return;
                if (!startPending && !startCommitted) started((String) null);
                var event = callEvent("END", outcome.status());
                event.put("durationMs", elapsed(startNanos));
                if (outcome.errorCode() != null) event.put("errorCode", outcome.errorCode());
                if ("MODEL".equals(kind)) {
                    Long input = outcome.inputTokens();
                    Long output = outcome.outputTokens();
                    if (input != null && input >= 0) event.put("inputTokens", input);
                    if (output != null && output >= 0) event.put("outputTokens", output);
                    if (input != null && input >= 0 && output != null && output >= 0
                            && input <= Long.MAX_VALUE - output) event.put("totalTokens", input + output);
                }
                var body = new LinkedHashMap<String, Object>();
                body.put("ledgerRunId", run.runId());
                if (digest(outcome.resultSha256())) body.put("resultSha256", outcome.resultSha256());
                service.emit(event, body);
                register(false);
            }

            @Override
            public synchronized void fallback(String status, @Nullable String errorCode) {
                if (endPending || endCommitted) return;
                // An already-dispatched call with no terminal receipt has an unknown outcome;
                // only pre-dispatch rejection/failure may be described as a known rejection.
                String actual = (startCommitted || startPending) && !"SUCCEEDED".equals(status) ? "UNKNOWN" : status;
                finished(new OutcomeVO(actual, null, null, null, errorCode));
            }

            private synchronized boolean awaitReceiptCommit(long deadline) {
                while (startPending || endPending) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) return false;
                    try {
                        TimeUnit.NANOSECONDS.timedWait(this, remaining);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                return true;
            }

            private void register(boolean start) {
                if (TransactionSynchronizationManager.isActualTransactionActive()
                        && TransactionSynchronizationManager.isSynchronizationActive()) {
                    if (start) startPending = true;
                    else endPending = true;
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void afterCompletion(int status) {
                            synchronized (RuntimeCall.this) {
                                if (start) {
                                    startPending = false;
                                    if (status == STATUS_COMMITTED) startCommitted = true;
                                } else {
                                    endPending = false;
                                    if (status == STATUS_COMMITTED) endCommitted = true;
                                }
                                RuntimeCall.this.notifyAll();
                            }
                        }
                    });
                } else if (start) {
                    startCommitted = true;
                } else {
                    endCommitted = true;
                }
            }
        }
    }

    private static boolean digest(String value) {
        return value != null && value.matches("[a-f0-9]{64}");
    }

    private static long elapsed(long startNanos) {
        return Math.max(0, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
