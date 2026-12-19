package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import top.egon.cola.platform.tianquan.auth.starter.TianquanClientCredentialsClient;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Authenticated HTTP client reading published Tianshu Super-Intelligence (SI) assets
 * ({@code AGENT}, {@code PROMPT}, {@code SKILL}, {@code MCP}) over unified Tianquan M2M JWTs.
 */
@Slf4j
public class TianshuSiCatalogHttpClient {

    private static final String HEADER_TIANSHU_TENANT = "X-Egon-Tianshu-Tenant";
    private static final String RESOURCES_PATH = "/api/v1/tianshu/si/resources";

    private final RestClient restClient;
    private final TianquanClientCredentialsClient tokenClient;
    private final TianjiIntegratedRuntimeProperties properties;
    private final ObjectMapper objectMapper;

    public TianshuSiCatalogHttpClient(
            RestClient restClient,
            TianquanClientCredentialsClient tokenClient,
            TianjiIntegratedRuntimeProperties properties,
            ObjectMapper objectMapper) {
        this.restClient = Objects.requireNonNull(restClient, "restClient");
        this.tokenClient = tokenClient;
        this.properties = Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    public List<SiAgentSummaryVO> listPublishedAgents(long tenantId) {
        List<JsonNode> rawItems = queryResourcesWithFallback(tenantId, "AGENT");
        List<SiAgentSummaryVO> result = new ArrayList<>();
        for (JsonNode item : rawItems) {
            long resourceId = item.path("id").asLong(0L);
            String resourceKey = textOrNull(item.path("resourceKey"));
            if (resourceId <= 0L || resourceKey == null) {
                continue;
            }
            long activeVersion = item.path("currentVersionNo").asLong(item.path("lastVersionNo").asLong(1L));
            String specJson = textOrNull(item.path("specJson"));
            String digestSha256 = textOrNull(item.path("contentSha256"));
            if (activeVersion > 0L) {
                Optional<JsonNode> versionNode = fetchVersion(tenantId, resourceId, activeVersion);
                if (versionNode.isPresent()) {
                    String versionSpec = textOrNull(versionNode.get().path("specJson"));
                    String versionDigest = textOrNull(versionNode.get().path("digestSha256"));
                    if (versionSpec != null) {
                        specJson = versionSpec;
                    }
                    if (versionDigest != null) {
                        digestSha256 = versionDigest;
                    }
                }
            }
            JsonNode spec = parseJsonObject(specJson);
            String modelKey = textOrNull(spec.path("modelKey"));
            List<String> promptKeys = readStringList(spec.path("promptKeys"));
            List<String> skillKeys = readStringList(spec.path("skillKeys"));
            List<String> mcpServerKeys = readStringList(spec.path("mcpServerKeys"));
            List<String> subAgentKeys = readSubAgentKeys(spec);
            List<String> capabilities = readStringList(spec.path("capabilities"));
            boolean ragEnabled = capabilities.stream().anyMatch(c ->
                    "RAG".equalsIgnoreCase(c) || "KNOWLEDGE_SEARCH".equalsIgnoreCase(c) || "YAOGUANG_RAG".equalsIgnoreCase(c))
                    || mcpServerKeys.stream().anyMatch(k -> k.toLowerCase(Locale.ROOT).contains("yaoguang")
                    || k.toLowerCase(Locale.ROOT).contains("rag"));
            result.add(new SiAgentSummaryVO(
                    resourceId,
                    resourceKey,
                    textOrDefault(item.path("displayName"), resourceKey),
                    textOrDefault(item.path("description"), ""),
                    textOrDefault(item.path("envCode"), properties.getTianshuEnvCode()),
                    Math.max(1L, activeVersion),
                    digestSha256 == null ? "0".repeat(64) : digestSha256,
                    modelKey == null ? properties.getDefaultModel() : modelKey,
                    textOrDefault(spec.path("systemInstruction"), ""),
                    promptKeys,
                    skillKeys,
                    mcpServerKeys,
                    subAgentKeys,
                    capabilities,
                    ragEnabled,
                    readMap(spec.path("inputSchema")),
                    readMap(spec.path("outputSchema")),
                    readStringList(item.path("tags"))
            ));
        }
        return List.copyOf(result);
    }

    public Optional<ResolvedSiAgentVO> resolveAgentBundle(long tenantId, String agentKey, Long requestedVersion) {
        if (agentKey == null || agentKey.isBlank()) {
            return Optional.empty();
        }
        List<SiAgentSummaryVO> agents = listPublishedAgents(tenantId);
        SiAgentSummaryVO matched = agents.stream()
                .filter(a -> agentKey.trim().equals(a.resourceKey()))
                .findFirst()
                .orElse(null);
        if (matched == null) {
            return Optional.empty();
        }
        long targetVersion = requestedVersion != null && requestedVersion > 0L ? requestedVersion : matched.version();
        String specJson = null;
        String digestSha256 = matched.contentSha256();
        Optional<JsonNode> versionNode = fetchVersion(tenantId, matched.resourceId(), targetVersion);
        if (versionNode.isPresent()) {
            specJson = textOrNull(versionNode.get().path("specJson"));
            String vd = textOrNull(versionNode.get().path("digestSha256"));
            if (vd != null) {
                digestSha256 = vd;
            }
        }
        JsonNode spec = specJson != null ? parseJsonObject(specJson) : objectMapper.createObjectNode();
        String systemInstruction = textOrDefault(spec.path("systemInstruction"), matched.systemInstruction());
        String modelKey = textOrDefault(spec.path("modelKey"), matched.modelKey());
        List<String> promptKeys = spec.has("promptKeys") ? readStringList(spec.path("promptKeys")) : matched.promptKeys();
        List<String> skillKeys = spec.has("skillKeys") ? readStringList(spec.path("skillKeys")) : matched.skillKeys();
        List<String> mcpServerKeys = spec.has("mcpServerKeys") ? readStringList(spec.path("mcpServerKeys")) : matched.mcpServerKeys();
        List<String> subAgentKeys = (spec.has("subAgentKeys") || spec.has("delegateAgentKeys"))
                ? readSubAgentKeys(spec)
                : matched.subAgentKeys();
        List<String> capabilities = spec.has("capabilities") ? readStringList(spec.path("capabilities")) : matched.capabilities();
        boolean ragEnabled = capabilities.stream().anyMatch(c ->
                "RAG".equalsIgnoreCase(c) || "KNOWLEDGE_SEARCH".equalsIgnoreCase(c) || "YAOGUANG_RAG".equalsIgnoreCase(c))
                || mcpServerKeys.stream().anyMatch(k -> k.toLowerCase(Locale.ROOT).contains("yaoguang")
                || k.toLowerCase(Locale.ROOT).contains("rag"))
                || matched.ragEnabled();

        Integer maxTokens = spec.path("runtime").path("maxTokens").isInt()
                ? spec.path("runtime").path("maxTokens").asInt() : 1024;
        Double temperature = spec.path("runtime").path("temperature").isNumber()
                ? spec.path("runtime").path("temperature").asDouble() : 0.2d;

        // PROMPT and SKILL are distinct SI asset types and stay in separate instruction blocks.
        List<ResolvedSnippetVO> prompts = resolveSnippets(tenantId, "PROMPT", promptKeys);
        List<ResolvedSnippetVO> skills = resolveSnippets(tenantId, "SKILL", skillKeys);

        StringBuilder composed = new StringBuilder();
        if (systemInstruction != null && !systemInstruction.isBlank()) {
            composed.append(systemInstruction.trim());
        }
        for (ResolvedSnippetVO prompt : prompts) {
            if (!prompt.content().isBlank()) {
                if (!composed.isEmpty()) {
                    composed.append("\n\n");
                }
                composed.append("## System Prompt [").append(prompt.key()).append(" v").append(prompt.version()).append("]\n")
                        .append(prompt.content().trim());
            }
        }
        for (ResolvedSnippetVO skill : skills) {
            if (!skill.content().isBlank()) {
                if (!composed.isEmpty()) {
                    composed.append("\n\n");
                }
                composed.append("## Skill Specification [").append(skill.key()).append(" v").append(skill.version()).append("]\n")
                        .append(skill.content().trim());
            }
        }
        if (composed.isEmpty()) {
            composed.append("You are an enterprise AI assistant in Stellar Enclosure. Be accurate, concise, and cite retrieved evidence.");
        }

        SiAgentSummaryVO summary = new SiAgentSummaryVO(
                matched.resourceId(),
                matched.resourceKey(),
                matched.displayName(),
                matched.description(),
                matched.envCode(),
                targetVersion,
                digestSha256,
                modelKey,
                systemInstruction,
                promptKeys,
                skillKeys,
                mcpServerKeys,
                subAgentKeys,
                capabilities,
                ragEnabled,
                matched.inputSchema(),
                matched.outputSchema(),
                matched.tags()
        );
        return Optional.of(new ResolvedSiAgentVO(summary, composed.toString(), prompts, skills, maxTokens, temperature));
    }

    /**
     * Resolves a published Tianshu SI {@code MCP} resource and returns only enabled, read-only ({@code LOW} risk) tools.
     */
    public Optional<ResolvedSiMcpServerVO> resolveMcpServer(long tenantId, String serverKey) {
        if (serverKey == null || serverKey.isBlank()) {
            return Optional.empty();
        }
        String trimmedKey = serverKey.trim();
        List<JsonNode> rawItems = queryResourcesWithFallback(tenantId, "MCP");
        JsonNode matched = rawItems.stream()
                .filter(node -> trimmedKey.equals(textOrNull(node.path("resourceKey"))))
                .findFirst()
                .orElse(null);
        if (matched == null) {
            return Optional.empty();
        }
        long resourceId = matched.path("id").asLong(0L);
        long versionNo = matched.path("currentVersionNo").asLong(matched.path("lastVersionNo").asLong(1L));
        String specJson = textOrNull(matched.path("specJson"));
        String digestSha256 = textOrDefault(matched.path("contentSha256"), "0".repeat(64));
        if (resourceId > 0L && versionNo > 0L) {
            Optional<JsonNode> ver = fetchVersion(tenantId, resourceId, versionNo);
            if (ver.isPresent()) {
                String verSpec = textOrNull(ver.get().path("specJson"));
                String verDigest = textOrNull(ver.get().path("digestSha256"));
                if (verSpec != null) {
                    specJson = verSpec;
                }
                if (verDigest != null) {
                    digestSha256 = verDigest;
                }
            }
        }
        JsonNode spec = parseJsonObject(specJson);
        String transport = textOrDefault(spec.path("transport"), "STREAMABLE_HTTP");
        String protocolVersion = textOrDefault(spec.path("protocolVersion"), "2025-11-25");
        String endpoint = textOrNull(spec.path("endpoint"));
        List<SiMcpToolVO> readonlyTools = new ArrayList<>();
        JsonNode toolsNode = spec.path("tools");
        if (toolsNode.isArray()) {
            for (JsonNode t : toolsNode) {
                String name = textOrNull(t.path("name"));
                if (name == null) {
                    continue;
                }
                boolean enabled = !t.has("enabled") || t.path("enabled").asBoolean(true);
                String riskLevel = textOrDefault(t.path("riskLevel"), "LOW").toUpperCase(Locale.ROOT);
                boolean idempotent = !t.has("idempotent") || t.path("idempotent").asBoolean(true);
                if (!enabled || !"LOW".equals(riskLevel) || !idempotent) {
                    log.info("Filtered non-readonly SI MCP tool server={} tool={} enabled={} riskLevel={} idempotent={}",
                            trimmedKey, name, enabled, riskLevel, idempotent);
                    continue;
                }
                String inputSchemaJson = serializeSchemaNode(t.path("inputSchema"));
                String outputSchemaJson = serializeSchemaNode(t.path("outputSchema"));
                readonlyTools.add(new SiMcpToolVO(
                        textOrDefault(t.path("toolId"), trimmedKey + ":" + name),
                        name,
                        textOrDefault(t.path("description"), name),
                        inputSchemaJson,
                        outputSchemaJson,
                        riskLevel,
                        idempotent,
                        true,
                        Set.copyOf(readStringList(t.path("requiredPermissions")))
                ));
            }
        }
        return Optional.of(new ResolvedSiMcpServerVO(
                resourceId,
                trimmedKey,
                textOrDefault(matched.path("displayName"), trimmedKey),
                Math.max(1L, versionNo),
                digestSha256,
                endpoint,
                protocolVersion,
                transport,
                List.copyOf(readonlyTools)
        ));
    }

    private List<JsonNode> queryResourcesWithFallback(long tenantId, String kind) {
        List<JsonNode> rawItems = queryResources(tenantId, kind, "PUBLISHED", properties.getTianshuEnvCode());
        if (rawItems.isEmpty() && properties.getTianshuEnvCode() != null && !properties.getTianshuEnvCode().isBlank()) {
            rawItems = queryResources(tenantId, kind, "PUBLISHED", null);
        }
        return rawItems;
    }

    private List<ResolvedSnippetVO> resolveSnippets(long tenantId, String kind, List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }
        List<JsonNode> candidates = queryResourcesWithFallback(tenantId, kind);
        Map<String, JsonNode> byKey = new LinkedHashMap<>();
        for (JsonNode node : candidates) {
            String key = textOrNull(node.path("resourceKey"));
            if (key != null) {
                byKey.putIfAbsent(key, node);
            }
        }
        List<ResolvedSnippetVO> out = new ArrayList<>();
        for (String key : keys) {
            JsonNode resource = byKey.get(key);
            if (resource == null) {
                continue;
            }
            long id = resource.path("id").asLong(0L);
            long versionNo = resource.path("currentVersionNo").asLong(resource.path("lastVersionNo").asLong(1L));
            String specJson = textOrNull(resource.path("specJson"));
            if (id > 0L && versionNo > 0L) {
                Optional<JsonNode> ver = fetchVersion(tenantId, id, versionNo);
                if (ver.isPresent() && textOrNull(ver.get().path("specJson")) != null) {
                    specJson = textOrNull(ver.get().path("specJson"));
                }
            }
            JsonNode parsed = parseJsonObject(specJson);
            String text;
            if ("PROMPT".equals(kind)) {
                text = textOrDefault(parsed.path("promptText"), specJson == null ? "" : specJson);
            } else {
                String instruction = textOrNull(parsed.path("instruction"));
                if (instruction == null) {
                    instruction = textOrNull(parsed.path("guidelines"));
                }
                if (instruction == null) {
                    instruction = textOrNull(parsed.path("content"));
                }
                if (instruction == null) {
                    instruction = textOrNull(parsed.path("promptText"));
                }
                text = instruction != null ? instruction : (specJson == null ? "" : specJson);
            }
            out.add(new ResolvedSnippetVO(kind, key, Math.max(1L, versionNo), text));
        }
        return List.copyOf(out);
    }

    private List<JsonNode> queryResources(long tenantId, String kind, String lifecycleStatus, String envCode) {
        UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(normalizeBaseUrl(properties.getTianshuBaseUrl()) + RESOURCES_PATH)
                .queryParam("kind", kind)
                .queryParam("lifecycleStatus", lifecycleStatus)
                .queryParam("pageNo", 1)
                .queryParam("pageSize", 100);
        if (envCode != null && !envCode.isBlank()) {
            builder.queryParam("envCode", envCode.trim());
        }
        URI uri = builder.build(true).toUri();
        try {
            String raw = restClient.get()
                    .uri(uri)
                    .headers(headers -> applyAuthHeaders(headers, tenantId))
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(String.class);
            if (raw == null || raw.isBlank()) {
                return List.of();
            }
            JsonNode root = objectMapper.readTree(raw);
            JsonNode items = root.path("records");
            if (!items.isArray()) {
                items = root.path("data").path("records");
            }
            if (!items.isArray()) {
                items = root.path("data").path("items");
            }
            if (!items.isArray()) {
                items = root.path("items");
            }
            if (!items.isArray()) {
                return List.of();
            }
            List<JsonNode> list = new ArrayList<>();
            items.forEach(list::add);
            return list;
        } catch (Exception ex) {
            log.warn("Tianshu SI catalog query failed tenant={} kind={} env={} errorType={} msg={}",
                    tenantId, kind, envCode, ex.getClass().getSimpleName(), ex.getMessage());
            return List.of();
        }
    }

    private Optional<JsonNode> fetchVersion(long tenantId, long resourceId, long versionNo) {
        URI uri = URI.create(normalizeBaseUrl(properties.getTianshuBaseUrl())
                + RESOURCES_PATH + "/" + resourceId + "/versions/" + versionNo);
        try {
            String raw = restClient.get()
                    .uri(uri)
                    .headers(headers -> applyAuthHeaders(headers, tenantId))
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(String.class);
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            JsonNode root = objectMapper.readTree(raw);
            JsonNode data = root.has("data") && root.path("data").isObject() ? root.path("data") : root;
            return Optional.of(data);
        } catch (Exception ex) {
            log.debug("Tianshu SI version fetch failed resourceId={} versionNo={} error={}",
                    resourceId, versionNo, ex.getMessage());
            return Optional.empty();
        }
    }

    private void applyAuthHeaders(HttpHeaders headers, long tenantId) {
        if (tokenClient != null) {
            String token = tokenClient.getAccessToken(properties.getTianshuAudience(), properties.getTianshuScopes());
            if (token != null && !token.isBlank()) {
                headers.setBearerAuth(token);
            }
        }
        String tenantStr = Long.toString(tenantId);
        headers.set(TianquanClientCredentialsClient.HEADER_TENANT_ID, tenantStr);
        headers.set(HEADER_TIANSHU_TENANT, tenantStr);
    }

    private String serializeSchemaNode(JsonNode schemaNode) {
        if (schemaNode == null || schemaNode.isMissingNode() || schemaNode.isNull()) {
            return "{\"type\":\"object\",\"properties\":{}}";
        }
        if (schemaNode.isTextual()) {
            String raw = schemaNode.asText().trim();
            return raw.isEmpty() ? "{\"type\":\"object\",\"properties\":{}}" : raw;
        }
        if (schemaNode.isObject()) {
            try {
                return objectMapper.writeValueAsString(schemaNode);
            } catch (Exception ignored) {
                return "{\"type\":\"object\",\"properties\":{}}";
            }
        }
        return "{\"type\":\"object\",\"properties\":{}}";
    }

    private static List<String> readSubAgentKeys(JsonNode spec) {
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        keys.addAll(readStringList(spec.path("subAgentKeys")));
        keys.addAll(readStringList(spec.path("delegateAgentKeys")));
        return List.copyOf(keys);
    }

    private JsonNode parseJsonObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            JsonNode node = objectMapper.readTree(raw);
            return node != null && node.isObject() ? node : objectMapper.createObjectNode();
        } catch (Exception ex) {
            return objectMapper.createObjectNode();
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readMap(JsonNode node) {
        if (node == null || !node.isObject()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = objectMapper.convertValue(node, Map.class);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private static List<String> readStringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : node) {
            if (item != null && item.isTextual() && !item.asText().isBlank()) {
                out.add(item.asText().trim());
            }
        }
        return List.copyOf(out);
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        String text = node.asText(null);
        return text == null || text.isBlank() ? null : text.trim();
    }

    private static String textOrDefault(JsonNode node, String fallback) {
        String val = textOrNull(node);
        return val != null ? val : (fallback == null ? "" : fallback);
    }

    private static String normalizeBaseUrl(String baseUrl) {
        String trimmed = baseUrl == null ? "" : baseUrl.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    public record SiAgentSummaryVO(
            long resourceId,
            String resourceKey,
            String displayName,
            String description,
            String envCode,
            long version,
            String contentSha256,
            String modelKey,
            String systemInstruction,
            List<String> promptKeys,
            List<String> skillKeys,
            List<String> mcpServerKeys,
            List<String> subAgentKeys,
            List<String> capabilities,
            boolean ragEnabled,
            Map<String, Object> inputSchema,
            Map<String, Object> outputSchema,
            List<String> tags) {

        public SiAgentSummaryVO(
                long resourceId,
                String resourceKey,
                String displayName,
                String description,
                String envCode,
                long version,
                String contentSha256,
                String modelKey,
                String systemInstruction,
                List<String> promptKeys,
                List<String> skillKeys,
                List<String> mcpServerKeys,
                List<String> capabilities,
                boolean ragEnabled,
                Map<String, Object> inputSchema,
                Map<String, Object> outputSchema,
                List<String> tags) {
            this(resourceId, resourceKey, displayName, description, envCode, version, contentSha256,
                    modelKey, systemInstruction, promptKeys, skillKeys, mcpServerKeys, List.of(),
                    capabilities, ragEnabled, inputSchema, outputSchema, tags);
        }
    }

    public record ResolvedSnippetVO(String kind, String key, long version, String content) {
    }

    public record ResolvedSiAgentVO(
            SiAgentSummaryVO agent,
            String composedSystemInstruction,
            List<ResolvedSnippetVO> resolvedPrompts,
            List<ResolvedSnippetVO> resolvedSkills,
            int maxTokens,
            double temperature) {
    }

    public record SiMcpToolVO(
            String toolId,
            String name,
            String description,
            String inputSchemaJson,
            String outputSchemaJson,
            String riskLevel,
            boolean idempotent,
            boolean enabled,
            Set<String> requiredPermissions) {
    }

    public record ResolvedSiMcpServerVO(
            long resourceId,
            String serverKey,
            String displayName,
            long version,
            String digestSha256,
            String endpoint,
            String protocolVersion,
            String transport,
            List<SiMcpToolVO> tools) {
    }
}
