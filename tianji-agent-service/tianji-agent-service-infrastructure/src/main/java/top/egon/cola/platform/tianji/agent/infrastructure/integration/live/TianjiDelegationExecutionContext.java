package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;



import top.egon.cola.platform.tianji.agent.common.live.TianjiRagPolicyVO;
import top.egon.cola.platform.tianji.agent.common.live.TianjiRagExecutionVO;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianshuSiCatalogHttpClient.ResolvedSiAgentVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianshuSiCatalogHttpClient.ResolvedSiMcpServerVO;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.SiAgentSummaryVO;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * Per-turn Agentic Flow delegation context enforcing depth, cycle, delegation count,
 * total token budget, wall-clock deadline, cooperative cancellation, and SI version pinning.
 */
public final class TianjiDelegationExecutionContext {

    private final SharedTurnBudgetBO shared;
    private final int depth;
    private final List<String> callChain;
    @Nullable
    private final String parentRunId;

    private TianjiDelegationExecutionContext(
            SharedTurnBudgetBO shared,
            int depth,
            List<String> callChain,
            @Nullable String parentRunId) {
        this.shared = shared;
        this.depth = depth;
        this.callChain = List.copyOf(callChain);
        this.parentRunId = parentRunId;
    }

    public static TianjiDelegationExecutionContext createRoot(
            String rootAgentKey,
            int maxDepth,
            int maxDelegations,
            long maxTotalTokens,
            Instant deadline,
            @Nullable BooleanSupplier cancelledSupplier) {
        SharedTurnBudgetBO budget = new SharedTurnBudgetBO(
                Math.max(0, maxDepth),
                Math.max(0, maxDelegations),
                Math.max(1_024L, maxTotalTokens),
                Objects.requireNonNull(deadline, "deadline"),
                cancelledSupplier == null ? () -> false : cancelledSupplier);
        return new TianjiDelegationExecutionContext(budget, 0, List.of(rootAgentKey), null);
    }

    /** The credential is captured on the verified request thread and never persisted. */
    void captureRagCredential(String credential, boolean user) {
        shared.ragUserCredential = credential;
        shared.ragUser = user;
    }

    String ragUserCredential() { return shared.ragUserCredential; }
    boolean ragUser() { return shared.ragUser; }

    void configureRag(TianjiRagPolicyVO policy) {
        synchronized (shared) {
            shared.ragConfigured = true;
            shared.ragMaxTools = Math.min(shared.ragMaxTools, policy.maxToolCalls());
            shared.ragMaxRounds = Math.min(shared.ragMaxRounds, policy.maxRounds());
            shared.ragMaxModels = Math.min(shared.ragMaxModels, policy.maxModelCalls());
            shared.ragMaxEvidence = Math.min(shared.ragMaxEvidence, policy.maxEvidenceTokens());
            Instant candidate = Instant.now().plusSeconds(policy.timeoutSeconds());
            if (candidate.isBefore(shared.ragDeadline)) shared.ragDeadline = candidate;
        }
    }

    long remainingRagMillis() {
        synchronized (shared) {
            return Math.max(0L, java.time.Duration.between(Instant.now(), shared.ragDeadline).toMillis());
        }
    }

    void clearRagCredential() { shared.ragUserCredential = null; }

    synchronized boolean acquireRagCall() {
        synchronized (shared) {
            if (isCancelled() || Instant.now().isAfter(shared.ragDeadline)
                    || shared.ragToolCalls.get() >= shared.ragMaxTools) return false;
            int modelRound = shared.ragModelCalls.get();
            if (!shared.ragRoundIds.contains(modelRound) && shared.ragRoundIds.size() >= shared.ragMaxRounds) return false;
            shared.ragRoundIds.add(modelRound);
            shared.ragToolCalls.incrementAndGet();
            return true;
        }
    }

    boolean reserveEvidence(int estimate) {
        synchronized (shared) {
            if (estimate > shared.ragMaxEvidence - shared.ragEvidenceTokens.get()) return false;
            shared.ragEvidenceTokens.addAndGet(estimate);
            return true;
        }
    }

    void acquireModelCall() {
        synchronized (shared) {
            if (isCancelled()) throw new java.util.concurrent.CancellationException("Agent turn cancelled");
            if (!shared.ragConfigured) return;
            if (Instant.now().isAfter(shared.ragDeadline) || shared.ragModelCalls.get() >= shared.ragMaxModels)
                throw new IllegalStateException("AGENT_MODEL_BUDGET_EXHAUSTED");
            shared.ragModelCalls.incrementAndGet();
        }
    }

    int citationIndex(String sourceIdentity) {
        synchronized (shared) {
            return shared.ragCitationIndices.computeIfAbsent(sourceIdentity, ignored -> shared.ragCitationIndices.size() + 1);
        }
    }

    int citationCount() { synchronized (shared) { return shared.ragCitationIndices.size(); } }

    void recordRagStatus(String status, boolean degraded) {
        synchronized (shared) {
            shared.ragDegraded |= degraded;
            if (java.util.Set.of("ACCESS_DENIED", "RETRIEVAL_FAILED", "BUDGET_EXHAUSTED", "TIMED_OUT").contains(status))
                shared.ragStopReason = status;
        }
    }

    TianjiRagExecutionVO ragReport(TianjiRagPolicyVO policy, int rounds, String stopReason, boolean degraded) {
        synchronized (shared) {
            String finalReason = "COMPLETED".equals(shared.ragStopReason) ? stopReason : shared.ragStopReason;
            String effective = "AUTO".equals(policy.orchestrationMode())
                    ? (shared.ragToolCalls.get() > 1 ? "AGENTIC" : "WORKFLOW") : policy.orchestrationMode();
            return new TianjiRagExecutionVO(policy.orchestrationMode(), effective, policy.searchMode(),
                    shared.ragRoundIds.size(), shared.ragToolCalls.get(), finalReason,
                    degraded || shared.ragDegraded);
        }
    }

    TianjiRagExecutionVO delegatedRagReport(String requestedMode, String searchMode) {
        synchronized (shared) {
            if (shared.ragToolCalls.get() == 0) return null;
            return new TianjiRagExecutionVO(requestedMode, "AGENTIC", searchMode, shared.ragRoundIds.size(),
                    shared.ragToolCalls.get(), shared.ragStopReason, shared.ragDegraded);
        }
    }

    int ragToolCalls() { return shared.ragToolCalls.get(); }

    public int depth() {
        return depth;
    }

    @Nullable
    public String parentRunId() {
        return parentRunId;
    }

    public List<String> callChain() {
        return callChain;
    }

    public boolean isCancelled() {
        return shared.cancelledSupplier.getAsBoolean();
    }

    public void recordTokens(long tokens) {
        if (tokens > 0L) {
            shared.totalTokensUsed.addAndGet(tokens);
        }
    }

    public long totalTokensUsed() {
        return shared.totalTokensUsed.get();
    }

    public int delegationsUsed() {
        return shared.delegationsUsed.get();
    }

    /**
     * Checks all 5 Agentic Flow guardrails and returns either an approved child context or a rejection code.
     */
    public DelegationAdmissionResultVO tryEnterChild(String currentRunId, String targetAgentKey) {
        Objects.requireNonNull(targetAgentKey, "targetAgentKey");
        String trimmedTarget = targetAgentKey.trim();
        if (isCancelled()) {
            return DelegationAdmissionResultVO.rejected("CANCELLED",
                    "Current conversation turn has been cancelled.");
        }
        if (!Instant.now().isBefore(shared.deadline)) {
            return DelegationAdmissionResultVO.rejected("DEADLINE_EXCEEDED",
                    "Turn execution deadline exceeded before delegating to '" + trimmedTarget + "'.");
        }
        if (callChain.contains(trimmedTarget)) {
            return DelegationAdmissionResultVO.rejected("DELEGATION_CYCLE_DETECTED",
                    "Cycle detected in sub-agent delegation chain: " + String.join(" -> ", callChain) + " -> " + trimmedTarget);
        }
        int nextDepth = depth + 1;
        if (nextDepth > shared.maxDepth) {
            return DelegationAdmissionResultVO.rejected("MAX_DELEGATION_DEPTH_EXCEEDED",
                    "Maximum delegation depth (" + shared.maxDepth + ") reached; cannot delegate to '" + trimmedTarget + "'.");
        }
        if (shared.totalTokensUsed.get() >= shared.maxTotalTokens) {
            return DelegationAdmissionResultVO.rejected("TOKEN_BUDGET_EXCEEDED",
                    "Turn token budget (" + shared.maxTotalTokens + ") exhausted before delegating to '" + trimmedTarget + "'.");
        }
        int used = shared.delegationsUsed.incrementAndGet();
        if (used > shared.maxDelegations) {
            shared.delegationsUsed.decrementAndGet();
            return DelegationAdmissionResultVO.rejected("DELEGATION_BUDGET_EXCEEDED",
                    "Maximum sub-agent delegations per turn (" + shared.maxDelegations + ") exceeded.");
        }
        List<String> nextChain = new ArrayList<>(callChain.size() + 1);
        nextChain.addAll(callChain);
        nextChain.add(trimmedTarget);
        return DelegationAdmissionResultVO.admitted(
                new TianjiDelegationExecutionContext(shared, nextDepth, nextChain, currentRunId));
    }

    public List<SiAgentSummaryVO> listPublishedAgentsPinned(long tenantId, TianshuSiCatalogHttpClient client) {
        return shared.pinnedCatalogByTenant.computeIfAbsent(tenantId, client::listPublishedAgents);
    }

    public Optional<ResolvedSiAgentVO> resolveAgentPinned(
            long tenantId,
            String agentKey,
            @Nullable Long requestedVersion,
            TianshuSiCatalogHttpClient client) {
        Long uid = TianquanDataScopeContext.currentUserId();
        String userKey = uid == null ? "anon" : uid.toString();
        String cacheKey = tenantId + ":" + userKey + ":" + agentKey.trim() + ":"
                + (requestedVersion == null ? "active" : requestedVersion);
        ResolvedSiAgentVO cached = shared.pinnedAgents.get(cacheKey);
        if (cached != null) {
            return Optional.of(cached);
        }
        Optional<ResolvedSiAgentVO> resolved = client.resolveAgentBundle(tenantId, agentKey.trim(), requestedVersion);
        resolved.ifPresent(val -> shared.pinnedAgents.putIfAbsent(cacheKey, val));
        return resolved;
    }

    public Optional<ResolvedSiMcpServerVO> resolveMcpServerPinned(
            long tenantId,
            String serverKey,
            TianshuSiCatalogHttpClient client) {
        Long uid = TianquanDataScopeContext.currentUserId();
        String userKey = uid == null ? "anon" : uid.toString();
        String cacheKey = tenantId + ":" + userKey + ":" + serverKey.trim();
        ResolvedSiMcpServerVO cached = shared.pinnedMcpServers.get(cacheKey);
        if (cached != null) {
            return Optional.of(cached);
        }
        Optional<ResolvedSiMcpServerVO> resolved = client.resolveMcpServer(tenantId, serverKey.trim());
        resolved.ifPresent(val -> shared.pinnedMcpServers.putIfAbsent(cacheKey, val));
        return resolved;
    }

    public record DelegationAdmissionResultVO(
            boolean allowed,
            @Nullable TianjiDelegationExecutionContext childContext,
            @Nullable String reasonCode,
            @Nullable String message) {

        public static DelegationAdmissionResultVO admitted(TianjiDelegationExecutionContext childContext) {
            return new DelegationAdmissionResultVO(true, Objects.requireNonNull(childContext), null, null);
        }

        public static DelegationAdmissionResultVO rejected(String reasonCode, String message) {
            return new DelegationAdmissionResultVO(false, null, reasonCode, message);
        }
    }

    private static final class SharedTurnBudgetBO {
        private boolean ragConfigured;
        private boolean ragDegraded;
        private String ragStopReason = "COMPLETED";
        private Instant ragDeadline;
        private volatile String ragUserCredential;
        private boolean ragUser;
        private int ragMaxTools = 32;
        private int ragMaxRounds = 8;
        private final java.util.Set<Integer> ragRoundIds = new java.util.HashSet<>();
        private int ragMaxModels = 32;
        private int ragMaxEvidence = 64000;
        private final AtomicInteger ragToolCalls = new AtomicInteger();
        private final AtomicInteger ragModelCalls = new AtomicInteger();
        private final AtomicInteger ragEvidenceTokens = new AtomicInteger();
        private final Map<String, Integer> ragCitationIndices = new java.util.LinkedHashMap<>();
        private final int maxDepth;
        private final int maxDelegations;
        private final long maxTotalTokens;
        private final Instant deadline;
        private final BooleanSupplier cancelledSupplier;
        private final AtomicInteger delegationsUsed = new AtomicInteger();
        private final AtomicLong totalTokensUsed = new AtomicLong();
        private final Map<Long, List<SiAgentSummaryVO>> pinnedCatalogByTenant = new ConcurrentHashMap<>();
        private final Map<String, ResolvedSiAgentVO> pinnedAgents = new ConcurrentHashMap<>();
        private final Map<String, ResolvedSiMcpServerVO> pinnedMcpServers = new ConcurrentHashMap<>();

        private SharedTurnBudgetBO(
                int maxDepth,
                int maxDelegations,
                long maxTotalTokens,
                Instant deadline,
                BooleanSupplier cancelledSupplier) {
            this.maxDepth = maxDepth;
            this.maxDelegations = maxDelegations;
            this.maxTotalTokens = maxTotalTokens;
            this.deadline = deadline;
            this.ragDeadline = deadline;
            this.cancelledSupplier = cancelledSupplier;
        }
    }
}
