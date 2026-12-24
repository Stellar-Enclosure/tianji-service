package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;





import top.egon.cola.platform.tianji.agent.common.live.TianjiRagPolicyVO;
import top.egon.cola.platform.tianji.agent.common.live.TianjiRagExecutionVO;
import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO.TianjiAgentStreamObserver;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.YaoguangHitVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.YaoguangKnowledgeHttpClient.YaoguangRetrievalResultVO;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.Locale;
import java.time.Instant;
import top.egon.cola.component.rag.api.RagAnswerService;
import top.egon.cola.component.common.core.exception.CommonException;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Spring AI {@link ToolCallback} exposed to Google ADK via {@code agent-flow-starter}'s
 * {@code SpringAiToolAdapter}. Executes permission-scoped hybrid retrieval in Yaoguang and
 * records structured tool traces and citations for the calling Agent run.
 */
@Slf4j
public class YaoguangRagToolCallback implements ToolCallback, TianjiLiveSharedTypes {

    public static final String TOOL_NAME = "yaoguang_knowledge_search";

    private static final String INPUT_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "query": {
                  "type": "string",
                  "description": "Search query or keywords to look up in enterprise knowledge bases."
                },
                "topK": {
                  "type": "integer",
                  "description": "Maximum number of knowledge passages to return (1 to 30).",
                  "minimum": 1,
                  "maximum": 30
                }
              },
              "required": ["query"]
            }
            """;

    private static final ToolDefinition DEFINITION = DefaultToolDefinition.builder()
            .name(TOOL_NAME)
            .description("Search Stellar Enclosure enterprise knowledge bases in Yaoguang using hybrid vector + full-text retrieval. Call this tool whenever answering questions about platform architecture, specifications, error codes, runbooks, or internal policies.")
            .inputSchema(INPUT_SCHEMA)
            .build();

    private final YaoguangKnowledgeHttpClient knowledgeClient;
    private final ObjectMapper objectMapper;
    private final long tenantId;
    private final List<String> pinnedKbIds;
    private final int defaultTopK;
    @Nullable
    private final String owningRunId;
    @Nullable
    private final String parentRunId;
    private final int depth;
    private final TianjiAgentStreamObserver observer;
    private TianjiRagPolicyVO policy = TianjiRagPolicyVO.legacy();
    private TianjiDelegationExecutionContext turn;
    private Instant deadline;
    private final Map<String, String> queryCache = new LinkedHashMap<>();
    private int rounds;
    private int noProgress;
    private String stopReason = "COMPLETED";
    private boolean degraded;
    private List<String> failedChannels = List.of();
    private final List<ToolCallTraceVO> traces = new CopyOnWriteArrayList<>();
    private final List<TianjiAgentToolTraceVO> richTraces = new CopyOnWriteArrayList<>();
    private final List<YaoguangHitVO> collectedHits = new CopyOnWriteArrayList<>();

    public YaoguangRagToolCallback(
            YaoguangKnowledgeHttpClient knowledgeClient,
            ObjectMapper objectMapper,
            long tenantId,
            List<String> pinnedKbIds,
            int defaultTopK) {
        this(knowledgeClient, objectMapper, tenantId, pinnedKbIds, defaultTopK, null, null, 0, null);
    }

    public YaoguangRagToolCallback(
            YaoguangKnowledgeHttpClient knowledgeClient,
            ObjectMapper objectMapper,
            long tenantId,
            List<String> pinnedKbIds,
            int defaultTopK,
            @Nullable String owningRunId,
            @Nullable String parentRunId,
            int depth,
            @Nullable TianjiAgentStreamObserver observer) {
        this.knowledgeClient = Objects.requireNonNull(knowledgeClient, "knowledgeClient");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.tenantId = tenantId;
        this.pinnedKbIds = pinnedKbIds == null ? List.of() : List.copyOf(pinnedKbIds);
        this.defaultTopK = Math.max(1, Math.min(30, defaultTopK));
        this.owningRunId = owningRunId;
        this.parentRunId = parentRunId;
        this.depth = depth;
        this.observer = observer == null ? TianjiAgentStreamObserver.NOOP : observer;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return ToolMetadata.builder().returnDirect(false).build();
    }

    public YaoguangRagToolCallback configure(TianjiRagPolicyVO policy, TianjiDelegationExecutionContext turn) {
        this.policy = Objects.requireNonNull(policy, "policy");
        this.turn = Objects.requireNonNull(turn, "turn");
        this.deadline = Instant.now().plusSeconds(policy.timeoutSeconds());
        return this;
    }

    @Override
    public synchronized String call(String toolInput) {
        long start = System.currentTimeMillis();
        String callId = "rag-" + UUID.randomUUID().toString().substring(0, 8);
        String query;
        int topK = defaultTopK;
        try {
            JsonNode args = objectMapper.readTree(toolInput);
            if (args == null || !args.isObject() || !args.path("query").isTextual())
                return complete(callId, "{}", start, "INVALID_QUERY", List.of(), "A query string is required");
            query = args.path("query").asText().trim();
            if (query.isEmpty() || query.length() > 2000)
                return complete(callId, "{}", start, "INVALID_QUERY", List.of(), "Query must contain 1 to 2000 characters");
            if (args.has("topK")) {
                if (!args.path("topK").isInt() || args.path("topK").asInt() < 1 || args.path("topK").asInt() > 30)
                    return complete(callId, "{}", start, "INVALID_QUERY", List.of(), "topK must be between 1 and 30");
                topK = Math.min(defaultTopK, args.path("topK").asInt());
            }
        } catch (Exception invalid) {
            return complete(callId, "{}", start, "INVALID_QUERY", List.of(), "Invalid retrieval arguments");
        }
        String normalizedArgs = "{\"query\":" + quote(query) + ",\"topK\":" + topK + "}";
        String key = query.replaceAll("\\s+", " ").toLowerCase(Locale.ROOT) + ":" + topK;
        if (observer.isCancelled()) throw new java.util.concurrent.CancellationException("Agent turn cancelled");
        if ("ACCESS_DENIED".equals(stopReason))
            return complete(callId, normalizedArgs, start, stopReason, List.of(), "Retrieval access was denied");
        if (queryCache.containsKey(key)) {
            noProgress++;
            if (noProgress >= 2) stopReason = "NO_NEW_EVIDENCE";
            complete(callId, normalizedArgs, start, "DUPLICATE_QUERY", List.of(), "Use the evidence already retrieved");
            return queryCache.get(key);
        }
        if (turn == null && rounds >= policy.maxRounds() || noProgress >= 2 || deadline != null && Instant.now().isAfter(deadline)
                || turn != null && !turn.acquireRagCall()) {
            stopReason = noProgress >= 2 ? "NO_NEW_EVIDENCE"
                    : deadline != null && Instant.now().isAfter(deadline) ? "TIMED_OUT" : "BUDGET_EXHAUSTED";
            return complete(callId, normalizedArgs, start, stopReason, List.of(),
                    "Stop searching. Answer only supported parts and identify remaining evidence gaps.");
        }
        rounds++;
        observer.onToolCallStarted(new TianjiAgentToolTraceVO(
                callId, "RAG", TOOL_NAME, targetKey(), owningRunId, parentRunId, depth,
                normalizedArgs, null, 0, 0L, "RUNNING", List.of()));
        try {
            YaoguangRetrievalResultVO retrieval = turn == null
                    ? knowledgeClient.retrieve(tenantId, query, pinnedKbIds, topK, policy.searchMode())
                    : knowledgeClient.retrieveAuthorized(tenantId, query, pinnedKbIds, topK, policy.searchMode(),
                            turn.ragUserCredential(), turn.ragUser(), policy.rerankEnabled(), policy.queryRewriteEnabled());
            if (observer.isCancelled()) throw new java.util.concurrent.CancellationException("Agent turn cancelled");
            if (deadline != null && Instant.now().isAfter(deadline) || turn != null && turn.remainingRagMillis() == 0L) {
                stopReason = "TIMED_OUT";
                degraded = true;
                return complete(callId, normalizedArgs, start, stopReason, List.of(), "Retrieval deadline elapsed");
            }
            degraded |= retrieval.degraded();
            failedChannels = retrieval.failedChannels();
            Map<String, YaoguangHitVO> unique = new LinkedHashMap<>();
            for (YaoguangHitVO hit : retrieval.hits()) {
                String identity = identity(hit);
                if (hit.chunkId() == null || hit.chunkId().isBlank() || hit.excerpt() == null || hit.excerpt().isBlank()) continue;
                if (collectedHits.stream().anyMatch(existing -> identity(existing).equals(identity))) continue;
                // UTF-8 byte length is a conservative upper bound for the supported byte-tokenized model routes.
                int estimate = hit.excerpt().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                if (turn != null && !turn.reserveEvidence(estimate)) {
                    stopReason = "BUDGET_EXHAUSTED";
                    break;
                }
                int index = turn == null ? collectedHits.size() + unique.size() + 1 : turn.citationIndex(identity);
                unique.putIfAbsent(identity, hit.withCitationIndex(index));
            }
            List<YaoguangHitVO> accepted = List.copyOf(unique.values());
            collectedHits.addAll(accepted);
            if (accepted.isEmpty()) noProgress++; else noProgress = 0;
            String status = retrieval.hits().isEmpty()
                    ? (retrieval.degraded() ? "RETRIEVAL_FAILED" : "NO_EVIDENCE")
                    : accepted.isEmpty() ? "NO_NEW_EVIDENCE" : "OK";
            if (!"BUDGET_EXHAUSTED".equals(stopReason))
                stopReason = "OK".equals(status) ? "COMPLETED" : status;
            String result = complete(callId, normalizedArgs, start, status, accepted, "");
            queryCache.put(key, result);
            return result;
        } catch (CommonException failed) {
            degraded = true;
            String code = failed.getStatus();
            stopReason = "RAG_ACCESS_DENIED".equals(code) || "RAG_USER_AUTHORIZATION_REQUIRED".equals(code)
                    ? "ACCESS_DENIED" : "RETRIEVAL_FAILED";
            if ("ACCESS_DENIED".equals(stopReason)) {
                collectedHits.clear();
                queryCache.clear();
                noProgress = 2;
            }
            return complete(callId, normalizedArgs, start, stopReason, List.of(),
                    "Retrieval failed. Do not represent this as evidence absence or widen the authorized scope.");
        }
    }

    private String targetKey() {
        return pinnedKbIds.isEmpty() ? "yaoguang-workspace" : String.join(",", pinnedKbIds);
    }

    private static String identity(YaoguangHitVO hit) {
        return hit.kbId() + ":" + hit.documentId() + ":" + hit.documentRevisionId() + ":" + hit.chunkId();
    }

    private String complete(String callId, String args, long start, String status, List<YaoguangHitVO> hits, String message) {
        long latency = System.currentTimeMillis() - start;
        if (turn != null) turn.recordRagStatus(status, degraded);
        traces.add(new ToolCallTraceVO(TOOL_NAME, args, hits.size(), latency, status));
        TianjiAgentToolTraceVO trace = new TianjiAgentToolTraceVO(callId, "RAG", TOOL_NAME, targetKey(),
                owningRunId, parentRunId, depth, args, message, hits.size(), latency, status, List.of());
        richTraces.add(trace);
        if (!observer.isCancelled() && (turn == null || turn.remainingRagMillis() > 0L))
            observer.onToolCallFinished(trace);
        List<Map<String, Object>> compact = new ArrayList<>();
        for (YaoguangHitVO hit : hits) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("chunkId", hit.chunkId()); row.put("kbId", hit.kbId()); row.put("title", hit.title());
            row.put("excerpt", hit.excerpt()); row.put("documentRevisionId", hit.documentRevisionId());
            row.put("sourceHash", hit.sourceHash()); row.put("citationIndex", hit.citationIndex());
            compact.add(row);
        }
        try {
            return objectMapper.writeValueAsString(Map.of("status", status, "searchMode", policy.searchMode(),
                    "hitCount", hits.size(), "hits", compact, "message", message,
                    "degraded", degraded, "failedChannels", failedChannels));
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("Cannot encode retrieval result", failure);
        }
    }

    public TianjiRagExecutionVO report() {
        if (turn != null) return turn.ragReport(policy, rounds, stopReason, degraded);
        String effective = "AUTO".equals(policy.orchestrationMode())
                ? (rounds > 1 ? "AGENTIC" : "WORKFLOW") : policy.orchestrationMode();
        return new TianjiRagExecutionVO(policy.orchestrationMode(), effective, policy.searchMode(), rounds,
                turn == null ? rounds : turn.ragToolCalls(), stopReason, degraded);
    }

    public List<YaoguangHitVO> citedBy(String answer) {
        int count = turn == null ? collectedHits.size() : turn.citationCount();
        java.util.Set<Integer> cited = new java.util.HashSet<>(RagAnswerService.citedIndices(answer, count));
        return citations().stream().filter(hit -> answer != null &&
                (hit.citationIndex() != null && cited.contains(hit.citationIndex() - 1)
                        || answer.contains(hit.chunkId())
                        || hit.title() != null && !hit.title().isBlank() && answer.contains(hit.title()))).toList();
    }

    public List<ToolCallTraceVO> traces() {
        return List.copyOf(traces);
    }

    public List<TianjiAgentToolTraceVO> richTraces() {
        return List.copyOf(richTraces);
    }

    public List<YaoguangHitVO> citations() {
        Map<String, YaoguangHitVO> unique = new LinkedHashMap<>();
        for (YaoguangHitVO hit : collectedHits) {
            String key = identity(hit);
            unique.putIfAbsent(key, hit);
        }
        return List.copyOf(unique.values());
    }

    private String quote(String text) {
        try {
            return objectMapper.writeValueAsString(text);
        } catch (Exception ex) {
            return "\"\"";
        }
    }


}
