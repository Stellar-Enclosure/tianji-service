package top.egon.cola.platform.tianji.agent.application.port;

import jakarta.validation.Valid;
import top.egon.cola.platform.tianji.agent.application.run.TianjiSiExecutionBundleService.FrozenSiBundleVO;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.domain.AgentExecutionSnapshot;
import top.egon.cola.platform.tianji.agent.domain.AgentRunAuthorization;
import top.egon.cola.platform.tianji.agent.domain.AgentRunLease;
import top.egon.cola.platform.tianji.agent.domain.ClaimedAgentRun;
import top.egon.cola.platform.tianji.agent.domain.LeaseHeartbeat;
import top.egon.cola.platform.tianji.agent.domain.PendingAgentRun;
import top.egon.cola.platform.tianji.contract.agent.AgentContextSnapshotPageDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentContextSnapshotsQuery;
import top.egon.cola.platform.tianji.contract.agent.AgentEventDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentEventsQuery;
import top.egon.cola.platform.tianji.contract.agent.AgentExecutionResult;
import top.egon.cola.platform.tianji.contract.agent.AgentRunDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentRunPageDTO;
import top.egon.cola.platform.tianji.contract.agent.CancelAgentRunCommand;
import top.egon.cola.platform.tianji.contract.agent.CancelAgentRunResult;
import top.egon.cola.platform.tianji.contract.agent.DefinitionResourceRef;
import top.egon.cola.platform.tianji.contract.agent.GetAgentRunQuery;
import top.egon.cola.platform.tianji.contract.agent.ListAgentRunsByCorrelationQuery;
import top.egon.cola.platform.tianji.contract.agent.ListAgentRunsQuery;
import top.egon.cola.platform.tianji.contract.agent.StartAgentRunCommand;
import top.egon.cola.platform.tianji.contract.orchestration.AgentProcessLink;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AgentRuntimeTemplateCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AgentRuntimeTemplateDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.LinkedAgentRuntimeCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.ProcessSchemaVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.ProcessTypedJson;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

public interface AgentLedgerPort {
    ProcessSchemaVO RUNTIME_ARTIFACT_SCHEMA = ProcessSchemaVO.fromWire(Map.of(
            "type", "object", "additionalProperties", false,
            "properties", Map.of(
                    "resourceKey", Map.of("type", "string", "maxLength", 128, "pattern", "^[A-Za-z][A-Za-z0-9_.:-]{0,127}$"),
                    "contentSha256", Map.of("type", "string", "maxLength", 64, "pattern", "^[0-9a-f]{64}$"),
                    "mediaType", Map.of("type", "string", "maxLength", 127, "pattern", "^[a-z0-9.+-]{1,63}/[a-z0-9.+-]{1,63}$"),
                    "sizeBytes", Map.of("type", "integer", "minimum", 0, "maximum", ProcessTypedJson.V2_MAX_WIRE_INTEGER)),
            "required", List.of("resourceKey", "contentSha256", "mediaType", "sizeBytes")));

    static boolean runtimeArtifactOutput(ProcessSchemaVO schema) {
        return "object".equals(schema.type()) && Boolean.FALSE.equals(schema.additionalProperties())
                && RUNTIME_ARTIFACT_SCHEMA.properties().equals(schema.properties())
                && Set.copyOf(RUNTIME_ARTIFACT_SCHEMA.required()).equals(Set.copyOf(schema.required()));
    }

    AgentContextSnapshotPageDTO contextSnapshots(TrustedAgentActor actor, AgentContextSnapshotsQuery query);
    AgentRecoveryDispositionDTO inspectRecovery(TrustedAgentActor actor, GetAgentRunQuery query);
    AgentRunPageDTO list(TrustedAgentActor actor, ListAgentRunsQuery query);
    AgentRunPageDTO listByCorrelation(TrustedAgentActor actor, ListAgentRunsByCorrelationQuery query);
    AgentRunDTO get(TrustedAgentActor actor, GetAgentRunQuery query);
    Optional<AgentExecutionResult> getResult(TrustedAgentActor actor, GetAgentRunQuery query);
    CancelAgentRunResult cancel(TrustedAgentActor actor, CancelAgentRunCommand command);
    AgentRunDTO replayCommittedDirectStart(TrustedAgentActor actor, @Valid StartAgentRunCommand command);
    AgentRunDTO start(TrustedAgentActor actor, StartAgentRunCommand command);
    List<PendingAgentRun> pendingRuns(int limit);
    RunProfileEnum verifyPersistedProfile(TrustedAgentActor actor, GetAgentRunQuery query);
    List<AgentEventDTO> events(TrustedAgentActor actor, AgentEventsQuery query);
    int reconcileDue(int limit);
    RuntimeExecutionMaterialVO runtimeExecutionMaterial(TrustedAgentActor actor, GetAgentRunQuery query);
    Instant databaseNow();
    AgentRunDTO expireDeadline(TrustedAgentActor actor, GetAgentRunQuery query, long expectedRevision);
    AgentRunDTO expireDeadline(TrustedAgentActor actor, AgentRunLease lease, GetAgentRunQuery query, long expectedRevision, String sideEffectOutcome);
    AgentRunDTO suspendQueuedForAuthorization(TrustedAgentActor actor, GetAgentRunQuery query, long expectedRevision);
    ClaimedAgentRun claimRuntimeV2(TrustedAgentActor actor, GetAgentRunQuery query, long expectedRevision, String owner, Duration leaseDuration);
    AgentRunDTO suspendForAuthorization(TrustedAgentActor actor, AgentRunLease lease, AgentRunAuthorization.Decision decision);
    AgentRunLease renewRuntimeLease(TrustedAgentActor actor, AgentRunLease lease, Duration leaseDuration);
    AgentRunDTO finishRuntimeArtifact(TrustedAgentActor actor, AgentRunLease lease, long expectedRevision, AgentExecutionResult result);
    AgentRunDTO finish(TrustedAgentActor actor, AgentRunLease lease, long expectedRevision, AgentExecutionResult result);
    LeaseHeartbeat heartbeat(TrustedAgentActor actor, AgentRunLease lease, Duration leaseDuration);
    AgentRuntimeTemplateDTO publishRuntimeTemplate(TrustedAgentActor actor, AgentRuntimeTemplateCommand request,
                                                   BooleanSupplier newAdmissionEnabled, RuntimeTemplatePublicationAuthority authority);
    ToolRunEvidenceVO toolRunEvidence(TrustedAgentActor actor, GetAgentRunQuery query);
    ExecutionMaterial executionMaterial(TrustedAgentActor actor, GetAgentRunQuery query);

    public enum AgentRecoveryLifecycleEnum { QUEUED, ACTIVE, STALLED, TERMINAL, UNVERIFIED }

    public enum AgentRecoveryReasonEnum {
        QUEUE_DISCOVERY, CURRENT_LEASE, CANCEL_REQUESTED, DEADLINE_DUE, LEASE_MISSING, LEASE_EXPIRED,
        AUTHORIZATION_DENIED, AUTHORIZATION_UNAVAILABLE, FENCE_UNVERIFIED, SUSPENSION_UNVERIFIED,
        LEGACY_WAIT_UNVERIFIED, TERMINAL_RECORDED, SOURCE_UNAVAILABLE
    }

    public enum AgentRecoveryEffectEnum { RECORDED_NONE, RECORDED_CONFIRMED, UNKNOWN, UNVERIFIED }

    public enum AgentRecoveryToolCoverageEnum { COMPLETE, TRUNCATED, UNAVAILABLE }

    public record AgentRecoveryToolEvidenceDTO(AgentRecoveryToolCoverageEnum coverage, Boolean hasDispatching,
                                               Boolean hasUnknownResult, Boolean hasUnresolvedWrite,
                                               Boolean hasLocalReceipt) { }

    public record AgentRecoveryDispositionDTO(String runId, Long revision, Integer attempt, Instant observedAt,
                                              AgentRecoveryLifecycleEnum lifecycle, AgentRecoveryReasonEnum reason,
                                              AgentRecoveryEffectEnum agentEffect, AgentRecoveryToolEvidenceDTO toolEvidence,
                                              boolean evidenceConflict) { }

    public interface RuntimeTemplatePublicationAuthority {
        Predicate<Instant> verify(TrustedAgentActor actor, AgentRuntimeTemplateCommand template);
    }

    public enum RunProfileEnum { LEGACY_V1, RUNTIME_V2 }

    public record RuntimeExecutionMaterialVO(AgentRunDTO run, AgentRuntimeTemplateCommand template,
                                             LinkedAgentRuntimeCommand command, String snapshotSha256,
                                             AgentRunAuthorization.Request authorization, FrozenSiBundleVO siBundle) {
        public RuntimeExecutionMaterialVO(AgentRunDTO run, AgentRuntimeTemplateCommand template,
                                          LinkedAgentRuntimeCommand command, String snapshotSha256,
                                          AgentRunAuthorization.Request authorization) {
            this(run, template, command, snapshotSha256, authorization, null);
        }
        @Override public String toString() { return "AgentLedgerService.RuntimeExecutionMaterialVO[redacted]"; }
    }

    public record ToolRunEvidenceVO(AgentRunDTO run, AgentRunAuthorization.Request authorization,
                                    AgentProcessLink processLink, List<DefinitionResourceRef> toolRefs,
                                    int maxToolCalls, String legacyApprovalPolicyRef, RunProfileEnum profile,
                                    AgentRunLease activeLease) {
        public ToolRunEvidenceVO {
            toolRefs = List.copyOf(toolRefs);
        }
    
        @Override public String toString() { return "AgentLedgerService.ToolRunEvidenceVO[redacted]"; }
    }

    public record ExecutionMaterial(AgentRunDTO run, AgentExecutionSnapshot snapshot,
                                    AgentRunAuthorization.Request authorization) {
        @Override public String toString() { return "AgentLedgerService.ExecutionMaterial[redacted]"; }
    }
}
