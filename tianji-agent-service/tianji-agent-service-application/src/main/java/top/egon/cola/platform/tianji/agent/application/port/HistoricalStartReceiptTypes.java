package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.contract.agent.GetAgentRunQuery;
import top.egon.cola.platform.tianji.contract.orchestration.GetProcessInstanceQuery;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public interface HistoricalStartReceiptTypes {
    public record ReceiptVO(UUID intentId, String dispatchRunId, String instanceId, Instant recordedAt, Instant observedAt) {
        public ReceiptVO {
            Objects.requireNonNull(intentId, "intentId");
            Objects.requireNonNull(recordedAt, "recordedAt");
            Objects.requireNonNull(observedAt, "observedAt");
            dispatchRunId = new GetAgentRunQuery(dispatchRunId).runId();
            instanceId = new GetProcessInstanceQuery(instanceId).instanceId();
        }
    
        @Override public String toString() { return "HistoricalStartReceipt[redacted]"; }
    }
}
