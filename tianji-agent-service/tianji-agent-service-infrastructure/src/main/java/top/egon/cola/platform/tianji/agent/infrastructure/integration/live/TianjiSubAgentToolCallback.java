package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;


import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO.TianjiAgentStreamObserver;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiDelegationExecutionContext.DelegationAdmissionResultVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiSiAgentFlowExecutionService.InteractiveSiAgentCommand;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiSiAgentFlowExecutionService.SiAgentInteractiveExecutionResultVO;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.SiAgentSummaryVO;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.YaoguangHitVO;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Spring AI {@link ToolCallback} implementing Agent-as-Tool ({@code call_agent__<key>}) for
 * Agentic Flow sub-agent collaboration with isolated child toolsets, shared {@link TrustedAgentActor},
 * guardrail enforcement, and durable parent-child Ledger run correlation.
 */
@Slf4j
public class TianjiSubAgentToolCallback implements ToolCallback {

    public static final String TOOL_PREFIX = "call_agent__";

    private static final String INPUT_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "task": {
                  "type": "string",
                  "description": "Specific, self-contained task or question to delegate to this specialist sub-agent."
                },
                "context": {
                  "type": "string",
                  "description": "Optional background context, constraints, or prior findings needed by the sub-agent."
                }
              },
              "required": ["task"]
            }
            """;

    private final SiAgentSummaryVO targetAgent;
    private final ToolDefinition definition;
    private final TianjiSiAgentFlowExecutionService executionService;
    private final TrustedAgentActor actor;
    private final String currentRunId;
    @Nullable
    private final String businessKey;
    private final List<String> kbIds;
    private final int topK;
    private final TianjiDelegationExecutionContext delegationContext;
    private final TianjiAgentStreamObserver observer;
    private final ObjectMapper objectMapper;
    private final List<TianjiAgentToolTraceVO> traces = new CopyOnWriteArrayList<>();
    private final List<YaoguangHitVO> propagatedCitations = new CopyOnWriteArrayList<>();

    public TianjiSubAgentToolCallback(
            SiAgentSummaryVO targetAgent,
            TianjiSiAgentFlowExecutionService executionService,
            TrustedAgentActor actor,
            String currentRunId,
            @Nullable String businessKey,
            List<String> kbIds,
            int topK,
            TianjiDelegationExecutionContext delegationContext,
            @Nullable TianjiAgentStreamObserver observer,
            ObjectMapper objectMapper) {
        this.targetAgent = Objects.requireNonNull(targetAgent, "targetAgent");
        this.executionService = Objects.requireNonNull(executionService, "executionService");
        this.actor = Objects.requireNonNull(actor, "actor");
        this.currentRunId = Objects.requireNonNull(currentRunId, "currentRunId");
        this.businessKey = businessKey;
        this.kbIds = kbIds == null ? List.of() : List.copyOf(kbIds);
        this.topK = topK;
        this.delegationContext = Objects.requireNonNull(delegationContext, "delegationContext");
        this.observer = observer == null ? TianjiAgentStreamObserver.NOOP : observer;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");

        String toolName = buildToolName(targetAgent.resourceKey());
        String desc = targetAgent.description() == null || targetAgent.description().isBlank()
                ? targetAgent.displayName()
                : targetAgent.displayName() + " — " + targetAgent.description();
        this.definition = DefaultToolDefinition.builder()
                .name(toolName)
                .description("Delegate a sub-task to specialist SI Agent '" + targetAgent.resourceKey() + "' (" + desc + ").")
                .inputSchema(INPUT_SCHEMA)
                .build();
    }

    public static String buildToolName(String agentKey) {
        String raw = TOOL_PREFIX + sanitize(agentKey);
        return raw.length() <= 64 ? raw : raw.substring(0, 64);
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return definition;
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return ToolMetadata.builder().returnDirect(false).build();
    }

    @Override
    public String call(String toolInput) {
        long startedMs = System.currentTimeMillis();
        String callId = "sub-" + UUID.randomUUID().toString().substring(0, 8);
        String safeInput = (toolInput == null || toolInput.isBlank()) ? "{}" : toolInput.trim();
        int childDepth = delegationContext.depth() + 1;

        TianjiAgentToolTraceVO startedTrace = new TianjiAgentToolTraceVO(
                callId,
                "SUB_AGENT",
                definition.name(),
                targetAgent.resourceKey(),
                null,
                currentRunId,
                childDepth,
                safeInput,
                null,
                0,
                0L,
                "RUNNING",
                List.of());
        observer.onToolCallStarted(startedTrace);

        String task = "";
        String extraContext = "";
        try {
            JsonNode args = objectMapper.readTree(safeInput);
            task = args.path("task").asText("").trim();
            extraContext = args.path("context").asText("").trim();
        } catch (Exception ex) {
            task = safeInput;
        }
        if (task.isBlank()) {
            return finishGuardrailRejection(callId, safeInput, childDepth, startedMs,
                    "EMPTY_SUB_AGENT_TASK", "Delegated sub-agent task must not be empty.");
        }

        DelegationAdmissionResultVO admission = delegationContext.tryEnterChild(currentRunId, targetAgent.resourceKey());
        if (!admission.allowed() || admission.childContext() == null) {
            String code = admission.reasonCode() == null ? "DELEGATION_REJECTED" : admission.reasonCode();
            String msg = admission.message() == null ? "Sub-agent delegation rejected by guardrail." : admission.message();
            log.info("Sub-agent delegation rejected parentRunId={} target={} depth={} reason={}",
                    currentRunId, targetAgent.resourceKey(), childDepth, code);
            return finishGuardrailRejection(callId, safeInput, childDepth, startedMs, code, msg);
        }

        String childPrompt = extraContext.isBlank()
                ? task
                : task + "\n\n[Context from delegating agent]\n" + extraContext;

        TianjiAgentStreamObserver childObserver = new TianjiAgentStreamObserver() {
            @Override public Object observation() { return observer.observation(); }
            @Override
            public void onRunStarted(String runId, String parentRunId, String agentKey,
                                     String agentDisplayName, long agentVersion, int depth) {
                observer.onRunStarted(runId, parentRunId, agentKey, agentDisplayName, agentVersion, depth);
            }

            @Override
            public void onToolCallStarted(TianjiAgentToolTraceVO started) {
                observer.onToolCallStarted(started);
            }

            @Override
            public void onToolCallFinished(TianjiAgentToolTraceVO finished) {
                observer.onToolCallFinished(finished);
            }

            @Override
            public void onCitation(YaoguangHitVO citation) {
                observer.onCitation(citation);
            }

            @Override
            public boolean isCancelled() {
                return observer.isCancelled();
            }
            // Sub-agent intermediate text does not stream directly into root assistant delta tokens.
        };

        try {
            InteractiveSiAgentCommand childCommand = new InteractiveSiAgentCommand(
                    targetAgent.resourceKey(),
                    targetAgent.version(),
                    childPrompt,
                    List.of(),
                    kbIds,
                    null,
                    topK,
                    businessKey,
                    currentRunId);
            SiAgentInteractiveExecutionResultVO childResult = executionService.executeWithDelegationContext(
                    actor,
                    childCommand,
                    admission.childContext(),
                    childObserver);

            propagatedCitations.addAll(childResult.citations());
            long latencyMs = System.currentTimeMillis() - startedMs;
            TianjiAgentToolTraceVO finished = new TianjiAgentToolTraceVO(
                    callId,
                    "SUB_AGENT",
                    definition.name(),
                    targetAgent.resourceKey(),
                    childResult.runId(),
                    currentRunId,
                    childDepth,
                    safeInput,
                    truncate(childResult.answer(), 500),
                    childResult.citations().size(),
                    latencyMs,
                    "OK",
                    childResult.richToolCalls());
            traces.add(finished);
            observer.onToolCallFinished(finished);

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("status", "COMPLETED");
            response.put("agentKey", targetAgent.resourceKey());
            response.put("agentDisplayName", targetAgent.displayName());
            response.put("childRunId", childResult.runId());
            response.put("answer", childResult.answer());
            response.put("citationCount", childResult.citations().size());
            response.put("citations", childResult.citations().stream().map(citation -> {
                Map<String, Object> source = new LinkedHashMap<>();
                source.put("chunkId", citation.chunkId());
                source.put("title", citation.title());
                source.put("citationIndex", citation.citationIndex());
                return source;
            }).toList());
            return objectMapper.writeValueAsString(response);
        } catch (Exception ex) {
            log.warn("Sub-agent execution failed parentRunId={} target={} errorType={}",
                    currentRunId, targetAgent.resourceKey(), ex.getClass().getSimpleName());
            return finishGuardrailRejection(callId, safeInput, childDepth, startedMs,
                    "SUB_AGENT_EXECUTION_FAILED",
                    "Sub-agent '" + targetAgent.resourceKey() + "' failed; please answer directly with available context.");
        }
    }

    public List<TianjiAgentToolTraceVO> traces() {
        return List.copyOf(traces);
    }

    public List<YaoguangHitVO> propagatedCitations() {
        return List.copyOf(propagatedCitations);
    }

    private String finishGuardrailRejection(
            String callId,
            String safeInput,
            int childDepth,
            long startedMs,
            String code,
            String message) {
        long latencyMs = System.currentTimeMillis() - startedMs;
        TianjiAgentToolTraceVO rejected = new TianjiAgentToolTraceVO(
                callId,
                "SUB_AGENT",
                definition.name(),
                targetAgent.resourceKey(),
                null,
                currentRunId,
                childDepth,
                safeInput,
                truncate(message, 300),
                0,
                latencyMs,
                code,
                List.of());
        traces.add(rejected);
        observer.onToolCallFinished(rejected);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "REJECTED");
        payload.put("reasonCode", code);
        payload.put("agentKey", targetAgent.resourceKey());
        payload.put("message", message + " Answer the user directly using the information you already have.");
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception ignored) {
            return "{\"status\":\"REJECTED\",\"reasonCode\":\"" + code + "\"}";
        }
    }

    private static String sanitize(String value) {
        String cleaned = (value == null ? "" : value).replaceAll("[^a-zA-Z0-9_]", "_").toLowerCase(Locale.ROOT);
        return cleaned.isEmpty() ? "agent" : cleaned;
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max);
    }
}
