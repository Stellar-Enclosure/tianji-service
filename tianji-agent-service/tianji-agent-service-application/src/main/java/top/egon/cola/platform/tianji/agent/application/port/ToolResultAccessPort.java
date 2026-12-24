package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.agent.domain.AgentRunLease;
import top.egon.cola.platform.tianji.agent.domain.tool.ToolActionRequest;
import top.egon.cola.platform.tianji.agent.domain.tool.ToolDescriptor;
import top.egon.cola.platform.tianji.agent.domain.tool.ToolExecutionGrant;
import top.egon.cola.platform.tianji.agent.domain.tool.ToolExecutionOutcome;
import top.egon.cola.platform.tianji.agent.domain.tool.ToolPolicy;
import top.egon.cola.platform.tianji.agent.domain.tool.ToolSchema;
import top.egon.cola.platform.tianji.contract.orchestration.ProcessClient;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

public interface ToolResultAccessPort {
    RuntimeRecordedAccessVO recordRuntimeStartResultAccess(StartResultAccessRequestVO request);
    RuntimeRecordedAccessVO recordRuntimeStartResultAccess(StartResultAccessRequestVO request, Instant dispatchDeadline, Runnable requireCurrent);
    RuntimeRecordedAccessVO recordRuntimeStartResultAccess(StartResultAccessRequestVO request, Instant dispatchDeadline, Runnable requireCurrent,
                                                           Consumer<RuntimeRecordedAccessVO> observe);

    public record StartResultAccessRequestVO(ToolExecutionGrant.BindingVO binding, AgentRunLease lease, ToolDescriptor descriptor, ToolActionRequest action, UUID accessId) {
        public StartResultAccessRequestVO {
            if (binding == null || lease == null || descriptor == null || action == null || accessId == null
                    || !binding.run().runId().equals(lease.runId()) || !binding.run().actor().equals(action.owner())
                    || !descriptor.reference().equals(binding.tool()) || !descriptor.reference().equals(action.tool())
                    || !descriptor.policy().bindingSha256().equals(binding.backendBindingSha256()) || !descriptor.policy().equals(action.policy())
                    || !Set.of(ToolPolicy.Risk.IDEMPOTENT_WRITE, ToolPolicy.Risk.APPROVAL_REQUIRED).contains(descriptor.policy().risk()) || !ProcessClient.START_RESOURCE_KEY.equals(descriptor.policy().executionResourceKey())
                    || !descriptor.output().fields().equals(Map.of("instanceId", ToolSchema.ValueType.STRING)) || !descriptor.output().required().equals(Set.of("instanceId"))) throw invalid();
            var rebuilt = new ToolActionRequest(binding.run().actor(), descriptor, action.businessKey(), action.businessVersion(), action.arguments());
            if (!rebuilt.intentId().equals(action.intentId()) || !rebuilt.requestSha256().equals(action.requestSha256()) || !rebuilt.arguments().equals(action.arguments())) throw invalid();
        }
        public String reservationId() { return "tool:" + accessId; }
        public String parametersSha256() { return descriptor.parametersSha256(action.arguments()); }
        @Override public String toString() { return "ToolResultAccessStore.StartResultAccessRequestVO[redacted]"; }
    }

    public record RuntimeRecordedAccessVO(String runId, UUID accessId, long sourceActionRevision, String sourceResultSha256,
                                          ToolExecutionOutcome sourceOutcome) {
        public RuntimeRecordedAccessVO {
            if (runId == null || runId.isBlank() || accessId == null || sourceActionRevision < 1 || sourceResultSha256 == null
                    || !sourceResultSha256.matches("[0-9a-f]{64}") || sourceOutcome == null
                    || sourceOutcome.status() != ToolExecutionOutcome.Status.SUCCEEDED) throw invalid();
        }
    
        @Override public String toString() { return "ToolResultAccessStore.RuntimeRecordedAccessVO[redacted]"; }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Tool result access request is invalid");
    }
}
