package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.events.Event;
import com.google.genai.types.Content;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.lang.Nullable;
import reactor.core.publisher.Flux;
import top.egon.cola.component.agentflow.config.AgentConfigDTO;
import top.egon.cola.component.agentflow.config.AgentFlowConfigDTO;
import top.egon.cola.component.agentflow.runtime.AgentFlowFactory;
import top.egon.cola.platform.tianji.agent.domain.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.domain.ClaimedAgentRun;
import top.egon.cola.platform.tianji.agent.domain.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentLedgerService;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianshuSiCatalogHttpClient.ResolvedSiAgentVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianshuSiCatalogHttpClient.SiAgentSummaryVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.YaoguangKnowledgeHttpClient.YaoguangHitVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.YaoguangKnowledgeHttpClient.YaoguangKnowledgeBaseVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.YaoguangRagToolCallback.ToolCallTraceVO;
import top.egon.cola.platform.tianji.contract.agent.AgentDefinitionSpecDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;
import top.egon.cola.platform.tianji.contract.agent.AgentExecutionResult;
import top.egon.cola.platform.tianji.contract.agent.AgentInputDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentRunDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentRunStatusEnum;
import top.egon.cola.platform.tianji.contract.agent.AgentUsageDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentUsageKindEnum;
import top.egon.cola.platform.tianji.contract.agent.DefinitionDependenciesDTO;
import top.egon.cola.platform.tianji.contract.agent.ExecutionPolicyDTO;
import top.egon.cola.platform.tianji.contract.agent.GetAgentRunQuery;
import top.egon.cola.platform.tianji.contract.agent.StartAgentRunCommand;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Executes published Tianshu SI Agents through {@code agent-flow-starter} (Google ADK
 * {@link AgentFlowFactory} + {@code AgentFlowInMemoryRunner}), backed by Yuheng LLM Gateway
 * ({@code YuhengSpringAiChatModel}) and Yaoguang hybrid RAG tool calling, while durably
 * recording every run in Tianji's {@link AgentLedgerService}.
 */
@Slf4j
public class TianjiSiAgentFlowExecutionService {

    private static final String RUN_MODEL_BEAN = "yuhengRunChatModel";
    private static final String LEDGER_WORKER_OWNER = "tianji-si-agent-flow";

    private final TianshuSiCatalogHttpClient tianshuClient;
    private final YaoguangKnowledgeHttpClient yaoguangClient;
    private final ChatModel yuhengChatModel;
    private final AgentFlowFactory agentFlowFactory;
    @Nullable
    private final AgentLedgerService ledger;
    private final TianjiIntegratedRuntimeProperties properties;
    private final ObjectMapper objectMapper;

    public TianjiSiAgentFlowExecutionService(
            TianshuSiCatalogHttpClient tianshuClient,
            YaoguangKnowledgeHttpClient yaoguangClient,
            ChatModel yuhengChatModel,
            AgentFlowFactory agentFlowFactory,
            @Nullable AgentLedgerService ledger,
            TianjiIntegratedRuntimeProperties properties,
            ObjectMapper objectMapper) {
        this.tianshuClient = Objects.requireNonNull(tianshuClient, "tianshuClient");
        this.yaoguangClient = Objects.requireNonNull(yaoguangClient, "yaoguangClient");
        this.yuhengChatModel = Objects.requireNonNull(yuhengChatModel, "yuhengChatModel");
        this.agentFlowFactory = Objects.requireNonNull(agentFlowFactory, "agentFlowFactory");
        this.ledger = ledger;
        this.properties = Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    public List<SiAgentSummaryVO> listPublishedAgents(long tenantId) {
        return tianshuClient.listPublishedAgents(tenantId);
    }

    public List<YaoguangKnowledgeBaseVO> listKnowledgeBases(long tenantId) {
        return yaoguangClient.listKnowledgeBases(tenantId);
    }

    public SiAgentExecutionResultVO execute(TrustedAgentActor actor, ExecuteSiAgentCommand command) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(command, "command");
        if (command.agentKey() == null || command.agentKey().isBlank()) {
            throw new IllegalArgumentException("agentKey is required");
        }
        String userPrompt = resolveUserPrompt(command);
        if (userPrompt.isBlank()) {
            throw new IllegalArgumentException("prompt or input is required");
        }

        long startMs = System.currentTimeMillis();
        ResolvedSiAgentVO resolved = tianshuClient.resolveAgentBundle(actor.tenantId(), command.agentKey().trim(), command.version())
                .orElseThrow(() -> new AgentLedgerException(AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                        "Published Tianshu SI Agent not found: " + command.agentKey()));

        String modelName = enforceAllowedModel(resolved.agent().modelKey());
        boolean enableRag = command.enableRag() != null ? command.enableRag() : resolved.agent().ragEnabled();
        List<String> kbIds = command.kbIds() == null ? List.of() : command.kbIds().stream()
                .filter(id -> id != null && !id.isBlank())
                .map(String::trim)
                .toList();
        int topK = command.topK() != null && command.topK() > 0 ? Math.min(10, command.topK()) : properties.getDefaultTopK();

        ClaimedAgentRun claimed = beginLedgerRun(actor, resolved, modelName, userPrompt, command);
        String runId = claimed != null ? claimed.run().runId() : UUID.randomUUID().toString();

        YaoguangRagToolCallback ragTool = enableRag
                ? new YaoguangRagToolCallback(yaoguangClient, objectMapper, actor.tenantId(), kbIds, topK)
                : null;
        List<ToolCallback> tools = ragTool != null ? List.of(ragTool) : List.of();

        String systemInstruction = buildExecutionInstruction(resolved, enableRag);
        String sanitizedAgentName = sanitizeAdkName(resolved.agent().resourceKey());
        String flowId = "tianji-si-" + sanitizedAgentName + "-" + UUID.randomUUID().toString().substring(0, 8);

        ChatModel runChatModel = new RunScopedToolChatModel(
                yuhengChatModel,
                DefaultToolCallingChatOptions.builder()
                        .model(modelName)
                        .temperature(resolved.temperature())
                        .maxTokens(resolved.maxTokens())
                        .toolCallbacks(tools)
                        .build()
        );

        AgentConfigDTO leaf = new AgentConfigDTO(
                sanitizedAgentName,
                truncate(resolved.agent().description().isBlank() ? resolved.agent().displayName() : resolved.agent().description(), 512),
                truncate(systemInstruction, 31_000),
                null
        );
        AgentFlowConfigDTO flowConfig = new AgentFlowConfigDTO(
                RUN_MODEL_BEAN,
                modelName,
                sanitizedAgentName,
                List.of(leaf),
                List.of()
        );

        AgentFlowFactory.AgentFlowCompilationBO compiled = null;
        try {
            compiled = agentFlowFactory.create(flowId, flowConfig, Map.of(RUN_MODEL_BEAN, runChatModel));
            var runner = compiled.runner();
            String userId = actor.subjectId();
            var session = runner.sessionService().createSession(flowId, userId).blockingGet();
            if (session == null) {
                throw new IllegalStateException("Agent Flow session creation returned null");
            }
            Content userContent = Content.fromParts(Part.fromText(userPrompt));
            long timeoutMs = Math.max(5_000L, properties.getExecutionTimeout().toMillis());
            List<Event> events = runner.runAsync(userId, session.id(), userContent)
                    .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .toList()
                    .blockingGet();

            String answer = extractFinalAnswer(events);
            TokenAccumulator tokens = extractUsage(events);
            List<ToolCallTraceVO> toolTraces = ragTool != null ? ragTool.traces() : List.of();
            List<YaoguangHitVO> citations = ragTool != null ? ragTool.citations() : List.of();
            long durationMs = System.currentTimeMillis() - startMs;

            Map<String, Object> outputMap = buildOutputMap(resolved, modelName, answer, toolTraces, citations, durationMs);
            AgentUsageDTO usage = tokens.toUsageDto();

            if (claimed != null && ledger != null) {
                ledger.finish(actor, claimed.lease(), claimed.run().revision(), new AgentExecutionResult(
                        runId,
                        AgentRunStatusEnum.COMPLETED,
                        outputMap,
                        null,
                        "v1",
                        usage,
                        null,
                        "NONE"
                ));
            }

            return new SiAgentExecutionResultVO(
                    runId,
                    AgentRunStatusEnum.COMPLETED.name(),
                    resolved.agent().resourceKey(),
                    resolved.agent().displayName(),
                    resolved.agent().version(),
                    resolved.agent().contentSha256(),
                    modelName,
                    "agent-flow-starter",
                    answer,
                    toolTraces,
                    citations,
                    new TokenUsageVO(tokens.inputTokens, tokens.outputTokens, tokens.totalTokens),
                    durationMs
            );
        } catch (RuntimeException failure) {
            log.warn("SI Agent Flow execution failed runId={} agentKey={} model={} errorType={} msg={}",
                    runId, resolved.agent().resourceKey(), modelName, failure.getClass().getSimpleName(), failure.getMessage());
            if (claimed != null && ledger != null) {
                try {
                    ledger.finish(actor, claimed.lease(), claimed.run().revision(), new AgentExecutionResult(
                            runId,
                            AgentRunStatusEnum.FAILED,
                            Map.of("error", safeErrorMessage(failure)),
                            null,
                            "v1",
                            null,
                            AgentErrorCodeEnum.TIANJI_DEPENDENCY_UNAVAILABLE.name(),
                            "NONE"
                    ));
                } catch (Exception finishEx) {
                    log.debug("Failed to record terminal FAILED state for runId={}: {}", runId, finishEx.getMessage());
                }
            }
            throw failure;
        } finally {
            if (compiled != null) {
                try {
                    compiled.runner().close().blockingAwait();
                } catch (Exception closeEx) {
                    log.debug("Closing AgentFlowInMemoryRunner failed: {}", closeEx.getMessage());
                }
            }
        }
    }

    private ClaimedAgentRun beginLedgerRun(
            TrustedAgentActor actor,
            ResolvedSiAgentVO resolved,
            String modelName,
            String userPrompt,
            ExecuteSiAgentCommand command) {
        if (ledger == null) {
            return null;
        }
        String defKey = resolved.agent().resourceKey();
        long defVersion = Math.max(1L, resolved.agent().version());
        try {
            AgentDefinitionSpecDTO spec = new AgentDefinitionSpecDTO(
                    defKey,
                    defVersion,
                    "CONFIG",
                    null,
                    "v1",
                    "v1",
                    new DefinitionDependenciesDTO(List.of(), List.of(), List.of(), "yuheng:" + modelName, "tianshu-si-v1"),
                    new ExecutionPolicyDTO(
                            Duration.ofMinutes(3),
                            Duration.ofSeconds(60),
                            Duration.ofSeconds(30),
                            8,
                            8,
                            128_000L,
                            8_192L,
                            null,
                            null,
                            1,
                            Set.of(),
                            null,
                            null
                    ),
                    Map.of(
                            "source", "tianshu-si",
                            "modelName", modelName,
                            "contentSha256", resolved.agent().contentSha256()
                    )
            );
            try {
                ledger.publish(actor, spec);
            } catch (AgentLedgerException conflict) {
                if (conflict.code() != AgentErrorCodeEnum.TIANJI_DEFINITION_VERSION_CONFLICT) {
                    throw conflict;
                }
            }
            Map<String, Object> taskData = new LinkedHashMap<>();
            if (command.input() != null) {
                taskData.putAll(command.input());
            }
            taskData.put("agentKey", defKey);
            taskData.put("modelName", modelName);
            String idempotencyKey = "si-exec-" + UUID.randomUUID();
            AgentRunDTO queued = ledger.start(actor, new StartAgentRunCommand(
                    defKey,
                    defVersion,
                    null,
                    idempotencyKey,
                    command.businessKey(),
                    command.correlationId(),
                    new AgentInputDTO(truncate(userPrompt, 16_000), List.of(), taskData),
                    null
            ));
            return ledger.claim(actor, new GetAgentRunQuery(queued.runId()), queued.revision(),
                    LEDGER_WORKER_OWNER, Duration.ofMinutes(3));
        } catch (Exception ex) {
            log.warn("Unable to persist durable AgentLedger run for agentKey={}: {}", defKey, ex.getMessage());
            return null;
        }
    }

    private String enforceAllowedModel(String requested) {
        String candidate = (requested == null || requested.isBlank()) ? properties.getDefaultModel() : requested.trim();
        List<String> allowed = properties.getAllowedModels();
        if (allowed != null && !allowed.isEmpty() && !allowed.contains(candidate)) {
            throw new IllegalArgumentException("Model '" + candidate + "' is not permitted; allowed models: " + allowed);
        }
        return candidate;
    }

    private String resolveUserPrompt(ExecuteSiAgentCommand command) {
        if (command.prompt() != null && !command.prompt().isBlank()) {
            return command.prompt().trim();
        }
        if (command.input() != null && !command.input().isEmpty()) {
            Object q = command.input().get("prompt");
            if (q == null) {
                q = command.input().get("question");
            }
            if (q == null) {
                q = command.input().get("query");
            }
            if (q == null) {
                q = command.input().get("message");
            }
            if (q instanceof String s && !s.isBlank()) {
                return s.trim();
            }
            try {
                return objectMapper.writeValueAsString(command.input());
            } catch (Exception ex) {
                return command.input().toString();
            }
        }
        return "";
    }

    private static String buildExecutionInstruction(ResolvedSiAgentVO resolved, boolean enableRag) {
        StringBuilder sb = new StringBuilder(resolved.composedSystemInstruction());
        if (enableRag) {
            sb.append("\n\nWhen the user asks about Stellar Enclosure specifications, error codes, architecture, "
                    + "policies, or operational procedures, ALWAYS call the `")
                    .append(YaoguangRagToolCallback.TOOL_NAME)
                    .append("` tool first and cite the retrieved document titles or chunkIds in your answer.");
        }
        return sb.toString();
    }

    private static String extractFinalAnswer(List<Event> events) {
        String lastText = "";
        for (Event event : events) {
            if (event == null || event.content().isEmpty()) {
                continue;
            }
            Content content = event.content().get();
            if (content.parts().isEmpty()) {
                continue;
            }
            StringBuilder text = new StringBuilder();
            for (Part part : content.parts().get()) {
                if (part != null && part.text().isPresent() && !part.text().get().isBlank()) {
                    text.append(part.text().get());
                }
            }
            if (!text.isEmpty()) {
                lastText = text.toString().trim();
            }
        }
        return lastText;
    }

    private static TokenAccumulator extractUsage(List<Event> events) {
        TokenAccumulator acc = new TokenAccumulator();
        for (Event event : events) {
            if (event == null || event.usageMetadata().isEmpty()) {
                continue;
            }
            GenerateContentResponseUsageMetadata meta = event.usageMetadata().get();
            meta.promptTokenCount().ifPresent(v -> acc.inputTokens += Math.max(0, v));
            meta.candidatesTokenCount().ifPresent(v -> acc.outputTokens += Math.max(0, v));
            meta.totalTokenCount().ifPresent(v -> acc.totalTokens += Math.max(0, v));
        }
        if (acc.totalTokens == 0L && (acc.inputTokens > 0L || acc.outputTokens > 0L)) {
            acc.totalTokens = acc.inputTokens + acc.outputTokens;
        }
        return acc;
    }

    private Map<String, Object> buildOutputMap(
            ResolvedSiAgentVO resolved,
            String modelName,
            String answer,
            List<ToolCallTraceVO> toolTraces,
            List<YaoguangHitVO> citations,
            long durationMs) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("answer", answer);
        out.put("agentKey", resolved.agent().resourceKey());
        out.put("agentVersion", resolved.agent().version());
        out.put("modelName", modelName);
        out.put("engine", "agent-flow-starter");
        out.put("durationMs", durationMs);
        List<Map<String, Object>> traceMaps = new ArrayList<>();
        for (ToolCallTraceVO t : toolTraces) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("toolName", t.toolName());
            m.put("argumentsJson", t.argumentsJson());
            m.put("hitCount", t.hitCount());
            m.put("latencyMs", t.latencyMs());
            m.put("status", t.status());
            traceMaps.add(m);
        }
        out.put("toolCalls", traceMaps);
        List<Map<String, Object>> citationMaps = new ArrayList<>();
        for (YaoguangHitVO c : citations) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kbId", c.kbId());
            m.put("kbName", c.kbName());
            m.put("chunkId", c.chunkId());
            m.put("title", c.title());
            m.put("fileName", c.fileName());
            m.put("score", c.score());
            m.put("excerpt", truncate(c.excerpt(), 400));
            citationMaps.add(m);
        }
        out.put("citations", citationMaps);
        return out;
    }

    private static String sanitizeAdkName(String key) {
        String cleaned = key.replaceAll("[^a-zA-Z0-9_]", "_");
        if (cleaned.isEmpty() || !Character.isLetter(cleaned.charAt(0)) && cleaned.charAt(0) != '_') {
            cleaned = "agent_" + cleaned;
        }
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned.toLowerCase(Locale.ROOT);
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private static String safeErrorMessage(Throwable failure) {
        String msg = failure.getMessage();
        return msg == null || msg.isBlank() ? failure.getClass().getSimpleName() : truncate(msg, 500);
    }

    private static final class TokenAccumulator {
        long inputTokens;
        long outputTokens;
        long totalTokens;

        AgentUsageDTO toUsageDto() {
            if (inputTokens == 0L && outputTokens == 0L && totalTokens == 0L) {
                return new AgentUsageDTO(AgentUsageKindEnum.UNKNOWN, null, null, null, null, null, null);
            }
            return new AgentUsageDTO(AgentUsageKindEnum.ACTUAL, inputTokens, outputTokens, totalTokens, null, null, null);
        }
    }

    private static final class RunScopedToolChatModel implements ChatModel {
        private final ChatModel delegate;
        private final ChatOptions defaultOptions;

        private RunScopedToolChatModel(ChatModel delegate, ChatOptions defaultOptions) {
            this.delegate = delegate;
            this.defaultOptions = defaultOptions;
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            return delegate.call(prompt);
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return delegate.stream(prompt);
        }

        @Override
        public ChatOptions getOptions() {
            return defaultOptions;
        }
    }

    public record ExecuteSiAgentCommand(
            String agentKey,
            Long version,
            String prompt,
            Map<String, Object> input,
            List<String> kbIds,
            Boolean enableRag,
            Integer topK,
            String businessKey,
            String correlationId) {
    }

    public record TokenUsageVO(long inputTokens, long outputTokens, long totalTokens) {
    }

    public record SiAgentExecutionResultVO(
            String runId,
            String status,
            String agentKey,
            String agentDisplayName,
            long agentVersion,
            String contentSha256,
            String modelName,
            String engine,
            String answer,
            List<ToolCallTraceVO> toolCalls,
            List<YaoguangHitVO> citations,
            TokenUsageVO usage,
            long durationMs) {
    }
}
