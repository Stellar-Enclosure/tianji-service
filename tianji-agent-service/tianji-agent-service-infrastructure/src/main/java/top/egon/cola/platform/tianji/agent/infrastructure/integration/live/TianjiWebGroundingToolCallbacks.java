package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;


import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO.TianjiAgentStreamObserver;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.YaoguangHitVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.YuhengCapabilitiesHttpClient.GroundingResultVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.YuhengCapabilitiesHttpClient.WebSourceVO;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Spring AI {@link ToolCallback} implementations for {@code web_search} (Gemini native Google Search)
 * and {@code web_read} (Gemini native URL Context), emitting live {@code WEB_SEARCH}/{@code WEB_READ}
 * traces, web citations, and Google's required {@code searchEntryPointHtml}.
 */
@Slf4j
public final class TianjiWebGroundingToolCallbacks {

    public static final String TOOL_WEB_SEARCH = "web_search";
    public static final String TOOL_WEB_READ = "web_read";

    private static final String SEARCH_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "query": {
                  "type": "string",
                  "description": "Search query for public web facts, news, documentation, or real-time information"
                }
              },
              "required": ["query"]
            }
            """;

    private static final String READ_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "url": {
                  "type": "string",
                  "description": "Public HTTPS URL to read and summarize"
                },
                "question": {
                  "type": "string",
                  "description": "Specific question or extraction focus for the URL"
                }
              },
              "required": ["url"]
            }
            """;

    private final YuhengCapabilitiesHttpClient yuhengClient;
    private final ObjectMapper objectMapper;
    private final TrustedAgentActor actor;
    private final String modelName;
    private final String runId;
    @Nullable
    private final String parentRunId;
    private final int depth;
    private final TianjiAgentStreamObserver observer;

    private final List<TianjiAgentToolTraceVO> traces = new CopyOnWriteArrayList<>();
    private final List<YaoguangHitVO> citations = new CopyOnWriteArrayList<>();
    private final AtomicReference<String> searchEntryPointHtmlRef = new AtomicReference<>();

    public TianjiWebGroundingToolCallbacks(
            YuhengCapabilitiesHttpClient yuhengClient,
            ObjectMapper objectMapper,
            TrustedAgentActor actor,
            String modelName,
            String runId,
            @Nullable String parentRunId,
            int depth,
            TianjiAgentStreamObserver observer) {
        this.yuhengClient = yuhengClient;
        this.objectMapper = objectMapper;
        this.actor = actor;
        this.modelName = modelName;
        this.runId = runId;
        this.parentRunId = parentRunId;
        this.depth = depth;
        this.observer = observer;
    }

    public List<ToolCallback> callbacks() {
        return List.of(new SearchTool(), new ReadUrlTool());
    }

    public List<TianjiAgentToolTraceVO> traces() {
        return List.copyOf(traces);
    }

    public List<YaoguangHitVO> citations() {
        return List.copyOf(citations);
    }

    @Nullable
    public String searchEntryPointHtml() {
        return searchEntryPointHtmlRef.get();
    }

    private final class SearchTool implements ToolCallback {

        @Override
        public ToolDefinition getToolDefinition() {
            return ToolDefinition.builder()
                    .name(TOOL_WEB_SEARCH)
                    .description("Search the live public web via Google Search Grounding for up-to-date facts, external documentation, or real-time events.")
                    .inputSchema(SEARCH_SCHEMA)
                    .build();
        }

        @Override
        public String call(String toolInput) {
            return invokeGrounding("WEB_SEARCH", TOOL_WEB_SEARCH, YuhengCapabilitiesHttpClient.MODE_SEARCH, toolInput);
        }
    }

    private final class ReadUrlTool implements ToolCallback {

        @Override
        public ToolDefinition getToolDefinition() {
            return ToolDefinition.builder()
                    .name(TOOL_WEB_READ)
                    .description("Read and extract information from a specific public HTTPS web page URL.")
                    .inputSchema(READ_SCHEMA)
                    .build();
        }

        @Override
        public String call(String toolInput) {
            return invokeGrounding("WEB_READ", TOOL_WEB_READ, YuhengCapabilitiesHttpClient.MODE_URL_CONTEXT, toolInput);
        }
    }

    private String invokeGrounding(String traceKind, String toolName, String mode, String toolInput) {
        long start = System.currentTimeMillis();
        String callId = "ground-" + UUID.randomUUID().toString().substring(0, 12);
        String safeArgs = toolInput == null || toolInput.isBlank() ? "{}" : toolInput;
        String targetKey = mode;
        String query = "";
        List<String> urls = List.of();
        try {
            JsonNode args = objectMapper.readTree(safeArgs);
            if (YuhengCapabilitiesHttpClient.MODE_URL_CONTEXT.equals(mode)) {
                String url = args.path("url").asText("").trim();
                String question = args.path("question").asText("").trim();
                urls = url.isEmpty() ? List.of() : List.of(url);
                targetKey = url.isEmpty() ? "URL_CONTEXT" : url;
                query = question.isEmpty() ? ("Read and summarize key information from " + url) : question;
            } else {
                query = args.path("query").asText("").trim();
                targetKey = query.isEmpty() ? "GOOGLE_SEARCH" : (query.length() <= 60 ? query : query.substring(0, 60));
            }
        } catch (Exception ignored) {
            query = safeArgs;
        }

        observer.onToolCallStarted(new TianjiAgentToolTraceVO(
                callId, traceKind, toolName, targetKey, runId, parentRunId, depth, safeArgs,
                null, 0, 0L, "RUNNING", List.of()));

        try {
            GroundingResultVO result = yuhengClient.executeGrounding(
                    actor.tenantId(),
                    actor.tenantId() + ":" + actor.subjectId(),
                    mode,
                    query,
                    urls,
                    modelName);

            if (result.searchEntryPointHtml() != null && !result.searchEntryPointHtml().isBlank()) {
                searchEntryPointHtmlRef.compareAndSet(null, result.searchEntryPointHtml());
                observer.onGroundingEntryPoint(result.searchEntryPointHtml());
            }

            int idx = 0;
            List<Map<String, Object>> sourceSummaries = new ArrayList<>();
            for (WebSourceVO src : result.sources()) {
                idx++;
                YaoguangHitVO webHit = YaoguangHitVO.webSource(
                        "web-" + callId + "-" + idx,
                        src.title(),
                        src.uri(),
                        src.domain(),
                        src.snippet(),
                        Math.max(0.5d, 1.0d - (idx - 1) * 0.08d));
                citations.add(webHit);
                observer.onCitation(webHit);
                sourceSummaries.add(Map.of(
                        "title", src.title(),
                        "uri", src.uri(),
                        "domain", src.domain()));
            }

            long latency = System.currentTimeMillis() - start;
            String summary = result.sources().isEmpty()
                    ? "Completed grounding query"
                    : ("Grounded with " + result.sources().size() + " web source(s)");
            TianjiAgentToolTraceVO finished = new TianjiAgentToolTraceVO(
                    callId, traceKind, toolName, targetKey, runId, parentRunId, depth, safeArgs,
                    summary, result.sources().size(), latency, "SUCCEEDED", List.of());
            traces.add(finished);
            observer.onToolCallFinished(finished);

            Map<String, Object> responseMap = new LinkedHashMap<>();
            responseMap.put("answer", result.answer());
            responseMap.put("sources", sourceSummaries);
            responseMap.put("webSearchQueries", result.webSearchQueries());
            return objectMapper.writeValueAsString(responseMap);
        } catch (Exception ex) {
            long latency = System.currentTimeMillis() - start;
            String errMsg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            TianjiAgentToolTraceVO failed = new TianjiAgentToolTraceVO(
                    callId, traceKind, toolName, targetKey, runId, parentRunId, depth, safeArgs,
                    errMsg, 0, latency, "FAILED", List.of());
            traces.add(failed);
            observer.onToolCallFinished(failed);
            return "{\"error\":\"Grounding request failed: " + errMsg.replace("\"", "'") + "\"}";
        }
    }
}
