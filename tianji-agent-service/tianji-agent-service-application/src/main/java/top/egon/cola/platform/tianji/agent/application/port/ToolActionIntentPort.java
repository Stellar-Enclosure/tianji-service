package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.agent.application.tool.FixedToolApprovalVerifier.ApprovedObservation;
import top.egon.cola.platform.tianji.agent.domain.AgentRunAuthorization;
import top.egon.cola.platform.tianji.agent.domain.AgentRunLease;
import top.egon.cola.platform.tianji.agent.domain.RuntimeCallReceiptBO;
import top.egon.cola.platform.tianji.agent.domain.tool.ToolActionRequest;
import top.egon.cola.platform.tianji.agent.domain.tool.ToolDescriptor;
import top.egon.cola.platform.tianji.agent.domain.tool.ToolExecutionOutcome;
import top.egon.cola.platform.tianji.agent.domain.tool.ToolPolicy;
import top.egon.cola.platform.tianji.contract.agent.DefinitionResourceRef;

import java.time.Instant;
import java.util.Set;
import java.util.function.Consumer;

public interface ToolActionIntentPort {
    Set<String> ACTION_STATES = Set.of("PREPARED", "AWAITING_APPROVAL", "DISPATCHING", "APPLIED", "REJECTED", "FAILED_KNOWN", "UNKNOWN", "EXPIRED");

    PreparedActionResult prepareRuntime(AgentRunAuthorization.Request run, AgentRunLease lease, ToolActionRequest action,
                                        ToolDescriptor descriptor, Instant requestedExpiry, Instant callDeadline);
    RuntimeCallReceiptBO dispatchRuntime(AgentRunAuthorization.Request run, AgentRunLease lease, long runRevision,
                                         ToolActionRequest action, ToolDescriptor descriptor, RuntimeCallReceiptBO prepared,
                                         RuntimeCallReceiptBO.DispatchVO dispatch, ApprovedObservation approval,
                                         Runnable verifyLocalPermit);
    RuntimeCallReceiptBO dispatchRuntime(AgentRunAuthorization.Request run, AgentRunLease lease, long runRevision,
                                         ToolActionRequest action, ToolDescriptor descriptor, RuntimeCallReceiptBO prepared,
                                         RuntimeCallReceiptBO.DispatchVO dispatch, ApprovedObservation approval,
                                         Runnable verifyLocalPermit, Consumer<RuntimeCallReceiptBO> observe);
    RuntimeCallReceiptBO finishRuntime(AgentRunAuthorization.Request run, AgentRunLease lease, long runRevision,
                                       ToolActionRequest action, ToolDescriptor descriptor, RuntimeCallReceiptBO dispatched,
                                       ToolExecutionOutcome result, Runnable verifyLocalPermit);
    RuntimeCallReceiptBO finishRuntime(AgentRunAuthorization.Request run, AgentRunLease lease, long runRevision,
                                       ToolActionRequest action, ToolDescriptor descriptor, RuntimeCallReceiptBO dispatched,
                                       ToolExecutionOutcome result, Runnable verifyLocalPermit,
                                       Consumer<RuntimeCallReceiptBO> observe);

    record PreparedActionResult(String intentId, String requestSha256, DefinitionResourceRef toolRef, ToolPolicy.Risk risk,
                                String state, long revision, String originRunId, Instant createdAt, Instant expiresAt) {
        public PreparedActionResult {
            if (intentId == null || requestSha256 == null || !requestSha256.matches("[0-9a-f]{64}") || toolRef == null || risk == null
                    || risk == ToolPolicy.Risk.READ_ONLY || state == null || !ACTION_STATES.contains(state) || revision < 1
                    || originRunId == null || originRunId.isBlank() || createdAt == null || expiresAt == null || !expiresAt.isAfter(createdAt)) {
                throw new IllegalArgumentException("Tool action intent value is invalid");
            }
        }
        @Override public String toString() { return "ToolActionIntentStore.PreparedActionResult[redacted]"; }
    }
}
