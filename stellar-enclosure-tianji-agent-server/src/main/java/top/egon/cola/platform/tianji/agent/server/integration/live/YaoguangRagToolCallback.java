package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiAgentToolTraceVO.TianjiAgentStreamObserver;
import top.egon.cola.platform.tianji.agent.server.integration.live.YaoguangKnowledgeHttpClient.YaoguangHitVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.YaoguangKnowledgeHttpClient.YaoguangRetrievalResultVO;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Spring AI {@link ToolCallback} exposed to Google ADK via {@code agent-flow-starter}'s
 * {@code SpringAiToolAdapter}. Executes permission-scoped hybrid retrieval in Yaoguang and
 * records structured tool traces and citations for the calling Agent run.
 */
@Slf4j
public class YaoguangRagToolCallback implements ToolCallback {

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
                  "description": "Maximum number of knowledge passages to return (1 to 10).",
                  "minimum": 1,
                  "maximum": 10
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
        this.defaultTopK = Math.max(1, Math.min(10, defaultTopK));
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

    @Override
    public String call(String toolInput) {
        long start = System.currentTimeMillis();
        String callId = "rag-" + UUID.randomUUID().toString().substring(0, 8);
        String query = "";
        int topK = defaultTopK;
        try {
            if (toolInput != null && !toolInput.isBlank()) {
                JsonNode args = objectMapper.readTree(toolInput);
                query = args.path("query").asText("").trim();
                if (args.has("topK") && args.path("topK").isInt()) {
                    topK = Math.max(1, Math.min(10, args.path("topK").asInt()));
                }
            }
        } catch (Exception ex) {
            query = toolInput == null ? "" : toolInput.trim();
        }
        String rawArgs = toolInput == null ? "{}" : toolInput;
        String targetKey = pinnedKbIds.isEmpty() ? "yaoguang-workspace" : String.join(",", pinnedKbIds);
        observer.onToolCallStarted(new TianjiAgentToolTraceVO(
                callId, "RAG", TOOL_NAME, targetKey, owningRunId, parentRunId, depth,
                rawArgs, null, 0, 0L, "RUNNING", List.of()));

        if (query.isBlank()) {
            long latency = System.currentTimeMillis() - start;
            traces.add(new ToolCallTraceVO(TOOL_NAME, rawArgs, 0, latency, "EMPTY_QUERY"));
            TianjiAgentToolTraceVO emptyTrace = new TianjiAgentToolTraceVO(
                    callId, "RAG", TOOL_NAME, targetKey, owningRunId, parentRunId, depth,
                    rawArgs, "query is empty", 0, latency, "EMPTY_QUERY", List.of());
            richTraces.add(emptyTrace);
            observer.onToolCallFinished(emptyTrace);
            return "{\"hits\":[],\"message\":\"query is empty\"}";
        }

        YaoguangRetrievalResultVO retrieval = knowledgeClient.retrieve(tenantId, query, pinnedKbIds, topK, "HYBRID");
        collectedHits.addAll(retrieval.hits());
        for (YaoguangHitVO hit : retrieval.hits()) {
            observer.onCitation(hit);
        }
        long latencyMs = System.currentTimeMillis() - start;
        String normalizedArgs = "{\"query\":" + quote(query) + ",\"topK\":" + topK + "}";
        traces.add(new ToolCallTraceVO(TOOL_NAME, normalizedArgs, retrieval.hits().size(), latencyMs, "OK"));
        TianjiAgentToolTraceVO okTrace = new TianjiAgentToolTraceVO(
                callId,
                "RAG",
                TOOL_NAME,
                targetKey,
                owningRunId,
                parentRunId,
                depth,
                normalizedArgs,
                "命中 " + retrieval.hits().size() + " 条知识库片段",
                retrieval.hits().size(),
                latencyMs,
                "OK",
                List.of());
        richTraces.add(okTrace);
        observer.onToolCallFinished(okTrace);

        try {
            List<Map<String, Object>> compactHits = new ArrayList<>();
            for (YaoguangHitVO hit : retrieval.hits()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("chunkId", hit.chunkId());
                row.put("kbName", hit.kbName());
                row.put("title", hit.title());
                row.put("fileName", hit.fileName());
                row.put("headingPath", hit.headingPath());
                row.put("score", hit.score());
                row.put("excerpt", hit.excerpt());
                compactHits.add(row);
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("query", query);
            result.put("searchMode", retrieval.searchMode());
            result.put("hitCount", compactHits.size());
            result.put("hits", compactHits);
            return objectMapper.writeValueAsString(result);
        } catch (Exception ex) {
            log.warn("Failed to serialize Yaoguang tool response: {}", ex.getMessage());
            return "{\"hits\":[]}";
        }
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
            String key = (hit.chunkId() == null || hit.chunkId().isBlank())
                    ? hit.documentId() + ":" + hit.title()
                    : hit.chunkId();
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

    public record ToolCallTraceVO(
            String toolName,
            String argumentsJson,
            int hitCount,
            long latencyMs,
            String status) {
    }
}
