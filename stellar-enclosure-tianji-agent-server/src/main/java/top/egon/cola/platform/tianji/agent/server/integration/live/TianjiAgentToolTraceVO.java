package top.egon.cola.platform.tianji.agent.server.integration.live;

import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiAgentObjectStorageService.ArtifactViewVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiExtensionOnboardingService.InstallProposalVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.YaoguangKnowledgeHttpClient.YaoguangHitVO;

import java.util.List;

/**
 * Hierarchical tool execution trace VO and real-time stream observer contract for RAG,
 * read-only MCP tools, web grounding, Kata microVM sandbox, progressive skills, and self-onboarding.
 */
public record TianjiAgentToolTraceVO(
        String callId,
        String kind,
        String toolName,
        String targetKey,
        @Nullable String runId,
        @Nullable String parentRunId,
        int depth,
        String argumentsJson,
        @Nullable String resultSummary,
        int hitCount,
        long latencyMs,
        String status,
        List<TianjiAgentToolTraceVO> childCalls) {

    public TianjiAgentToolTraceVO {
        childCalls = childCalls == null ? List.of() : List.copyOf(childCalls);
    }

    public interface TianjiAgentStreamObserver {

        TianjiAgentStreamObserver NOOP = new TianjiAgentStreamObserver() {
        };

        @Nullable
        default TianjiObservedRun observation() { return null; }

        default void onRunStarted(
                String runId,
                @Nullable String parentRunId,
                String agentKey,
                String agentDisplayName,
                long agentVersion,
                int depth) {
        }

        default void onToolCallStarted(TianjiAgentToolTraceVO started) {
        }

        default void onToolCallFinished(TianjiAgentToolTraceVO finished) {
        }

        default void onCitation(YaoguangHitVO citation) {
        }

        default void onGroundingEntryPoint(String searchEntryPointHtml) {
        }

        default void onArtifact(ArtifactViewVO artifact) {
        }

        default void onInstallProposal(InstallProposalVO proposal) {
        }

        default void onDelta(String textDelta) {
        }

        default boolean isCancelled() {
            return false;
        }
    }
}
