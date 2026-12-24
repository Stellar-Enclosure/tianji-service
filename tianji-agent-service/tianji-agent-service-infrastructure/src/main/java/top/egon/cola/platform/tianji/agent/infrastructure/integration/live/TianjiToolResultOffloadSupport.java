package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Offloads tool or MCP outputs exceeding {@code toolResultOffloadBytes} (default 4 KB) to owner- and
 * chat-isolated S3 object storage, replacing inline tool output with a compact summary + {@code artifactRef},
 * and exposes the deterministic read-only {@code read_tool_result} tool (§4.3).
 */
public final class TianjiToolResultOffloadSupport {

    public static final String READ_TOOL_RESULT_NAME = "read_tool_result";
    private static final int PREVIEW_CHARS = 1_000;

    private TianjiToolResultOffloadSupport() {
    }

    /**
     * Wraps tool callbacks with >N-byte offloading, appends {@code read_tool_result}, and deterministically
     * sorts all tool callbacks by name so Z0 static prefix stays cache-stable across turns and users (§4.4).
     */
    public static List<ToolCallback> wrapAndSortTools(
            List<ToolCallback> rawTools,
            @Nullable TianjiAgentObjectStorageService storageService,
            ObjectMapper objectMapper,
            TrustedAgentActor actor,
            String chatId,
            int offloadThresholdBytes) {
        if (rawTools == null || rawTools.isEmpty()) {
            return List.of();
        }
        int effectiveThreshold = Math.max(512, offloadThresholdBytes);
        List<ToolCallback> assembled = new ArrayList<>(rawTools.size() + 1);
        for (ToolCallback raw : rawTools) {
            if (raw == null) {
                continue;
            }
            if (storageService != null && !READ_TOOL_RESULT_NAME.equals(raw.getToolDefinition().name())) {
                assembled.add(new OffloadingToolCallback(raw, storageService, objectMapper, actor, chatId, effectiveThreshold));
            } else {
                assembled.add(raw);
            }
        }
        if (storageService != null && assembled.stream().noneMatch(t -> READ_TOOL_RESULT_NAME.equals(t.getToolDefinition().name()))) {
            assembled.add(new ReadToolResultCallback(storageService, objectMapper, actor, chatId, effectiveThreshold));
        }
        assembled.sort(Comparator.comparing(t -> t.getToolDefinition().name()));
        return assembled;
    }

    private static final class OffloadingToolCallback implements ToolCallback {
        private final ToolCallback delegate;
        private final TianjiAgentObjectStorageService storage;
        private final ObjectMapper objectMapper;
        private final TrustedAgentActor actor;
        private final String chatId;
        private final int thresholdBytes;

        private OffloadingToolCallback(
                ToolCallback delegate,
                TianjiAgentObjectStorageService storage,
                ObjectMapper objectMapper,
                TrustedAgentActor actor,
                String chatId,
                int thresholdBytes) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
            this.storage = Objects.requireNonNull(storage, "storage");
            this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
            this.actor = Objects.requireNonNull(actor, "actor");
            this.chatId = (chatId == null || chatId.isBlank()) ? "chat-ephemeral" : chatId.trim();
            this.thresholdBytes = thresholdBytes;
        }

        @Override
        public ToolDefinition getToolDefinition() {
            return delegate.getToolDefinition();
        }

        @Override
        public ToolMetadata getToolMetadata() {
            return delegate.getToolMetadata();
        }

        @Override
        public String call(String toolInput) {
            return maybeOffload(delegate.call(toolInput));
        }

        @Override
        public String call(String toolInput, ToolContext toolContext) {
            return maybeOffload(delegate.call(toolInput, toolContext));
        }

        private String maybeOffload(@Nullable String rawOutput) {
            if (rawOutput == null || rawOutput.isEmpty()) {
                return rawOutput == null ? "" : rawOutput;
            }
            byte[] utf8 = rawOutput.getBytes(StandardCharsets.UTF_8);
            if (utf8.length <= thresholdBytes) {
                return rawOutput;
            }
            String toolName = delegate.getToolDefinition().name();
            String ref = storage.storeToolResultOffload(actor, chatId, toolName, utf8);
            int previewLen = Math.min(PREVIEW_CHARS, rawOutput.length());
            String preview = rawOutput.substring(0, previewLen);
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("offloaded", true);
            summary.put("artifactRef", ref);
            summary.put("toolName", toolName);
            summary.put("totalBytes", utf8.length);
            summary.put("totalChars", rawOutput.length());
            summary.put("preview", preview);
            summary.put("nextOffsetChars", previewLen);
            summary.put("hint", "Output exceeded " + thresholdBytes
                    + " bytes and was offloaded. Call `read_tool_result` with {\"ref\":\"" + ref
                    + "\",\"offsetChars\":" + previewLen + ",\"limitChars\":3000} if you need further sections.");
            try {
                return objectMapper.writeValueAsString(summary);
            } catch (Exception ex) {
                return "{\"offloaded\":true,\"artifactRef\":\"" + ref + "\",\"totalBytes\":" + utf8.length + "}";
            }
        }
    }

    private static final class ReadToolResultCallback implements ToolCallback {
        private static final ToolDefinition DEFINITION = ToolDefinition.builder()
                .name(READ_TOOL_RESULT_NAME)
                .description("Read a character slice from an offloaded tool result stored in the current chat session by artifactRef.")
                .inputSchema("""
                        {
                          "type": "object",
                          "properties": {
                            "ref": {
                              "type": "string",
                              "description": "The artifactRef handle returned by an offloaded tool call (e.g. offload-...)"
                            },
                            "offsetChars": {
                              "type": "integer",
                              "description": "Zero-based start character offset (default 0)"
                            },
                            "limitChars": {
                              "type": "integer",
                              "description": "Maximum characters to read in this slice (default 3000, max 4000)"
                            }
                          },
                          "required": ["ref"]
                        }
                        """)
                .build();

        private final TianjiAgentObjectStorageService storage;
        private final ObjectMapper objectMapper;
        private final TrustedAgentActor actor;
        private final String chatId;
        private final int maxSliceBytes;

        private ReadToolResultCallback(
                TianjiAgentObjectStorageService storage,
                ObjectMapper objectMapper,
                TrustedAgentActor actor,
                String chatId,
                int maxSliceBytes) {
            this.storage = storage;
            this.objectMapper = objectMapper;
            this.actor = actor;
            this.chatId = (chatId == null || chatId.isBlank()) ? "chat-ephemeral" : chatId.trim();
            this.maxSliceBytes = Math.max(1024, Math.min(16_384, maxSliceBytes));
        }

        @Override
        public ToolDefinition getToolDefinition() {
            return DEFINITION;
        }

        @Override
        public String call(String toolInput) {
            try {
                JsonNode args = (toolInput == null || toolInput.isBlank())
                        ? objectMapper.createObjectNode()
                        : objectMapper.readTree(toolInput);
                String ref = args.path("ref").asText("").trim();
                if (ref.isEmpty()) {
                    return "{\"error\":\"INVALID_ARGUMENT\",\"message\":\"ref is required\"}";
                }
                int offset = Math.max(0, args.path("offsetChars").asInt(0));
                int maxChars = Math.min(4_000, Math.max(256, maxSliceBytes));
                int limit = Math.max(1, Math.min(maxChars, args.path("limitChars").asInt(Math.min(3_000, maxChars))));

                String fullText = storage.readToolResultOffload(actor, chatId, ref);
                int totalChars = fullText.length();
                int safeStart = Math.min(offset, totalChars);
                int safeEnd = Math.min(totalChars, safeStart + limit);
                String slice = fullText.substring(safeStart, safeEnd);

                Map<String, Object> result = new LinkedHashMap<>();
                result.put("ref", ref);
                result.put("offsetChars", safeStart);
                result.put("returnedChars", safeEnd - safeStart);
                result.put("totalChars", totalChars);
                result.put("hasMore", safeEnd < totalChars);
                result.put("nextOffsetChars", safeEnd);
                result.put("content", slice);
                return objectMapper.writeValueAsString(result);
            } catch (Exception ex) {
                return "{\"error\":\"OFFLOAD_NOT_FOUND\",\"message\":\"Referenced offloaded tool result is unavailable in this session\"}";
            }
        }
    }
}
