package top.egon.cola.platform.tianji.agent.application.port;

import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;

import java.util.List;

public interface TianjiObservabilityAdminUseCase extends TianjiLiveSharedTypes {
    List<ObservabilityAccessAuditVO> listOwnedAuditTrail(TrustedAgentActor owner, int limit);
    AgentsObservabilitySummaryVO getAgentsSummary(TrustedAgentActor caller);
    List<DesensitizedObservedTurnVO> listDesensitizedRuns(TrustedAgentActor caller, @Nullable String agentKey, int limit);
    TurnContextContentVO inspectRunContent(TrustedAgentActor caller, String runId, String rawReason);
    AuditedMemoryInspectionResultVO inspectRunMemories(TrustedAgentActor caller, String runId, @Nullable String scopeId, String rawReason);
}
