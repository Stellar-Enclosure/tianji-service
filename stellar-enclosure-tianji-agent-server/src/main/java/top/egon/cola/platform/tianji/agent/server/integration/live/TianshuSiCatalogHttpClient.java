package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.lang.Nullable;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import top.egon.cola.platform.tianquan.auth.starter.TianquanClientCredentialsClient;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanMeDataScopeVO;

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
import java.util.stream.Collectors;

/**
 * Authenticated HTTP client reading published Tianshu Super-Intelligence (SI) assets
 * ({@code AGENT}, {@code PROMPT}, {@code SKILL}, {@code MCP}), resolving progressive {@code skill-v1}
 * bundles, and executing M2M on-behalf self-onboarding &amp; visibility share governance.
 */
@Slf4j
public class TianshuSiCatalogHttpClient {

    private static final String HEADER_TIANSHU_TENANT = "X-Egon-Tianshu-Tenant";
    private static final String RESOURCES_PATH = "/api/v1/tianshu/si/resources";
    private static final String SHARE_REQUESTS_PATH = "/api/v1/tianshu/si/share-requests";

    private final RestClient restClient;
    @Nullable
    private final TianquanClientCredentialsClient tokenClient;
    private final TianjiIntegratedRuntimeProperties properties;
    private final ObjectMapper objectMapper;

    public TianshuSiCatalogHttpClient(
            RestClient restClient,
            @Nullable TianquanClientCredentialsClient tokenClient,
            TianjiIntegratedRuntimeProperties properties,
            ObjectMapper objectMapper) {
        this.restClient = Objects.requireNonNull(restClient, "restClient");
        this.tokenClient = tokenClient;
        this.properties = Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    public List<SiAgentSummaryVO> listPublishedAgents(long tenantId) {
        return queryVisibleOrFallback(tenantId, "AGENT", currentActingUserId(), false).stream()
                .map(item -> publication(tenantId, item, null))
                .flatMap(Optional::stream)
                .map(AgentPublicationVO::summary)
                .toList();
    }

    /** The resource card's specJson can be an unpublished edit even while lifecycleStatus is PUBLISHED. */
    private Optional<AgentPublicationVO> publication(long tenantId, JsonNode item, @Nullable Long pin) {
        long resourceId = item.path("id").asLong(0L);
        String key = textOrNull(item.path("resourceKey"));
        long active = item.path("currentVersionNo").asLong(0L);
        if (resourceId <= 0L || key == null || active <= 0L
                || !"PUBLISHED".equals(item.path("lifecycleStatus").asText("PUBLISHED"))
                || !"AGENT".equals(item.path("kind").asText("AGENT"))) {
            return Optional.empty();
        }
        long selected = pin != null && pin > 0L ? pin : active;
        JsonNode version;
        if (active == selected && item.hasNonNull("publishedVersion")) {
            // This snapshot came through Tianshu's actor-visible catalog, resolved in its owner's tenant.
            version = item.path("publishedVersion");
            if (!"PUBLISHED".equals(item.path("lifecycleStatus").asText())
                    || !"AGENT".equals(item.path("kind").asText())
                    || item.path("currentVersionId").asLong(0L) <= 0L
                    || !version.path("digestSha256").asText("").matches("[0-9a-fA-F]{64}")) {
                return Optional.empty();
            }
        } else {
            // Only tenant-owned versions can be read using the caller's tenant. Never switch tenant
            // to obtain a missing platform snapshot or substitute the active version for a missing pin.
            if ("PLATFORM".equals(item.path("visibilityScope").asText())) {
                return Optional.empty();
            }
            version = fetchVersion(tenantId, resourceId, selected).orElse(null);
        }
        if (version == null || !Long.toString(resourceId).equals(version.path("resourceId").asText())
                || !Long.toString(selected).equals(version.path("versionNo").asText())
                || (active == selected && item.hasNonNull("currentVersionId")
                    && !item.path("currentVersionId").asText().equals(version.path("id").asText()))
                || !"AGENT".equals(version.path("kind").asText())
                || !version.path("specJson").isTextual()) {
            return Optional.empty();
        }
        JsonNode spec = parseJsonObject(version.path("specJson").asText());
        String model = textOrNull(spec.path("modelKey"));
        if (model == null || !spec.path("modelKey").isTextual()) {
            return Optional.empty();
        }
        List<String> mcpKeys = readStringList(spec.path("mcpServerKeys"));
        List<String> capabilities = readStringList(spec.path("capabilities"));
        boolean ragEnabled = spec.path("ragPolicy").isObject() || capabilities.stream().anyMatch(c ->
                "RAG".equalsIgnoreCase(c) || "KNOWLEDGE_SEARCH".equalsIgnoreCase(c) || "YAOGUANG_RAG".equalsIgnoreCase(c))
                || mcpKeys.stream().anyMatch(k -> k.toLowerCase(Locale.ROOT).contains("yaoguang")
                || k.toLowerCase(Locale.ROOT).contains("rag"));
        var summary = new SiAgentSummaryVO(resourceId, key,
                textOrDefault(item.path("displayName"), key),
                textOrDefault(item.path("description"), ""),
                textOrDefault(item.path("envCode"), properties.getTianshuEnvCode()),
                selected, textOrDefault(version.path("digestSha256"), "0".repeat(64)), model,
                textOrDefault(spec.path("systemInstruction"), ""),
                readStringList(spec.path("promptKeys")), readStringList(spec.path("skillKeys")), mcpKeys,
                readSubAgentKeys(spec), capabilities, ragEnabled,
                readMap(spec.path("inputSchema")), readMap(spec.path("outputSchema")), readStringList(item.path("tags")));
        var runtime = spec.path("runtime");
        return Optional.of(new AgentPublicationVO(summary,
                runtime.path("maxTokens").isInt() ? runtime.path("maxTokens").asInt() : 2048,
                runtime.path("temperature").isNumber() ? runtime.path("temperature").asDouble() : 0.2d,
                TianjiSandboxPolicyVO.read(spec),
                TianjiRagPolicyVO.read(spec),
                TianjiContextPolicyVO.read(spec, properties.getModelWindowTokens(), model),
                TianjiMemoryPolicyVO.read(spec)));
    }

    private record AgentPublicationVO(SiAgentSummaryVO summary, int maxTokens, double temperature,
                                      TianjiSandboxPolicyVO sandbox, TianjiRagPolicyVO ragPolicy,
                                      TianjiContextPolicyVO contextPolicy, TianjiMemoryPolicyVO memoryPolicy) { }

    public Optional<ResolvedSiAgentVO> resolveAgentBundle(long tenantId, String agentKey, @Nullable Long requestedVersion) {
        if (agentKey == null || agentKey.isBlank()) {
            return Optional.empty();
        }
        var publication = queryVisibleOrFallback(tenantId, "AGENT", currentActingUserId(), false).stream()
                .filter(item -> agentKey.trim().equals(textOrNull(item.path("resourceKey"))))
                .findFirst().flatMap(item -> publication(tenantId, item, requestedVersion)).orElse(null);
        if (publication == null) {
            return Optional.empty();
        }
        var summary = publication.summary();
        String systemInstruction = summary.systemInstruction();
        List<ResolvedSnippetVO> prompts = resolvePromptSnippets(tenantId, summary.promptKeys());
        List<ResolvedSkillBundleVO> visibleSkillBundles = resolveVisibleSkillBundles(tenantId, summary.skillKeys());
        List<ResolvedSnippetVO> legacySkillSnippets = visibleSkillBundles.stream()
                .map(b -> new ResolvedSnippetVO("SKILL", b.skillKey(), b.version(), b.skillMarkdown()))
                .toList();
        List<ResolvedSiMcpServerVO> dynamicVisibleMcps = resolveDynamicVisibleMcps(tenantId, summary.mcpServerKeys());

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
        List<ResolvedSkillBundleVO> legacySkills = visibleSkillBundles.stream()
                .filter(s -> !s.skillV1())
                .toList();
        for (ResolvedSkillBundleVO legacy : legacySkills) {
            if (!composed.isEmpty()) {
                composed.append("\n\n");
            }
            composed.append("## Skill Specification [")
                    .append(legacy.skillKey())
                    .append(" v")
                    .append(legacy.version())
                    .append("]\n")
                    .append(legacy.skillMarkdown());
        }

        List<ResolvedSkillBundleVO> v1Skills = visibleSkillBundles.stream()
                .filter(ResolvedSkillBundleVO::skillV1)
                .toList();
        if (!v1Skills.isEmpty()) {
            if (!composed.isEmpty()) {
                composed.append("\n\n");
            }
            composed.append("## Available Skills (Progressive Loading)\n")
                    .append("<available_skills>\n");
            for (ResolvedSkillBundleVO skill : v1Skills) {
                composed.append("- ").append(skill.skillKey())
                        .append(" (name=").append(skill.name()).append("): ")
                        .append(skill.description())
                        .append(" — call `load_skill` with skillKey=\"")
                        .append(skill.skillKey()).append("\" when needed.\n");
            }
            composed.append("</available_skills>");
        }
        if (composed.isEmpty()) {
            composed.append("You are an enterprise AI assistant in Stellar Enclosure. Be accurate, concise, and cite retrieved evidence.");
        }

        return Optional.of(new ResolvedSiAgentVO(
                summary, composed.toString(), prompts, legacySkillSnippets, visibleSkillBundles,
                dynamicVisibleMcps, publication.maxTokens(), publication.temperature(),
                publication.sandbox(), publication.ragPolicy(),
                publication.contextPolicy(), publication.memoryPolicy()));
    }

    /**
     * Resolves a published Tianshu SI {@code MCP} resource and returns only enabled, read-only ({@code LOW} risk) tools.
     */
    public Optional<ResolvedSiMcpServerVO> resolveMcpServer(long tenantId, String serverKey) {
        if (serverKey == null || serverKey.isBlank()) {
            return Optional.empty();
        }
        String trimmedKey = serverKey.trim();
        List<JsonNode> rawItems = queryVisibleOrFallback(tenantId, "MCP", currentActingUserId(), false);
        JsonNode matched = rawItems.stream()
                .filter(node -> trimmedKey.equals(textOrNull(node.path("resourceKey"))))
                .findFirst()
                .orElse(null);
        if (matched == null) {
            return Optional.empty();
        }
        return parseMcpServerNode(tenantId, matched);
    }

    public List<ResolvedSkillBundleVO> listVisibleSkills(long tenantId, @Nullable Long actingUserId) {
        List<JsonNode> rawItems = queryVisibleOrFallback(tenantId, "SKILL", actingUserId, false);
        List<ResolvedSkillBundleVO> list = new ArrayList<>();
        for (JsonNode node : rawItems) {
            parseSkillBundleNode(tenantId, node).ifPresent(list::add);
        }
        return List.copyOf(list);
    }

    public List<JsonNode> listVisibleResourcesRaw(long tenantId, @Nullable String kind, @Nullable Long actingUserId, boolean onlyMine) {
        return queryVisibleOrFallback(tenantId, kind, actingUserId, onlyMine);
    }

    public JsonNode selfInstallExtension(
            long tenantId,
            long ownerUserId,
            String ownerUsername,
            @Nullable String sessionId,
            String kind,
            String slug,
            String displayName,
            String description,
            List<String> tags,
            String specJson,
            String sourceEvidenceJson) {
        URI uri = URI.create(normalizeBaseUrl(properties.getTianshuBaseUrl()) + RESOURCES_PATH + "/self-install");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("envCode", properties.getTianshuEnvCode());
        body.put("ownerUserId", ownerUserId);
        body.put("ownerUsername", ownerUsername);
        if (sessionId != null && !sessionId.isBlank()) {
            body.put("sessionId", sessionId);
        }
        body.put("kind", kind);
        body.put("slug", slug);
        body.put("displayName", displayName);
        body.put("description", description);
        body.put("tags", tags == null ? List.of() : tags);
        body.put("specJson", specJson);
        body.put("sourceEvidenceJson", sourceEvidenceJson);

        String raw = restClient.post()
                .uri(uri)
                .headers(headers -> applyAuthHeaders(headers, tenantId))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(String.class);
        return unwrapDataNode(raw);
    }

    public JsonNode updateSelfExtensionLifecycle(long tenantId, long resourceId, long ownerUserId, String action) {
        URI uri = URI.create(normalizeBaseUrl(properties.getTianshuBaseUrl())
                + RESOURCES_PATH + "/" + resourceId + "/self-lifecycle");
        String raw = restClient.post()
                .uri(uri)
                .headers(headers -> applyAuthHeaders(headers, tenantId))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .body(Map.of("ownerUserId", ownerUserId, "action", action))
                .retrieve()
                .body(String.class);
        return unwrapDataNode(raw);
    }

    public List<JsonNode> listMyShareRequests(long tenantId, long applicantUserId) {
        URI uri = UriComponentsBuilder.fromUriString(normalizeBaseUrl(properties.getTianshuBaseUrl()) + SHARE_REQUESTS_PATH)
                .queryParam("applicantUserId", applicantUserId)
                .queryParam("mine", true)
                .queryParam("pageNo", 1)
                .queryParam("pageSize", 50)
                .build(true)
                .toUri();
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
            JsonNode records = root.path("records");
            if (!records.isArray()) {
                records = root.path("data").path("records");
            }
            if (!records.isArray()) {
                return List.of();
            }
            List<JsonNode> out = new ArrayList<>();
            records.forEach(out::add);
            return List.copyOf(out);
        } catch (Exception ex) {
            log.warn("Tianshu listMyShareRequests failed tenant={} user={} errorType={}", tenantId, applicantUserId, ex.getClass().getSimpleName());
            return List.of();
        }
    }

    public JsonNode submitShareRequest(
            long tenantId,
            long resourceId,
            String targetScope,
            List<String> targetIds,
            String reason,
            long applicantUserId,
            String applicantUsername) {
        URI uri = URI.create(normalizeBaseUrl(properties.getTianshuBaseUrl()) + SHARE_REQUESTS_PATH);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("resourceId", resourceId);
        body.put("targetScope", targetScope);
        body.put("targetIds", targetIds == null ? List.of() : targetIds);
        body.put("reason", reason == null ? "" : reason);
        body.put("applicantUserId", applicantUserId);
        body.put("applicantUsername", applicantUsername);
        String raw = restClient.post()
                .uri(uri)
                .headers(headers -> applyAuthHeaders(headers, tenantId))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(String.class);
        return unwrapDataNode(raw);
    }

    public JsonNode withdrawShareRequest(
            long tenantId,
            long requestId,
            @Nullable Long expectedVersion,
            long applicantUserId,
            String applicantUsername) {
        URI uri = URI.create(normalizeBaseUrl(properties.getTianshuBaseUrl())
                + SHARE_REQUESTS_PATH + "/" + requestId + "/withdraw");
        Map<String, Object> body = new LinkedHashMap<>();
        if (expectedVersion != null) {
            body.put("expectedVersion", expectedVersion);
        }
        body.put("applicantUserId", applicantUserId);
        body.put("applicantUsername", applicantUsername);
        String raw = restClient.post()
                .uri(uri)
                .headers(headers -> applyAuthHeaders(headers, tenantId))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(String.class);
        return unwrapDataNode(raw);
    }

    private Optional<ResolvedSiMcpServerVO> parseMcpServerNode(long tenantId, JsonNode matched) {
        String trimmedKey = textOrNull(matched.path("resourceKey"));
        if (trimmedKey == null) {
            return Optional.empty();
        }
        long resourceId = matched.path("id").asLong(0L);
        long versionNo = matched.path("currentVersionNo").asLong(matched.path("lastVersionNo").asLong(1L));
        String specJson = textOrNull(matched.path("specJson"));
        String digestSha256 = textOrDefault(matched.path("contentSha256"), "0".repeat(64));
        if (resourceId > 0L && versionNo > 0L && specJson == null) {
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
        } else if (resourceId > 0L && versionNo > 0L) {
            Optional<JsonNode> ver = fetchVersion(tenantId, resourceId, versionNo);
            if (ver.isPresent() && textOrNull(ver.get().path("specJson")) != null) {
                specJson = textOrNull(ver.get().path("specJson"));
                String verDigest = textOrNull(ver.get().path("digestSha256"));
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

    public Optional<ResolvedSnippetVO> resolvePromptSnippet(long tenantId, String promptKey) {
        if (promptKey == null || promptKey.isBlank()) {
            return Optional.empty();
        }
        return resolvePromptSnippets(tenantId, List.of(promptKey.trim())).stream().findFirst();
    }

    private List<ResolvedSnippetVO> resolvePromptSnippets(long tenantId, List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }
        List<JsonNode> candidates = queryVisibleOrFallback(tenantId, "PROMPT", currentActingUserId(), false);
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
            String specJson = textOrNull(resource.path("publishedVersion").path("specJson"));
            if (specJson == null) {
                specJson = textOrNull(resource.path("specJson"));
            }
            if (specJson == null && id > 0L && versionNo > 0L && !"PLATFORM".equals(resource.path("visibilityScope").asText())) {
                Optional<JsonNode> ver = fetchVersion(tenantId, id, versionNo);
                if (ver.isPresent() && textOrNull(ver.get().path("specJson")) != null) {
                    specJson = textOrNull(ver.get().path("specJson"));
                }
            }
            JsonNode parsed = parseJsonObject(specJson);
            String text = textOrDefault(parsed.path("promptText"), specJson == null ? "" : specJson);
            if (!text.isBlank()) {
                out.add(new ResolvedSnippetVO("PROMPT", key, Math.max(1L, versionNo), text));
            }
        }
        return List.copyOf(out);
    }

    public List<ResolvedSkillBundleVO> listVisibleSkillBundles(long tenantId) {
        return resolveVisibleSkillBundles(tenantId, List.of());
    }

    private List<ResolvedSkillBundleVO> resolveVisibleSkillBundles(long tenantId, List<String> declaredKeys) {
        List<JsonNode> candidates = queryVisibleOrFallback(tenantId, "SKILL", currentActingUserId(), false);
        Map<String, ResolvedSkillBundleVO> allByKey = new LinkedHashMap<>();
        for (JsonNode node : candidates) {
            parseSkillBundleNode(tenantId, node).ifPresent(b -> allByKey.putIfAbsent(b.skillKey(), b));
        }
        Map<String, ResolvedSkillBundleVO> selected = new LinkedHashMap<>();
        if (declaredKeys != null) {
            for (String k : declaredKeys) {
                ResolvedSkillBundleVO b = allByKey.get(k);
                if (b != null) {
                    selected.put(b.skillKey(), b);
                }
            }
        }
        // Also attach all user-visible skill-v1 bundles (SELF or tenant-shared) so personal & shared Skills work dynamically.
        for (ResolvedSkillBundleVO b : allByKey.values()) {
            if (b.skillV1() || !"PLATFORM".equalsIgnoreCase(b.visibilityScope())) {
                selected.putIfAbsent(b.skillKey(), b);
            }
        }
        return List.copyOf(selected.values());
    }

    private List<ResolvedSiMcpServerVO> resolveDynamicVisibleMcps(long tenantId, List<String> declaredServerKeys) {
        Set<String> declared = new LinkedHashSet<>(declaredServerKeys == null ? List.of() : declaredServerKeys);
        List<JsonNode> candidates = queryVisibleOrFallback(tenantId, "MCP", currentActingUserId(), false);
        List<ResolvedSiMcpServerVO> extras = new ArrayList<>();
        for (JsonNode node : candidates) {
            String key = textOrNull(node.path("resourceKey"));
            String origin = textOrDefault(node.path("origin"), "");
            String visibility = textOrDefault(node.path("visibilityScope"), "TENANT");
            if (key == null || declared.contains(key)) {
                continue;
            }
            if ("AGENT_SELF_INSTALL".equalsIgnoreCase(origin) || !"PLATFORM".equalsIgnoreCase(visibility)) {
                parseMcpServerNode(tenantId, node)
                        .filter(s -> !s.tools().isEmpty())
                        .ifPresent(extras::add);
            }
        }
        return List.copyOf(extras);
    }

    private Optional<ResolvedSkillBundleVO> parseSkillBundleNode(long tenantId, JsonNode resource) {
        String key = textOrNull(resource.path("resourceKey"));
        if (key == null) {
            return Optional.empty();
        }
        long id = resource.path("id").asLong(0L);
        long versionNo = resource.path("currentVersionNo").asLong(resource.path("lastVersionNo").asLong(1L));
        String specJson = textOrNull(resource.path("specJson"));
        if (id > 0L && versionNo > 0L && specJson == null) {
            Optional<JsonNode> ver = fetchVersion(tenantId, id, versionNo);
            if (ver.isPresent()) {
                specJson = textOrNull(ver.get().path("specJson"));
            }
        }
        JsonNode parsed = parseJsonObject(specJson);
        String visibilityScope = textOrDefault(resource.path("visibilityScope"), "TENANT");
        String origin = textOrDefault(resource.path("origin"), "CONSOLE");

        if ("skill-v1".equals(parsed.path("schemaVersion").asText(""))) {
            String name = textOrDefault(parsed.path("name"), key);
            String desc = textOrDefault(parsed.path("description"), textOrDefault(resource.path("description"), name));
            String md = textOrDefault(parsed.path("skillMarkdown"), "");
            boolean requiresSandbox = parsed.path("requiresSandbox").asBoolean(false);
            List<String> egressDomains = readStringList(parsed.path("egressDomains"));
            List<SkillBundledFileVO> files = new ArrayList<>();
            if (parsed.path("files").isArray()) {
                for (JsonNode fn : parsed.path("files")) {
                    String path = textOrNull(fn.path("path"));
                    if (path == null) {
                        continue;
                    }
                    String textContent = textOrNull(fn.path("content"));
                    String b64Content = textOrNull(fn.path("base64Content"));
                    if (textContent != null) {
                        files.add(new SkillBundledFileVO(path, textContent, false));
                    } else if (b64Content != null) {
                        files.add(new SkillBundledFileVO(path, b64Content, true));
                    }
                }
            }
            return Optional.of(new ResolvedSkillBundleVO(
                    id, key, name, desc, Math.max(1L, versionNo), true, md,
                    List.copyOf(files), requiresSandbox, egressDomains, visibilityScope, origin));
        }

        String legacyText = textOrNull(parsed.path("instruction"));
        if (legacyText == null) {
            legacyText = textOrNull(parsed.path("guidelines"));
        }
        if (legacyText == null) {
            legacyText = textOrNull(parsed.path("content"));
        }
        if (legacyText == null) {
            legacyText = textOrNull(parsed.path("promptText"));
        }
        if (legacyText == null) {
            legacyText = specJson == null ? "" : specJson;
        }
        return Optional.of(new ResolvedSkillBundleVO(
                id,
                key,
                textOrDefault(resource.path("displayName"), key),
                textOrDefault(resource.path("description"), ""),
                Math.max(1L, versionNo),
                false,
                legacyText,
                List.of(),
                false,
                List.of(),
                visibilityScope,
                origin));
    }

    private List<JsonNode> queryVisibleOrFallback(
            long tenantId,
            @Nullable String kind,
            @Nullable Long actingUserId,
            boolean onlyMine) {
        List<JsonNode> visible = queryVisibleEndpoint(tenantId, kind, actingUserId, onlyMine);
        // An empty user-visible Agent set cannot be broadened to the service's tenant-wide catalog.
        if (!visible.isEmpty() || onlyMine || "AGENT".equalsIgnoreCase(kind)) {
            return visible;
        }
        if (kind == null) {
            return List.of();
        }
        return queryResourcesWithFallback(tenantId, kind);
    }

    private List<JsonNode> queryVisibleEndpoint(
            long tenantId,
            @Nullable String kind,
            @Nullable Long actingUserId,
            boolean onlyMine) {
        UriComponentsBuilder builder = UriComponentsBuilder
                .fromUriString(normalizeBaseUrl(properties.getTianshuBaseUrl()) + RESOURCES_PATH + "/visible")
                .queryParam("envCode", properties.getTianshuEnvCode() == null || properties.getTianshuEnvCode().isBlank()
                        ? "test" : properties.getTianshuEnvCode().trim())
                .queryParam("onlyMine", onlyMine);
        if (kind != null && !kind.isBlank()) {
            builder.queryParam("kind", kind.trim());
        }
        if (actingUserId != null && actingUserId > 0L) {
            builder.queryParam("actingUserId", actingUserId);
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
                builder.queryParam("actingOrgIds", String.join(",", orgIds));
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
                builder.queryParam("actingDeptIds", String.join(",", deptIds));
            }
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
            // Older catalogs returned a page instead of a data envelope on the same scoped URI.
            JsonNode data = root.has("data") ? root.path("data") : root.path("records");
            if (data.isArray()) {
                List<JsonNode> list = new ArrayList<>();
                data.forEach(list::add);
                return list;
            }
            return List.of();
        } catch (Exception ex) {
            log.debug("Tianshu /resources/visible unavailable tenant={} kind={} errorType={}",
                    tenantId, kind, ex.getClass().getSimpleName());
            return List.of();
        }
    }

    private List<JsonNode> queryResourcesWithFallback(long tenantId, String kind) {
        List<JsonNode> rawItems = queryResources(tenantId, kind, "PUBLISHED", properties.getTianshuEnvCode());
        if (rawItems.isEmpty() && properties.getTianshuEnvCode() != null && !properties.getTianshuEnvCode().isBlank()) {
            rawItems = queryResources(tenantId, kind, "PUBLISHED", null);
        }
        return rawItems;
    }

    private List<JsonNode> queryResources(long tenantId, String kind, String lifecycleStatus, @Nullable String envCode) {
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
            log.warn("Tianshu SI catalog query failed tenant={} kind={} env={} errorType={}",
                    tenantId, kind, envCode, ex.getClass().getSimpleName());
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
                    resourceId, versionNo, ex.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private JsonNode unwrapDataNode(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            JsonNode root = objectMapper.readTree(raw);
            return root.has("data") && root.path("data").isObject() ? root.path("data") : root;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to decode Tianshu governance response", ex);
        }
    }

    @Nullable
    private static Long currentActingUserId() {
        Long uid = TianquanDataScopeContext.currentUserId();
        return (uid != null && uid > 0L) ? uid : null;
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

    private JsonNode parseJsonObject(@Nullable String raw) {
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

    @Nullable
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

    private static String truncate(String val, int max) {
        if (val == null) {
            return "";
        }
        return val.length() <= max ? val : val.substring(0, max);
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

    public record SkillBundledFileVO(String path, String content, boolean isBase64) {
    }

    public record ResolvedSkillBundleVO(
            long resourceId,
            String skillKey,
            String name,
            String description,
            long version,
            boolean skillV1,
            String skillMarkdown,
            List<SkillBundledFileVO> files,
            boolean requiresSandbox,
            List<String> egressDomains,
            String visibilityScope,
            String origin) {
    }

    public record ResolvedSiAgentVO(
            SiAgentSummaryVO agent,
            String composedSystemInstruction,
            List<ResolvedSnippetVO> resolvedPrompts,
            List<ResolvedSnippetVO> resolvedSkills,
            List<ResolvedSkillBundleVO> visibleSkillBundles,
            List<ResolvedSiMcpServerVO> dynamicVisibleMcps,
            int maxTokens,
            double temperature,
            TianjiSandboxPolicyVO sandbox,
            TianjiRagPolicyVO ragPolicy,
            TianjiContextPolicyVO contextPolicy,
            TianjiMemoryPolicyVO memoryPolicy) {

        public ResolvedSiAgentVO {
            contextPolicy = contextPolicy == null ? TianjiContextPolicyVO.defaults() : contextPolicy;
            memoryPolicy = memoryPolicy == null ? TianjiMemoryPolicyVO.defaults() : memoryPolicy;
        }

        public ResolvedSiAgentVO(
                SiAgentSummaryVO agent,
                String composedSystemInstruction,
                List<ResolvedSnippetVO> resolvedPrompts,
                List<ResolvedSnippetVO> resolvedSkills,
                List<ResolvedSkillBundleVO> visibleSkillBundles,
                List<ResolvedSiMcpServerVO> dynamicVisibleMcps,
                int maxTokens,
                double temperature,
                TianjiSandboxPolicyVO sandbox,
                TianjiRagPolicyVO ragPolicy) {
            this(agent, composedSystemInstruction, resolvedPrompts, resolvedSkills, visibleSkillBundles,
                    dynamicVisibleMcps, maxTokens, temperature, sandbox, ragPolicy,
                    TianjiContextPolicyVO.defaults(), TianjiMemoryPolicyVO.defaults());
        }

        public ResolvedSiAgentVO(SiAgentSummaryVO agent, String instruction, List<ResolvedSnippetVO> prompts,
                                 List<ResolvedSnippetVO> skills, List<ResolvedSkillBundleVO> bundles,
                                 List<ResolvedSiMcpServerVO> mcps, int maxTokens, double temperature,
                                 TianjiSandboxPolicyVO sandbox) {
            this(agent, instruction, prompts, skills, bundles, mcps, maxTokens, temperature, sandbox, TianjiRagPolicyVO.legacy());
        }

        public ResolvedSiAgentVO(SiAgentSummaryVO agent, String composedSystemInstruction,
                                 List<ResolvedSnippetVO> resolvedPrompts, List<ResolvedSnippetVO> resolvedSkills,
                                 List<ResolvedSkillBundleVO> visibleSkillBundles, List<ResolvedSiMcpServerVO> dynamicVisibleMcps,
                                 int maxTokens, double temperature) {
            this(agent, composedSystemInstruction, resolvedPrompts, resolvedSkills, visibleSkillBundles,
                    dynamicVisibleMcps, maxTokens, temperature, TianjiSandboxPolicyVO.INHERIT);
        }

        public ResolvedSiAgentVO(
                SiAgentSummaryVO agent,
                String composedSystemInstruction,
                List<ResolvedSnippetVO> resolvedPrompts,
                List<ResolvedSnippetVO> resolvedSkills,
                int maxTokens,
                double temperature) {
            this(agent, composedSystemInstruction, resolvedPrompts, resolvedSkills, List.of(), List.of(), maxTokens, temperature);
        }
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
