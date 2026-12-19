package top.egon.cola.platform.tianji.agent.server.integration.live;

import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianshuSiCatalogHttpClient.ResolvedSiAgentVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianshuSiCatalogHttpClient.ResolvedSiMcpServerVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianshuSiCatalogHttpClient.SiAgentSummaryVO;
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
            this.cancelledSupplier = cancelledSupplier;
        }
    }
}
