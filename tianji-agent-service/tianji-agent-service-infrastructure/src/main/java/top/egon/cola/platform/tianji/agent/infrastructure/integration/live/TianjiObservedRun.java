package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;


import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.ArtifactViewVO;
import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO.TianjiAgentStreamObserver;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.InstallProposalVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiObservationService.TurnVO;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.YaoguangHitVO;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** Per invocation, independent of the response connection and of ADK's internal event storage. */
public final class TianjiObservedRun {
    private static final Set<String> FILE_TOOLS = Set.of("list_directory", "read_file", "write_file", "apply_patch",
            "move_file", "delete_file", "search_files", "get_diff", "create_checkpoint", "restore_checkpoint",
            "package_project", "export_artifact");
    private final TianjiObservationService service;
    private final TurnVO turn;
    private final UUID id;
    private final String root;
    private final String parent;
    private final String agent;
    private final String parentTool;
    private final long start = System.nanoTime();
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicInteger modelStep = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean();
    // This binding only associates the local callback's SSE receipt with its actual synchronous invocation.
    private final ScopedValue<ToolCall> currentTool = ScopedValue.newInstance();
    private volatile Long version;
    private volatile String model;
    private volatile String lastModelCall;

    public TianjiObservedRun(TianjiObservationService service, TurnVO turn, UUID id, @Nullable TianjiObservedRun parent,
                      @Nullable String parentTool, String agent, String prompt, @Nullable String clientMessageId) {
        this.service = service;
        this.turn = turn;
        this.id = id;
        this.root = parent == null ? id.toString() : parent.root;
        this.parent = parent == null ? null : parent.id.toString();
        this.parentTool = parentTool;
        this.agent = agent;
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("userInput", prompt);
        input.put("clientMessageId", clientMessageId);
        service.emit(event("RUN", "START", agent, "RUNNING", null, parentTool), input);
    }

    UUID id() { return id; }

    TianjiObservedRun child(String target, String prompt) {
        return new TianjiObservedRun(service, turn, UUID.randomUUID(), this, currentToolId(), target, prompt, null);
    }

    void context(long agentVersion, String modelName, Map<String, ?> context) {
        version = agentVersion;
        model = modelName;
        point("CONTEXT", "execution_context", context);
    }

    void point(String kind, String name, Map<String, ?> content) {
        service.emit(event(kind, "POINT", name, "SUCCEEDED", null, currentToolId()), content);
    }

    void guard(String name, String status, @Nullable String errorCode, Map<String, ?> content) {
        var node = event("GUARD", "POINT", name, status, null, currentToolId());
        if (errorCode != null) node.put("errorCode", errorCode);
        service.emit(node, content == null ? Map.of() : content);
    }

    void intent(String name, String status, @Nullable String errorCode, Map<String, ?> content) {
        var node = event("INTENT", "POINT", name, status, null, currentToolId());
        if (errorCode != null) node.put("errorCode", errorCode);
        service.emit(node, content == null ? Map.of() : content);
    }

    void circuitBreaker(String name, String errorCode, Map<String, ?> content) {
        var node = event("CIRCUIT_BREAKER", "POINT", name, "REJECTED", null, currentToolId());
        if (errorCode != null) node.put("errorCode", errorCode);
        service.emit(node, content == null ? Map.of() : content);
    }

    void finish(String status, String answer, @Nullable String code) {
        if (!closed.compareAndSet(false, true)) return;
        var node = event("RUN", "END", agent, status, null, parentTool);
        node.put("durationMs", elapsed(start));
        if (code != null) node.put("errorCode", code);
        try {
            service.emit(node, answer == null ? Map.of() : Map.of("answer", answer));
        } catch (RuntimeException ex) {
            closed.set(false);
            throw ex;
        }
    }

    private String currentToolId() {
        return currentTool.isBound() ? currentTool.get().id : parentTool;
    }

    private ObjectNode event(String kind, String phase, String name, String status, String call, String caller) {
        var node = service.event(turn, id.toString(), root, parent, agent, sequence.incrementAndGet(),
                kind, phase, name, status);
        if (model != null) node.put("model", model);
        if (version != null) node.put("agentVersion", version);
        if (call != null) node.put("callId", call);
        if (caller != null) node.put("parentCallId", caller);
        return node;
    }

    private static long elapsed(long since) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since);
    }

    ModelCall model(Prompt prompt) {
        return new ModelCall(prompt);
    }

    public final class ModelCall {
        private final String callId = UUID.randomUUID().toString();
        private final int stepIndex = modelStep.incrementAndGet();
        private final String name = model == null ? "model" : model;
        private final long started = System.nanoTime();
        private final StringBuilder response = new StringBuilder();
        private final List<Object> requested = new ArrayList<>();
        private final AtomicBoolean finished = new AtomicBoolean();
        private Integer inputTokens;
        private Integer outputTokens;
        private Integer totalTokens;
        private String finishReason;
        private Long firstChunk;
        private boolean truncated;

        private ModelCall(Prompt prompt) {
            lastModelCall = callId;
            List<Map<String, Object>> messages = new ArrayList<>();
            for (var message : prompt.getInstructions()) {
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("role", message.getMessageType().getValue());
                data.put("text", message.getText());
                if (message instanceof AssistantMessage assistant) {
                    data.put("toolCalls", assistant.getToolCalls().stream().map(TianjiObservedRun.this::requestedTool).toList());
                } else if (message instanceof ToolResponseMessage result) {
                    data.put("responses", result.getResponses().stream().map(r -> Map.of(
                            "name", String.valueOf(r.name()), "callId", String.valueOf(r.id()),
                            "result", service.content().parse(r.responseData()))).toList());
                }
                messages.add(data);
            }
            var startNode = event("MODEL", "START", name, "RUNNING", callId, parentTool);
            startNode.put("stepIndex", stepIndex);
            service.emit(startNode, Map.of("messages", messages));
        }

        synchronized void result(ChatResponse value) {
            if (value == null || finished.get()) return;
            if (value.getMetadata() != null && value.getMetadata().getUsage() != null) {
                var usage = value.getMetadata().getUsage();
                if (usage.getPromptTokens() != null) inputTokens = usage.getPromptTokens();
                if (usage.getCompletionTokens() != null) outputTokens = usage.getCompletionTokens();
                if (usage.getTotalTokens() != null) totalTokens = usage.getTotalTokens();
            }
            for (var generation : value.getResults()) {
                if (generation.getMetadata() != null && generation.getMetadata().getFinishReason() != null) {
                    finishReason = generation.getMetadata().getFinishReason();
                }
                var message = generation.getOutput();
                if (message == null) continue;
                String text = message.getText();
                if (text != null && !text.isEmpty()) {
                    if (firstChunk == null) firstChunk = elapsed(started);
                    int space = 16_000 - response.length();
                    if (text.length() > space) truncated = true;
                    if (space > 0) response.append(TianjiObservationContent.prefix(text, space));
                }
                for (var tool : message.getToolCalls()) {
                    if (requested.size() < 64) requested.add(requestedTool(tool));
                    else truncated = true;
                }
            }
        }

        synchronized void finish(String status, String errorCode) {
            if (!finished.compareAndSet(false, true)) return;
            var node = event("MODEL", "END", name, status, callId, parentTool);
            node.put("durationMs", elapsed(started));
            node.put("stepIndex", stepIndex);
            if (firstChunk != null && firstChunk >= 0) node.put("ttftMs", firstChunk);
            if (inputTokens != null && inputTokens >= 0) node.put("inputTokens", inputTokens);
            if (outputTokens != null && outputTokens >= 0) node.put("outputTokens", outputTokens);
            if (totalTokens != null && totalTokens >= 0) node.put("totalTokens", totalTokens);
            if (errorCode != null) node.put("errorCode", errorCode);
            Map<String, Object> content = new LinkedHashMap<>();
            content.put("response", response.toString());
            content.put("requestedToolCalls", requested);
            content.put("finishReason", finishReason);
            content.put("firstResponseMs", firstChunk);
            if (truncated) content.put("truncated", true);
            service.emit(node, content);
        }
    }

    private Map<String, Object> requestedTool(AssistantMessage.ToolCall tool) {
        return Map.of("callId", String.valueOf(tool.id()), "name", String.valueOf(tool.name()),
                "arguments", service.content().parse(tool.arguments()));
    }

    ToolCallback tool(ToolCallback original) {
        return new ToolCallback() {
            @Override public ToolDefinition getToolDefinition() { return original.getToolDefinition(); }
            @Override public ToolMetadata getToolMetadata() { return original.getToolMetadata(); }
            @Override public String call(String input) { return execute(input, () -> original.call(input)); }
            @Override public String call(String input, ToolContext context) {
                return execute(input, () -> original.call(input, context));
            }
            private String execute(String input, Supplier<String> operation) {
                var call = new ToolCall(getToolDefinition().name(), input);
                String result;
                try {
                    result = ScopedValue.where(currentTool, call).call(operation::get);
                } catch (RuntimeException ex) {
                    call.finish(null, "TOOL_EXCEPTION");
                    throw ex;
                }
                call.finish(result, null);
                return result;
            }
        };
    }

    private final class ToolCall {
        private final String id = UUID.randomUUID().toString();
        private final String parentCall = lastModelCall;
        private final long started = System.nanoTime();
        private final String kind;
        private final String name;
        private TianjiAgentToolTraceVO receipt;

        private ToolCall(String name, String arguments) {
            this.name = name;
            this.kind = toolKind(name);
            var args = service.content().parse(arguments);
            service.emit(event(kind, "START", name, "RUNNING", id, parentCall), Map.of("arguments", args));
        }

        private void finish(String result, String failure) {
            JsonNode parsed = service.content().parse(result);
            String state = receipt == null ? "" : receipt.status();
            String status;
            if (parsed.path("timedOut").asBoolean() || "TIMED_OUT".equals(state)) status = "TIMED_OUT";
            else if ("CANCELLED".equals(state)) status = "CANCELLED";
            else if ("REJECTED".equals(state) || "REJECTED".equals(parsed.path("status").asText())) status = "REJECTED";
            else if (failure != null || parsed.hasNonNull("error") || parsed.path("exitCode").asInt() != 0
                    || (!state.isBlank() && !Set.of("OK", "SUCCEEDED", "SUCCESS", "COMPLETED").contains(state))) status = "FAILED";
            else status = "SUCCEEDED";
            var node = event(kind, "END", name, status, id, parentCall).put("durationMs", elapsed(started));
            if (!"SUCCEEDED".equals(status)) {
                String code = parsed.path("errorCode").asText(parsed.path("code").asText(""));
                node.put("errorCode", code.matches("[A-Z0-9_]{1,128}") ? code : failure != null ? failure : kind + "_" + status);
            }
            Map<String, Object> body = new LinkedHashMap<>();
            if (receipt != null) {
                body.put("executionId", receipt.callId());
                body.put("target", receipt.targetKey());
                body.put("summary", receipt.resultSummary());
                body.put("hitCount", receipt.hitCount());
            }
            if (!parsed.isNull()) body.put("result", parsed);
            service.emit(node, body);
        }
    }

    private static String toolKind(String name) {
        if (FILE_TOOLS.contains(name)) return "WORKSPACE";
        if (name.startsWith("mcp__")) return "MCP";
        if (name.startsWith("call_agent__")) return "SUB_AGENT";
        return switch (name) {
            case "code_exec", "run_skill_script", "run_command", "run_tests" -> "SANDBOX";
            case "web_search", "web_read" -> "WEB";
            case "load_skill", "read_skill_file" -> "SKILL";
            case "yaoguang_knowledge_search" -> "RAG";
            default -> "TOOL";
        };
    }

    TianjiAgentStreamObserver observe(TianjiAgentStreamObserver downstream) {
        return new TianjiAgentStreamObserver() {
            @Override public TianjiObservedRun observation() { return TianjiObservedRun.this; }
            @Override public boolean isCancelled() { return downstream.isCancelled(); }
            @Override public void onRunStarted(String runId, String parentId, String key, String display, long v, int depth) {
                downstream.onRunStarted(runId, parentId, key, display, v, depth);
            }
            @Override public void onToolCallStarted(TianjiAgentToolTraceVO trace) { downstream.onToolCallStarted(trace); }
            @Override public void onToolCallFinished(TianjiAgentToolTraceVO trace) {
                if (currentTool.isBound() && currentTool.get().name.equals(trace.toolName())) {
                    currentTool.get().receipt = trace;
                }
                downstream.onToolCallFinished(trace);
            }
            @Override public void onCitation(YaoguangHitVO citation) {
                if (currentTool.isBound() && !"SUB_AGENT".equals(currentTool.get().kind)) {
                    point("CITATION", "citation", Map.of("source", citation));
                }
                downstream.onCitation(citation);
            }
            @Override public void onGroundingEntryPoint(String html) { downstream.onGroundingEntryPoint(html); }
            @Override public void onArtifact(ArtifactViewVO artifact) {
                point("ARTIFACT", "artifact", Map.of("artifactId", artifact.artifactId(), "fileName", artifact.fileName(),
                        "mimeType", artifact.mimeType(), "sizeBytes", artifact.sizeBytes()));
                downstream.onArtifact(artifact);
            }
            @Override public void onInstallProposal(InstallProposalVO proposal) {
                point("INSTALL", "proposal", Map.of("assetKind", proposal.assetKind(), "resourceKey", proposal.resourceKey(),
                        "requiresSandbox", proposal.requiresSandbox(), "status", proposal.status()));
                downstream.onInstallProposal(proposal);
            }
            @Override public void onDelta(String text) { downstream.onDelta(text); }
        };
    }
}
