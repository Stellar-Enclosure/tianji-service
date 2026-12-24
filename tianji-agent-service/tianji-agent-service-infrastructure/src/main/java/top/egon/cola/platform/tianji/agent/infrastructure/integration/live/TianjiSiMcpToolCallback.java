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
import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO.TianjiAgentStreamObserver;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianshuSiCatalogHttpClient.ResolvedSiMcpServerVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianshuSiCatalogHttpClient.SiMcpToolVO;
import top.egon.cola.platform.tianquan.auth.starter.TianquanClientCredentialsClient;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanMeDataScopeVO;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Spring AI {@link ToolCallback} executing read-only ({@code LOW} risk) MCP tools against
 * Yuheng's Streamable HTTP MCP data plane ({@code 2025-11-25}) over unified Tianquan M2M JWTs.
 */
@Slf4j
public class TianjiSiMcpToolCallback implements ToolCallback {

    public static final String PROTOCOL_VERSION = "2025-11-25";

    private final ResolvedSiMcpServerVO server;
    private final SiMcpToolVO tool;
    private final ToolDefinition definition;
    private final URI endpointUri;
    private final HttpClient httpClient;
    @Nullable
    private final TianquanClientCredentialsClient tokenClient;
    private final TianjiIntegratedRuntimeProperties properties;
    private final ObjectMapper objectMapper;
    private final long tenantId;
    private final String owningRunId;
    @Nullable
    private final String parentRunId;
    private final int depth;
    private final boolean dynamicRemoteOverlay;
    private final TianjiAgentStreamObserver observer;
    private final List<TianjiAgentToolTraceVO> traces = new CopyOnWriteArrayList<>();

    public TianjiSiMcpToolCallback(
            ResolvedSiMcpServerVO server,
            SiMcpToolVO tool,
            HttpClient httpClient,
            @Nullable TianquanClientCredentialsClient tokenClient,
            TianjiIntegratedRuntimeProperties properties,
            ObjectMapper objectMapper,
            long tenantId,
            String owningRunId,
            @Nullable String parentRunId,
            int depth,
            @Nullable TianjiAgentStreamObserver observer) {
        this(server, tool, httpClient, tokenClient, properties, objectMapper,
                tenantId, owningRunId, parentRunId, depth, observer, false);
    }

    public TianjiSiMcpToolCallback(
            ResolvedSiMcpServerVO server,
            SiMcpToolVO tool,
            HttpClient httpClient,
            @Nullable TianquanClientCredentialsClient tokenClient,
            TianjiIntegratedRuntimeProperties properties,
            ObjectMapper objectMapper,
            long tenantId,
            String owningRunId,
            @Nullable String parentRunId,
            int depth,
            @Nullable TianjiAgentStreamObserver observer,
            boolean dynamicRemoteOverlay) {
        this.server = Objects.requireNonNull(server, "server");
        this.tool = Objects.requireNonNull(tool, "tool");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.tokenClient = tokenClient;
        this.properties = Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.tenantId = tenantId;
        this.owningRunId = Objects.requireNonNull(owningRunId, "owningRunId");
        this.parentRunId = parentRunId;
        this.depth = depth;
        this.dynamicRemoteOverlay = dynamicRemoteOverlay;
        this.observer = observer == null ? TianjiAgentStreamObserver.NOOP : observer;
        this.endpointUri = resolveEndpointUri(server, properties);
        String exposedName = buildExposedToolName(server.serverKey(), tool.name());
        this.definition = DefaultToolDefinition.builder()
                .name(exposedName)
                .description("[MCP:" + server.serverKey() + "] " + tool.description())
                .inputSchema(normalizeInputSchema(tool.inputSchemaJson()))
                .build();
    }

    public static String buildExposedToolName(String serverKey, String toolName) {
        String raw = "mcp__" + sanitize(serverKey) + "__" + sanitize(toolName);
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
        String callId = "mcp-" + UUID.randomUUID().toString().substring(0, 8);
        String safeInput = (toolInput == null || toolInput.isBlank()) ? "{}" : toolInput.trim();
        TianjiAgentToolTraceVO startedTrace = new TianjiAgentToolTraceVO(
                callId,
                "MCP",
                definition.name(),
                server.serverKey() + "/" + tool.name(),
                owningRunId,
                parentRunId,
                depth,
                safeInput,
                null,
                0,
                0L,
                "RUNNING",
                List.of());
        observer.onToolCallStarted(startedTrace);

        if (!tool.enabled() || !"LOW".equalsIgnoreCase(tool.riskLevel()) || !tool.idempotent()) {
            return finishRejected(callId, safeInput, startedMs, "MCP_TOOL_NOT_READONLY",
                    "Only enabled, idempotent, LOW-risk MCP tools are permitted.");
        }
        if (observer.isCancelled()) {
            return finishRejected(callId, safeInput, startedMs, "CANCELLED", "Agent run was cancelled.");
        }

        String sessionId = null;
        try {
            Map<String, Object> arguments = parseArgumentsMap(safeInput);
            String initPayload = objectMapper.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "id", 1,
                    "method", "initialize",
                    "params", Map.of(
                            "protocolVersion", PROTOCOL_VERSION,
                            "capabilities", Map.of(),
                            "clientInfo", Map.of("name", "tianji-si-agent", "version", "1.0"))));
            HttpResponse<String> initResp = sendMcpPost(initPayload, null);
            if (initResp.statusCode() != 200) {
                return finishRejected(callId, safeInput, startedMs, "MCP_INIT_HTTP_" + initResp.statusCode(),
                        "MCP initialize failed with HTTP " + initResp.statusCode());
            }
            sessionId = initResp.headers().firstValue("Mcp-Session-Id")
                    .or(() -> initResp.headers().firstValue("mcp-session-id"))
                    .orElse(null);

            String notifyPayload = objectMapper.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "method", "notifications/initialized"));
            HttpResponse<String> notifyResp = sendMcpPost(notifyPayload, sessionId);
            if (notifyResp.statusCode() != 200 && notifyResp.statusCode() != 202) {
                return finishRejected(callId, safeInput, startedMs, "MCP_INITIALIZED_HTTP_" + notifyResp.statusCode(),
                        "MCP notifications/initialized failed with HTTP " + notifyResp.statusCode());
            }

            String targetToolName = dynamicRemoteOverlay
                    ? "ext." + tool.name().replaceAll("[^A-Za-z0-9_-]", "_")
                    : tool.name();
            Map<String, Object> callParams = new LinkedHashMap<>();
            callParams.put("name", targetToolName);
            callParams.put("arguments", arguments);
            Map<String, Object> actingMeta = buildActingMeta(tenantId);
            if (!actingMeta.isEmpty()) {
                callParams.put("_meta", actingMeta);
            }
            String callPayload = objectMapper.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "id", 2,
                    "method", "tools/call",
                    "params", callParams));
            HttpResponse<String> callResp = sendMcpPost(callPayload, sessionId);
            if (callResp.statusCode() != 200) {
                return finishRejected(callId, safeInput, startedMs, "MCP_CALL_HTTP_" + callResp.statusCode(),
                        "MCP tools/call failed with HTTP " + callResp.statusCode());
            }

            JsonNode root = objectMapper.readTree(callResp.body());
            if (root.has("error") && !root.path("error").isNull()) {
                String errMsg = root.path("error").path("message").asText("MCP JSON-RPC error");
                return finishRejected(callId, safeInput, startedMs, "MCP_RPC_ERROR", errMsg);
            }
            JsonNode resultNode = root.path("result");
            if (resultNode.path("isError").asBoolean(false)) {
                return finishRejected(callId, safeInput, startedMs, "MCP_TOOL_ERROR", resultNode.toString());
            }
            JsonNode payloadNode = resultNode.has("structuredContent") && !resultNode.path("structuredContent").isNull()
                    ? resultNode.path("structuredContent")
                    : resultNode;
            String serialized = objectMapper.writeValueAsString(payloadNode);
            long latencyMs = System.currentTimeMillis() - startedMs;
            TianjiAgentToolTraceVO finishedTrace = new TianjiAgentToolTraceVO(
                    callId,
                    "MCP",
                    definition.name(),
                    server.serverKey() + "/" + tool.name(),
                    owningRunId,
                    parentRunId,
                    depth,
                    safeInput,
                    truncate(serialized, 400),
                    1,
                    latencyMs,
                    "OK",
                    List.of());
            traces.add(finishedTrace);
            observer.onToolCallFinished(finishedTrace);
            return serialized;
        } catch (Exception ex) {
            log.warn("SI MCP tool invocation failed server={} tool={} errorType={} msg={}",
                    server.serverKey(), tool.name(), ex.getClass().getSimpleName(), ex.getMessage());
            return finishRejected(callId, safeInput, startedMs, "MCP_UNAVAILABLE",
                    "MCP tool execution unavailable: " + ex.getClass().getSimpleName());
        } finally {
            if (sessionId != null && !sessionId.isBlank()) {
                closeMcpSessionQuietly(sessionId);
            }
        }
    }

    public List<TianjiAgentToolTraceVO> traces() {
        return List.copyOf(traces);
    }

    private HttpResponse<String> sendMcpPost(String jsonBody, @Nullable String sessionId) throws Exception {
        Duration timeout = properties.getMcpTimeout() != null ? properties.getMcpTimeout() : Duration.ofSeconds(15);
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpointUri)
                .version(HttpClient.Version.HTTP_1_1)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Mcp-Protocol-Version", PROTOCOL_VERSION)
                .header(TianquanClientCredentialsClient.HEADER_TENANT_ID, Long.toString(tenantId));
        if (sessionId != null && !sessionId.isBlank()) {
            builder.header("Mcp-Session-Id", sessionId);
        }
        applyBearerAuth(builder);
        builder.POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private void closeMcpSessionQuietly(String sessionId) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(endpointUri)
                    .version(HttpClient.Version.HTTP_1_1)
                    .timeout(Duration.ofSeconds(3))
                    .header("Accept", "application/json, text/event-stream")
                    .header("Mcp-Protocol-Version", PROTOCOL_VERSION)
                    .header("Mcp-Session-Id", sessionId)
                    .header(TianquanClientCredentialsClient.HEADER_TENANT_ID, Long.toString(tenantId));
            applyBearerAuth(builder);
            builder.DELETE();
            httpClient.send(builder.build(), HttpResponse.BodyHandlers.discarding());
        } catch (Exception ignored) {
            log.debug("MCP session cleanup skipped for server={}", server.serverKey());
        }
    }

    private void applyBearerAuth(HttpRequest.Builder builder) {
        if (tokenClient != null) {
            String token = tokenClient.getAccessToken(properties.getYuhengAudience(), properties.getYuhengScopes());
            if (token != null && !token.isBlank()) {
                builder.header("Authorization", "Bearer " + token);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseArgumentsMap(String raw) {
        try {
            JsonNode node = objectMapper.readTree(raw);
            if (node != null && node.isObject()) {
                Map<String, Object> map = objectMapper.convertValue(node, Map.class);
                return map == null ? Map.of() : map;
            }
        } catch (Exception ex) {
            log.debug("Ignoring non-object MCP tool argument payload: {}", ex.getMessage());
        }
        return Map.of();
    }

    private String finishRejected(String callId, String safeInput, long startedMs, String status, String message) {
        long latencyMs = System.currentTimeMillis() - startedMs;
        TianjiAgentToolTraceVO failed = new TianjiAgentToolTraceVO(
                callId,
                "MCP",
                definition.name(),
                server.serverKey() + "/" + tool.name(),
                owningRunId,
                parentRunId,
                depth,
                safeInput,
                truncate(message, 240),
                0,
                latencyMs,
                status,
                List.of());
        traces.add(failed);
        observer.onToolCallFinished(failed);
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("status", "ERROR");
        err.put("code", status);
        err.put("message", message);
        try {
            return objectMapper.writeValueAsString(err);
        } catch (Exception ignored) {
            return "{\"status\":\"ERROR\"}";
        }
    }

    private static Map<String, Object> buildActingMeta(long tenantId) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("actingTenantId", Long.toString(tenantId));
        Long userId = TianquanDataScopeContext.currentUserId();
        if (userId != null && userId > 0L) {
            meta.put("actingUserId", Long.toString(userId));
        }
        TianquanMeDataScopeVO actor = TianquanDataScopeContext.currentActor();
        if (actor != null) {
            Set<String> orgIds = new LinkedHashSet<>();
            if (actor.orgId() != null && actor.orgId() > 0L) {
                orgIds.add(Long.toString(actor.orgId()));
            }
            if (actor.ancestorOrgIds() != null) {
                actor.ancestorOrgIds().stream().filter(Objects::nonNull).filter(id -> id > 0L)
                        .map(String::valueOf).forEach(orgIds::add);
            }
            if (!orgIds.isEmpty()) {
                meta.put("actingOrgIds", List.copyOf(orgIds));
            }
            Set<String> deptIds = new LinkedHashSet<>();
            if (actor.deptId() != null && actor.deptId() > 0L) {
                deptIds.add(Long.toString(actor.deptId()));
            }
            if (actor.extraDeptIds() != null) {
                actor.extraDeptIds().stream().filter(Objects::nonNull).filter(id -> id > 0L)
                        .map(String::valueOf).forEach(deptIds::add);
            }
            if (actor.ancestorDeptIds() != null) {
                actor.ancestorDeptIds().stream().filter(Objects::nonNull).filter(id -> id > 0L)
                        .map(String::valueOf).forEach(deptIds::add);
            }
            if (!deptIds.isEmpty()) {
                meta.put("actingDeptIds", List.copyOf(deptIds));
            }
        }
        return meta;
    }

    private static URI resolveEndpointUri(ResolvedSiMcpServerVO server, TianjiIntegratedRuntimeProperties properties) {
        String configuredBase = properties.getMcpBaseUrl();
        if (configuredBase != null && !configuredBase.isBlank()) {
            String trimmed = configuredBase.trim();
            while (trimmed.endsWith("/")) {
                trimmed = trimmed.substring(0, trimmed.length() - 1);
            }
            return URI.create(trimmed + "/mcp/" + server.serverKey());
        }
        if (server.endpoint() != null && !server.endpoint().isBlank()) {
            return URI.create(server.endpoint().trim());
        }
        return URI.create("http://yuheng-mcp-service.ziwei-test.svc.cluster.local:18084/mcp/" + server.serverKey());
    }

    private static String normalizeInputSchema(String schemaJson) {
        if (schemaJson == null || schemaJson.isBlank()) {
            return "{\"type\":\"object\",\"properties\":{}}";
        }
        return schemaJson;
    }

    private static String sanitize(String value) {
        String cleaned = (value == null ? "" : value).replaceAll("[^a-zA-Z0-9_]", "_").toLowerCase(Locale.ROOT);
        return cleaned.isEmpty() ? "tool" : cleaned;
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max);
    }
}
