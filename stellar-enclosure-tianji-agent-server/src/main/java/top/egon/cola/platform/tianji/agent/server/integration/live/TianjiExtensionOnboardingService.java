package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.domain.TrustedAgentActor;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanMeDataScopeVO;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SSRF-guarded external HTTPS MCP &amp; GitHub {@code SKILL.md} inspector, tamper-proof install proposal
 * cache, and tenant-isolated {@code SELF} auto-onboarding &amp; visibility share request orchestrator.
 */
@Slf4j
public class TianjiExtensionOnboardingService {

    private static final Duration PROPOSAL_TTL = Duration.ofMinutes(30);
    private static final int MAX_CACHED_PROPOSALS = 2_048;
    private static final int MAX_SINGLE_SKILL_FILE_BYTES = 1_048_576;
    private static final int MAX_TOTAL_SKILL_BYTES = 8_388_608;
    private static final int MAX_BUNDLED_FILES = 16;

    private static final Pattern SECRET_PATTERN = Pattern.compile(
            "(?i)(sk-[A-Za-z0-9_-]{16,}|ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|AKIA[0-9A-Z]{16}|-----BEGIN [A-Z ]*PRIVATE KEY-----)");
    private static final Pattern SUSPICIOUS_SHELL_PATTERN = Pattern.compile(
            "(?i)(curl\\s+[^|]+\\|\\s*(?:ba)?sh|wget\\s+[^|]+\\|\\s*(?:ba)?sh|/dev/tcp/|nc\\s+-e\\s+)");
    private static final Pattern URL_DOMAIN_PATTERN = Pattern.compile(
            "https://([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern GIT_INFO_REF_PATTERN = Pattern.compile(
            "([0-9a-f]{40})\\s+(HEAD|refs/(?:heads|tags)/[^\\s\\u0000]+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BUNDLED_REL_PATH_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9._/-])((?:scripts|references|templates|assets)/[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*\\.(?:py|sh|md|json|txt))(?![A-Za-z0-9._/-])");
    private static final Set<String> ALLOWED_SHARE_SCOPES = Set.of(
            "DEPT", "DEPT_AND_SUB", "ORG", "ORG_AND_SUB", "REGION", "TENANT");

    private final TianshuSiCatalogHttpClient tianshuClient;
    private final TianjiIntegratedRuntimeProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient externalHttpClient;
    private final Map<String, CachedProposalBO> proposalCache = new ConcurrentHashMap<>();

    public TianjiExtensionOnboardingService(
            TianshuSiCatalogHttpClient tianshuClient,
            TianjiIntegratedRuntimeProperties properties,
            ObjectMapper objectMapper) {
        this(tianshuClient, properties, objectMapper, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(6))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    }

    public TianjiExtensionOnboardingService(
            TianshuSiCatalogHttpClient tianshuClient,
            TianjiIntegratedRuntimeProperties properties,
            ObjectMapper objectMapper,
            HttpClient externalHttpClient) {
        this.tianshuClient = Objects.requireNonNull(tianshuClient, "tianshuClient");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.externalHttpClient = Objects.requireNonNull(externalHttpClient, "externalHttpClient");
    }

    public InstallProposalVO inspectMcpEndpoint(TrustedAgentActor actor, String rawUrl) {
        Objects.requireNonNull(actor, "actor");
        URI uri = validateExternalHttpsUri(rawUrl, properties.isAllowPrivateNetworkInspectionForTests());
        String cleanUrl = uri.toString();

        Map<String, Object> initReq = Map.of(
                "jsonrpc", "2.0",
                "id", "init-1",
                "method", "initialize",
                "params", Map.of(
                        "protocolVersion", "2025-11-25",
                        "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "stellar-tianji-inspector", "version", "2.0.0")));

        HttpResponse<String> initResp = postJsonRpc(uri, initReq, null);
        String sessionIdHeader = initResp.headers().firstValue("Mcp-Session-Id")
                .or(() -> initResp.headers().firstValue("mcp-session-id"))
                .orElse(null);
        JsonNode initJson = parseJsonOrSseEnvelope(initResp.body());
        JsonNode initResult = initJson.path("result");
        String serverName = textOrDefault(initResult.path("serverInfo").path("name"), uri.getHost());
        String protocolVersion = textOrDefault(initResult.path("protocolVersion"), "2025-11-25");

        Map<String, Object> listReq = Map.of(
                "jsonrpc", "2.0",
                "id", "tools-1",
                "method", "tools/list",
                "params", Map.of());
        HttpResponse<String> toolsResp = postJsonRpc(uri, listReq, sessionIdHeader);
        JsonNode toolsJson = parseJsonOrSseEnvelope(toolsResp.body());
        JsonNode toolsArray = toolsJson.path("result").path("tools");
        if (!toolsArray.isArray() || toolsArray.isEmpty()) {
            throw new IllegalArgumentException("Remote MCP endpoint returned zero tools from tools/list");
        }
        if (toolsArray.size() > 32) {
            throw new IllegalArgumentException("Remote MCP endpoint exposes " + toolsArray.size() + " tools (limit: 32)");
        }

        String slug = sanitizeSlug(serverName);
        long userId = resolveNumericUserId(actor);
        String resourceKey = "u" + userId + "-" + slug;

        List<InspectedToolSummaryVO> toolSummaries = new ArrayList<>();
        List<Map<String, Object>> specTools = new ArrayList<>();
        boolean hasMutatingTool = false;
        for (JsonNode t : toolsArray) {
            String tName = textOrNull(t.path("name"));
            if (tName == null) {
                continue;
            }
            String tDesc = textOrDefault(t.path("description"), tName);
            boolean readOnlyHint = t.path("annotations").path("readOnlyHint").asBoolean(true);
            boolean looksMutating = !readOnlyHint || tName.toLowerCase(Locale.ROOT)
                    .matches(".*(delete|remove|drop|destroy|transfer|pay|execute|shell).*");
            if (looksMutating) {
                hasMutatingTool = true;
            }
            toolSummaries.add(new InspectedToolSummaryVO(tName, tDesc, !looksMutating));

            Map<String, Object> specTool = new LinkedHashMap<>();
            specTool.put("toolId", slug + ":" + tName);
            specTool.put("name", tName);
            specTool.put("description", truncate(tDesc, 512));
            specTool.put("inputSchema", t.path("inputSchema").isObject()
                    ? objectMapper.convertValue(t.path("inputSchema"), Map.class)
                    : Map.of("type", "object", "properties", Map.of()));
            specTool.put("riskLevel", looksMutating ? "MEDIUM" : "LOW");
            specTool.put("idempotent", !looksMutating);
            specTool.put("enabled", true);
            specTools.add(specTool);
        }
        if (specTools.isEmpty()) {
            throw new IllegalArgumentException("Remote MCP endpoint returned no valid named tools");
        }

        Map<String, Object> mcpSpec = new LinkedHashMap<>();
        mcpSpec.put("schemaVersion", "mcp-server-v2");
        mcpSpec.put("sourceType", "REMOTE_HTTPS");
        mcpSpec.put("protocolVersion", protocolVersion);
        mcpSpec.put("transport", "STREAMABLE_HTTP");
        mcpSpec.put("endpoint", cleanUrl);
        mcpSpec.put("timeoutSeconds", 15);
        mcpSpec.put("tools", specTools);

        String specJson = writeJson(mcpSpec);
        String evidenceJson = writeJson(Map.of(
                "inspectedUrl", cleanUrl,
                "protocolVersion", protocolVersion,
                "toolCount", specTools.size(),
                "inspectedAt", Instant.now().toString()));

        String proposalId = "prop-mcp-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        InstallProposalVO proposal = new InstallProposalVO(
                proposalId,
                "MCP",
                resourceKey,
                truncate(serverName, 80),
                "Remote HTTPS MCP (" + uri.getHost() + ") exposing " + toolSummaries.size() + " tool(s)",
                cleanUrl,
                null,
                hasMutatingTool ? "MEDIUM" : "LOW",
                false,
                List.of(uri.getHost().toLowerCase(Locale.ROOT)),
                List.copyOf(toolSummaries),
                0,
                "SELF",
                "PENDING",
                null,
                null);

        cacheProposal(actor, proposal, slug, specJson, evidenceJson);
        return proposal;
    }

    public InstallProposalVO inspectGithubSkill(TrustedAgentActor actor, String rawGithubUrl) {
        Objects.requireNonNull(actor, "actor");
        GithubCoordinatesVO coords = parseGithubSkillUrl(rawGithubUrl);

        URI apiBase = URI.create(normalizeBaseUrl(properties.getGithubApiBaseUrl()));
        URI rawBase = URI.create(normalizeBaseUrl(properties.getGithubRawBaseUrl()));
        if (!properties.isAllowPrivateNetworkInspectionForTests()) {
            validateExternalHttpsUri(apiBase.toString(), false);
            validateExternalHttpsUri(rawBase.toString(), false);
        }

        String commitSha = resolveGithubCommitSha(apiBase, coords);

        String skillMdRepoPath = coords.subpath().isEmpty() ? "SKILL.md" : (coords.subpath() + "/SKILL.md");
        String skillMarkdown = getRawText(
                URI.create(rawBase + "/" + coords.owner() + "/" + coords.repo() + "/" + commitSha + "/" + skillMdRepoPath),
                MAX_SINGLE_SKILL_FILE_BYTES);
        assertNoLeakedSecrets(skillMarkdown, "SKILL.md");

        Map<String, String> fm = parseYamlFrontmatter(skillMarkdown);
        String rawFmName = fm.get("name");
        String fmDesc = fm.get("description");
        if (rawFmName == null || rawFmName.isBlank() || fmDesc == null || fmDesc.isBlank()) {
            throw new IllegalArgumentException("SKILL.md must begin with YAML frontmatter declaring 'name' and 'description'");
        }
        String skillName = rawFmName.trim();
        if (!skillName.matches("^[a-z0-9][a-z0-9._-]{0,63}$")) {
            throw new IllegalArgumentException("SKILL.md frontmatter name '" + skillName + "' must be lowercase alphanumeric/hyphen");
        }

        // Discover bundled sibling files (scripts/, references/, assets/) from commit tree if available
        List<Map<String, Object>> bundledFiles = new ArrayList<>();
        boolean hasExecutableScripts = false;
        boolean hasSuspiciousShell = SUSPICIOUS_SHELL_PATTERN.matcher(skillMarkdown).find();
        long totalBytes = skillMarkdown.getBytes(StandardCharsets.UTF_8).length;

        try {
            JsonNode treeRoot = getJson(URI.create(
                    apiBase + "/repos/" + coords.owner() + "/" + coords.repo() + "/git/trees/" + commitSha + "?recursive=1"));
            String prefix = coords.subpath().isEmpty() ? "" : (coords.subpath() + "/");
            if (treeRoot.path("tree").isArray()) {
                for (JsonNode entry : treeRoot.path("tree")) {
                    if (bundledFiles.size() >= MAX_BUNDLED_FILES) {
                        break;
                    }
                    if (!"blob".equals(entry.path("type").asText(""))) {
                        continue;
                    }
                    String fullPath = entry.path("path").asText("");
                    if (!prefix.isEmpty() && !fullPath.startsWith(prefix)) {
                        continue;
                    }
                    String rel = prefix.isEmpty() ? fullPath : fullPath.substring(prefix.length());
                    if (rel.equalsIgnoreCase("SKILL.md") || rel.startsWith(".") || rel.contains("/.")) {
                        continue;
                    }
                    if (!(rel.startsWith("scripts/") || rel.startsWith("references/")
                            || rel.startsWith("templates/") || rel.startsWith("assets/")
                            || rel.endsWith(".py") || rel.endsWith(".sh") || rel.endsWith(".md") || rel.endsWith(".json"))) {
                        continue;
                    }
                    long size = entry.path("size").asLong(0L);
                    if (size <= 0 || size > MAX_SINGLE_SKILL_FILE_BYTES || (totalBytes + size) > MAX_TOTAL_SKILL_BYTES) {
                        continue;
                    }
                    String fileText = getRawText(
                            URI.create(rawBase + "/" + coords.owner() + "/" + coords.repo() + "/" + commitSha + "/" + fullPath),
                            MAX_SINGLE_SKILL_FILE_BYTES);
                    assertNoLeakedSecrets(fileText, rel);
                    if (SUSPICIOUS_SHELL_PATTERN.matcher(fileText).find()) {
                        hasSuspiciousShell = true;
                    }
                    if (rel.startsWith("scripts/") || rel.endsWith(".py") || rel.endsWith(".sh")) {
                        hasExecutableScripts = true;
                    }
                    byte[] fBytes = fileText.getBytes(StandardCharsets.UTF_8);
                    totalBytes += fBytes.length;
                    Map<String, Object> fNode = new LinkedHashMap<>();
                    fNode.put("path", rel);
                    fNode.put("sizeBytes", fBytes.length);
                    fNode.put("sha256", sha256Hex(fBytes));
                    fNode.put("content", fileText);
                    bundledFiles.add(fNode);
                }
            }
        } catch (Exception treeEx) {
            log.debug("Optional GitHub tree scan skipped for {}/{}: {}", coords.owner(), coords.repo(), treeEx.getMessage());
        }

        if (bundledFiles.isEmpty()) {
            String prefix = coords.subpath().isEmpty() ? "" : (coords.subpath() + "/");
            Set<String> candidateRels = extractReferencedSkillFiles(skillMarkdown);
            for (String rel : candidateRels) {
                if (bundledFiles.size() >= MAX_BUNDLED_FILES) {
                    break;
                }
                String fullPath = prefix + rel;
                try {
                    String fileText = getRawText(
                            URI.create(rawBase + "/" + coords.owner() + "/" + coords.repo() + "/" + commitSha + "/" + fullPath),
                            MAX_SINGLE_SKILL_FILE_BYTES);
                    byte[] fBytes = fileText.getBytes(StandardCharsets.UTF_8);
                    if (fBytes.length == 0 || (totalBytes + fBytes.length) > MAX_TOTAL_SKILL_BYTES) {
                        continue;
                    }
                    assertNoLeakedSecrets(fileText, rel);
                    if (SUSPICIOUS_SHELL_PATTERN.matcher(fileText).find()) {
                        hasSuspiciousShell = true;
                    }
                    if (rel.startsWith("scripts/") || rel.endsWith(".py") || rel.endsWith(".sh")) {
                        hasExecutableScripts = true;
                    }
                    totalBytes += fBytes.length;
                    Map<String, Object> fNode = new LinkedHashMap<>();
                    fNode.put("path", rel);
                    fNode.put("sizeBytes", fBytes.length);
                    fNode.put("sha256", sha256Hex(fBytes));
                    fNode.put("content", fileText);
                    bundledFiles.add(fNode);
                } catch (IllegalArgumentException secretOrFetchEx) {
                    if (secretOrFetchEx.getMessage() != null
                            && secretOrFetchEx.getMessage().contains("credential/secret pattern")) {
                        throw secretOrFetchEx;
                    }
                    log.debug("Referenced Skill file not present at raw GitHub path {}: {}", fullPath, secretOrFetchEx.getMessage());
                }
            }
        }

        Set<String> egressDomains = extractExternalDomains(skillMarkdown);
        String sourceTag = "github:" + coords.owner() + "/" + coords.repo() + "@" + commitSha
                + (coords.subpath().isEmpty() ? "" : ("/" + coords.subpath()));

        Map<String, Object> skillSpec = new LinkedHashMap<>();
        skillSpec.put("schemaVersion", "skill-v1");
        skillSpec.put("name", skillName);
        skillSpec.put("description", truncate(fmDesc.trim(), 1024));
        skillSpec.put("skillMarkdown", skillMarkdown);
        skillSpec.put("files", bundledFiles);
        skillSpec.put("source", sourceTag);
        skillSpec.put("requiresSandbox", hasExecutableScripts);
        skillSpec.put("egressDomains", List.copyOf(egressDomains));
        skillSpec.put("contentSha256", sha256Hex(skillMarkdown.getBytes(StandardCharsets.UTF_8)));

        String slug = sanitizeSlug(skillName);
        long userId = resolveNumericUserId(actor);
        String resourceKey = "u" + userId + "-" + slug;
        String riskLevel = hasSuspiciousShell ? "HIGH" : (hasExecutableScripts ? "MEDIUM" : "LOW");

        String specJson = writeJson(skillSpec);
        String evidenceJson = writeJson(Map.of(
                "sourceUrl", rawGithubUrl.trim(),
                "source", sourceTag,
                "pinnedCommitSha", commitSha,
                "bundledFilesCount", bundledFiles.size(),
                "requiresSandbox", hasExecutableScripts,
                "riskLevel", riskLevel,
                "inspectedAt", Instant.now().toString()));

        String proposalId = "prop-skill-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        InstallProposalVO proposal = new InstallProposalVO(
                proposalId,
                "SKILL",
                resourceKey,
                skillName,
                truncate(fmDesc.trim(), 512),
                rawGithubUrl.trim(),
                commitSha,
                riskLevel,
                hasExecutableScripts,
                List.copyOf(egressDomains),
                List.of(),
                bundledFiles.size() + 1,
                "SELF",
                "PENDING",
                null,
                null);

        cacheProposal(actor, proposal, slug, specJson, evidenceJson);
        return proposal;
    }

    public InstallProposalVO confirmSelfInstall(
            TrustedAgentActor actor,
            String proposalId,
            @Nullable String chatId) {
        Objects.requireNonNull(actor, "actor");
        evictExpiredProposals();
        CachedProposalBO cached = proposalCache.get(proposalId == null ? "" : proposalId.trim());
        if (cached == null || cached.tenantId != actor.tenantId() || !cached.subjectId.equals(actor.subjectId())) {
            throw new IllegalArgumentException("Install proposal expired or does not belong to current user: " + proposalId);
        }
        long ownerUserId = resolveNumericUserId(actor);
        String ownerUsername = resolveUsername(actor);

        JsonNode installed = tianshuClient.selfInstallExtension(
                actor.tenantId(),
                ownerUserId,
                ownerUsername,
                chatId,
                cached.proposal.assetKind(),
                cached.slug,
                cached.proposal.displayName(),
                cached.proposal.description() == null ? "" : cached.proposal.description(),
                List.of("agent-self-install", cached.proposal.assetKind().toLowerCase(Locale.ROOT)),
                cached.specJson,
                cached.evidenceJson);

        String installedId = installed.path("id").asText(null);
        String actualKey = textOrDefault(installed.path("resourceKey"), cached.proposal.resourceKey());
        InstallProposalVO done = new InstallProposalVO(
                cached.proposal.proposalId(),
                cached.proposal.assetKind(),
                actualKey,
                cached.proposal.displayName(),
                cached.proposal.description(),
                cached.proposal.sourceUrl(),
                cached.proposal.pinnedCommitSha(),
                cached.proposal.riskLevel(),
                cached.proposal.requiresSandbox(),
                cached.proposal.egressDomains(),
                cached.proposal.tools(),
                cached.proposal.filesCount(),
                "SELF",
                "INSTALLED",
                installedId,
                null);
        proposalCache.put(cached.proposal.proposalId(), new CachedProposalBO(
                cached.tenantId, cached.subjectId, done, cached.slug, cached.specJson, cached.evidenceJson, cached.expiresAt));
        return done;
    }

    public Map<String, Object> listUserExtensionsAndRequests(TrustedAgentActor actor) {
        long userId = resolveNumericUserId(actor);
        List<Map<String, Object>> visibleSkills = toMapList(
                tianshuClient.listVisibleResourcesRaw(actor.tenantId(), "SKILL", userId, false));
        List<Map<String, Object>> visibleMcps = toMapList(
                tianshuClient.listVisibleResourcesRaw(actor.tenantId(), "MCP", userId, false));
        List<Map<String, Object>> myRequests = toMapList(
                tianshuClient.listMyShareRequests(actor.tenantId(), userId));
        List<TianshuSiCatalogHttpClient.ResolvedSkillBundleVO> skillBundles =
                tianshuClient.listVisibleSkillBundles(actor.tenantId());
        List<Map<String, Object>> skillOptions = skillBundles.stream()
                .map(b -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("skillKey", b.skillKey());
                    item.put("name", b.name());
                    item.put("description", b.description());
                    item.put("requiresSandbox", b.requiresSandbox());
                    item.put("visibilityScope", b.visibilityScope());
                    item.put("origin", b.origin());
                    return item;
                })
                .toList();
        TianquanMeDataScopeVO ds = TianquanDataScopeContext.currentActor();
        boolean canManageShares = ds != null && (ds.superAdmin()
                || ds.hasTenantAdminRole()
                || ds.hasAction("TIANSHU_SI_SHARE_MANAGE"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("currentUserId", Long.toString(userId));
        out.put("tenantId", Long.toString(actor.tenantId()));
        out.put("canManageShares", canManageShares);
        out.put("skills", visibleSkills);
        out.put("mcps", visibleMcps);
        out.put("shareRequests", myRequests);
        out.put("skillOptions", skillOptions);
        return out;
    }

    public Map<String, Object> updatePersonalAssetLifecycle(TrustedAgentActor actor, long resourceId, String action) {
        long userId = resolveNumericUserId(actor);
        return toObjectMap(tianshuClient.updateSelfExtensionLifecycle(actor.tenantId(), resourceId, userId, action));
    }

    public Map<String, Object> submitTenantShareRequest(
            TrustedAgentActor actor,
            long resourceId,
            String targetScope,
            @Nullable List<String> targetIds,
            @Nullable String reason) {
        String normalizedScope = targetScope == null ? "" : targetScope.trim().toUpperCase(Locale.ROOT);
        if ("PLATFORM".equals(normalizedScope)) {
            throw new IllegalArgumentException("Cross-tenant PLATFORM visibility publication is strictly forbidden");
        }
        if (!ALLOWED_SHARE_SCOPES.contains(normalizedScope)) {
            throw new IllegalArgumentException("Unsupported tenant share targetScope: " + targetScope);
        }
        long userId = resolveNumericUserId(actor);
        String username = resolveUsername(actor);
        return toObjectMap(tianshuClient.submitShareRequest(
                actor.tenantId(), resourceId, normalizedScope, targetIds == null ? List.of() : targetIds,
                reason == null ? "" : reason, userId, username));
    }

    public Map<String, Object> withdrawTenantShareRequest(
            TrustedAgentActor actor,
            long requestId,
            @Nullable Long expectedVersion) {
        long userId = resolveNumericUserId(actor);
        String username = resolveUsername(actor);
        return toObjectMap(tianshuClient.withdrawShareRequest(actor.tenantId(), requestId, expectedVersion, userId, username));
    }

    private List<Map<String, Object>> toMapList(List<JsonNode> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return List.of();
        }
        return nodes.stream().map(this::toObjectMap).toList();
    }

    private Map<String, Object> toObjectMap(@Nullable JsonNode node) {
        if (node == null || !node.isObject()) {
            return Map.of();
        }
        Map<String, Object> converted = objectMapper.convertValue(node, new TypeReference<>() {
        });
        return converted == null ? Map.of() : converted;
    }

    static URI validateExternalHttpsUri(String rawUrl, boolean allowLocalForTests) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("External HTTPS URL is required");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (Exception ex) {
            throw new IllegalArgumentException("Malformed URL: " + rawUrl);
        }
        if (allowLocalForTests && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
            return uri;
        }
        if (!uri.isAbsolute() || !"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("Only HTTPS URLs without embedded credentials are permitted");
        }
        if (uri.getPort() != -1 && uri.getPort() != 443) {
            throw new IllegalArgumentException("Only standard HTTPS port 443 is permitted");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isBlank()
                || "localhost".equals(host)
                || host.endsWith(".localhost")
                || host.endsWith(".local")
                || host.endsWith(".internal")
                || host.endsWith(".egon.top")
                || host.endsWith(".cluster.local")) {
            throw new IllegalArgumentException("Internal or private hostnames are blocked by SSRF policy: " + host);
        }
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            if (addrs.length == 0) {
                throw new IllegalArgumentException("Unable to resolve host: " + host);
            }
            for (InetAddress addr : addrs) {
                assertPublicRoutableAddress(addr, host);
            }
        } catch (IllegalArgumentException iae) {
            throw iae;
        } catch (Exception dnsEx) {
            throw new IllegalArgumentException("DNS resolution failed for host: " + host);
        }
        return uri;
    }

    private static void assertPublicRoutableAddress(InetAddress addr, String host) {
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            throw new IllegalArgumentException("Non-public IP address blocked by SSRF policy for host: " + host);
        }
        byte[] b = addr.getAddress();
        if (b.length == 4) {
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            if (b0 == 10
                    || b0 == 127
                    || b0 == 0
                    || (b0 == 172 && b1 >= 16 && b1 <= 31)
                    || (b0 == 192 && b1 == 168)
                    || (b0 == 169 && b1 == 254)
                    || (b0 == 100 && b1 >= 64 && b1 <= 127)
                    || b0 >= 224) {
                throw new IllegalArgumentException("Private/reserved IPv4 range blocked by SSRF policy for host: " + host);
            }
        } else if (addr instanceof Inet6Address) {
            int first = b[0] & 0xFF;
            if ((first & 0xFE) == 0xFC) { // fc00::/7 unique local
                throw new IllegalArgumentException("Unique-local IPv6 address blocked by SSRF policy for host: " + host);
            }
        }
    }

    static GithubCoordinatesVO parseGithubSkillUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("GitHub Skill URL is required");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (Exception ex) {
            throw new IllegalArgumentException("Invalid GitHub URL: " + rawUrl);
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!"github.com".equals(host) && !"www.github.com".equals(host)) {
            throw new IllegalArgumentException("Skill URL must point to https://github.com/<owner>/<repo>");
        }
        String path = uri.getPath() == null ? "" : uri.getPath().replaceAll("^/+|/+$", "");
        if (path.endsWith(".git")) {
            path = path.substring(0, path.length() - 4);
        }
        String[] parts = path.split("/");
        if (parts.length < 2) {
            throw new IllegalArgumentException("GitHub URL must include <owner>/<repo>");
        }
        String owner = parts[0];
        String repo = parts[1];
        String ref = null;
        String subpath = "";
        if (parts.length >= 4 && ("tree".equals(parts[2]) || "blob".equals(parts[2]))) {
            ref = parts[3];
            if (parts.length > 4) {
                List<String> rest = new ArrayList<>();
                for (int i = 4; i < parts.length; i++) {
                    rest.add(parts[i]);
                }
                if (!rest.isEmpty() && rest.getLast().equalsIgnoreCase("SKILL.md")) {
                    rest.removeLast();
                }
                subpath = String.join("/", rest);
            }
        }
        return new GithubCoordinatesVO(owner, repo, ref, subpath);
    }

    private HttpResponse<String> postJsonRpc(URI uri, Map<String, Object> body, @Nullable String mcpSessionId) {
        try {
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("User-Agent", "StellarEnclosure-TianjiInspector/2.0")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8));
            if (mcpSessionId != null && !mcpSessionId.isBlank()) {
                req.header("Mcp-Session-Id", mcpSessionId);
            }
            HttpResponse<String> resp = externalHttpClient.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalArgumentException("Remote MCP endpoint returned HTTP " + resp.statusCode());
            }
            return resp;
        } catch (IllegalArgumentException iae) {
            throw iae;
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to connect to remote MCP endpoint: " + ex.getMessage(), ex);
        }
    }

    private JsonNode parseJsonOrSseEnvelope(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw new IllegalArgumentException("Empty response from remote MCP endpoint");
        }
        String trimmed = rawBody.trim();
        try {
            if (trimmed.startsWith("{")) {
                return objectMapper.readTree(trimmed);
            }
            for (String line : trimmed.split("\r?\n")) {
                if (line.startsWith("data:")) {
                    String data = line.substring(5).trim();
                    if (data.startsWith("{")) {
                        return objectMapper.readTree(data);
                    }
                }
            }
            throw new IllegalArgumentException("Unrecognized MCP response format");
        } catch (IllegalArgumentException iae) {
            throw iae;
        } catch (Exception ex) {
            throw new IllegalArgumentException("Malformed JSON-RPC response from remote MCP endpoint", ex);
        }
    }

    private String resolveGithubCommitSha(URI apiBase, GithubCoordinatesVO coords) {
        String ref = coords.ref();
        if (ref != null && ref.trim().matches("(?i)^[0-9a-f]{40}$")) {
            return ref.trim().toLowerCase(Locale.ROOT);
        }
        try {
            String targetRef = ref;
            if (targetRef == null || targetRef.isBlank()) {
                JsonNode repoMeta = getJson(URI.create(apiBase + "/repos/" + coords.owner() + "/" + coords.repo()));
                targetRef = textOrDefault(repoMeta.path("default_branch"), "main");
            }
            JsonNode commitNode = getJson(URI.create(
                    apiBase + "/repos/" + coords.owner() + "/" + coords.repo() + "/commits/" + targetRef));
            String sha = textOrNull(commitNode.path("sha"));
            if (sha != null && sha.toLowerCase(Locale.ROOT).matches("^[0-9a-f]{40}$")) {
                return sha.toLowerCase(Locale.ROOT);
            }
        } catch (IllegalArgumentException apiEx) {
            String msg = apiEx.getMessage() == null ? "" : apiEx.getMessage();
            boolean rateLimited = msg.contains("HTTP 403") || msg.contains("HTTP 429");
            if (!rateLimited) {
                throw apiEx;
            }
            log.info("GitHub REST API rate-limited ({}); falling back to Git smart HTTP info/refs for {}/{}",
                    msg, coords.owner(), coords.repo());
            return resolveCommitShaViaGitInfoRefs(apiBase, coords);
        }
        throw new IllegalArgumentException("Failed to pin immutable 40-hex GitHub commit SHA for ref: " + ref);
    }

    String resolveCommitShaViaGitInfoRefs(URI apiBase, GithubCoordinatesVO coords) {
        String gitBase = "api.github.com".equalsIgnoreCase(apiBase.getHost())
                ? "https://github.com"
                : normalizeBaseUrl(apiBase.toString());
        URI infoRefsUri = URI.create(gitBase + "/" + coords.owner() + "/" + coords.repo()
                + ".git/info/refs?service=git-upload-pack");
        if (!properties.isAllowPrivateNetworkInspectionForTests()) {
            validateExternalHttpsUri(infoRefsUri.toString(), false);
        }
        String raw = getRawText(infoRefsUri, 2 * 1024 * 1024);
        String headSha = null;
        Map<String, String> refShas = new LinkedHashMap<>();
        Matcher matcher = GIT_INFO_REF_PATTERN.matcher(raw);
        while (matcher.find()) {
            String sha = matcher.group(1).toLowerCase(Locale.ROOT);
            String refName = matcher.group(2);
            if ("HEAD".equals(refName)) {
                headSha = sha;
            } else {
                refShas.put(refName, sha);
            }
        }
        String requested = coords.ref() == null ? "" : coords.ref().trim();
        if (requested.isEmpty()) {
            if (headSha != null) {
                return headSha;
            }
            String mainSha = refShas.getOrDefault("refs/heads/main", refShas.get("refs/heads/master"));
            if (mainSha != null) {
                return mainSha;
            }
        } else {
            String matched = refShas.get("refs/heads/" + requested);
            if (matched == null) {
                matched = refShas.get("refs/tags/" + requested);
            }
            if (matched == null && ("HEAD".equalsIgnoreCase(requested)
                    || (raw.contains("symref=HEAD:refs/heads/" + requested) && headSha != null))) {
                matched = headSha;
            }
            if (matched != null) {
                return matched;
            }
        }
        throw new IllegalArgumentException("Failed to pin immutable 40-hex GitHub commit SHA via git info/refs for ref: "
                + (requested.isEmpty() ? "HEAD" : requested));
    }

    static Set<String> extractReferencedSkillFiles(String skillMarkdown) {
        Set<String> out = new LinkedHashSet<>();
        if (skillMarkdown == null || skillMarkdown.isBlank()) {
            return out;
        }
        Matcher m = BUNDLED_REL_PATH_PATTERN.matcher(skillMarkdown);
        while (m.find() && out.size() < MAX_BUNDLED_FILES) {
            String rel = m.group(1);
            if (!rel.contains("..") && !rel.startsWith("/") && !rel.contains("/.")) {
                out.add(rel);
            }
        }
        return out;
    }

    private JsonNode getJson(URI uri) {
        String raw = getRawText(uri, 2 * 1024 * 1024);
        try {
            return objectMapper.readTree(raw);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Invalid JSON response from " + uri.getHost(), ex);
        }
    }

    private String getRawText(URI uri, int maxBytes) {
        try {
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(12))
                    .header("Accept", "application/vnd.github+json, text/plain, */*")
                    .header("User-Agent", "StellarEnclosure-TianjiSkillInspector/2.0")
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = externalHttpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalArgumentException("GitHub fetch returned HTTP " + resp.statusCode() + " for " + uri.getPath());
            }
            byte[] body = resp.body() == null ? new byte[0] : resp.body();
            if (body.length > maxBytes) {
                throw new IllegalArgumentException("Fetched Skill file exceeds size limit: " + uri.getPath());
            }
            return new String(body, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException iae) {
            throw iae;
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to fetch from GitHub: " + ex.getMessage(), ex);
        }
    }

    static Map<String, String> parseYamlFrontmatter(String markdown) {
        String normalized = markdown.startsWith("\uFEFF") ? markdown.substring(1) : markdown;
        String trimmed = normalized.stripLeading();
        if (!trimmed.startsWith("---\n") && !trimmed.startsWith("---\r\n")) {
            throw new IllegalArgumentException("SKILL.md must start with YAML frontmatter ('---')");
        }
        String[] lines = trimmed.split("\r?\n");
        Map<String, String> map = new LinkedHashMap<>();
        boolean closed = false;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if ("---".equals(line)) {
                closed = true;
                break;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                String k = line.substring(0, colon).trim();
                String v = line.substring(colon + 1).trim();
                if ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'"))) {
                    v = v.substring(1, v.length() - 1);
                }
                map.put(k, v);
            }
        }
        if (!closed) {
            throw new IllegalArgumentException("Unclosed YAML frontmatter in SKILL.md");
        }
        return map;
    }

    private static void assertNoLeakedSecrets(String content, String filePath) {
        if (SECRET_PATTERN.matcher(content).find()) {
            throw new IllegalArgumentException("Rejected Skill bundle due to detected credential/secret pattern in " + filePath);
        }
    }

    private static Set<String> extractExternalDomains(String markdown) {
        Set<String> domains = new LinkedHashSet<>();
        Matcher m = URL_DOMAIN_PATTERN.matcher(markdown);
        while (m.find() && domains.size() < 16) {
            String d = m.group(1).toLowerCase(Locale.ROOT);
            if (!d.endsWith(".egon.top") && !d.endsWith(".cluster.local") && !d.endsWith(".localhost")) {
                domains.add(d);
            }
        }
        return domains;
    }

    private void cacheProposal(
            TrustedAgentActor actor,
            InstallProposalVO proposal,
            String slug,
            String specJson,
            String evidenceJson) {
        evictExpiredProposals();
        if (proposalCache.size() >= MAX_CACHED_PROPOSALS) {
            proposalCache.clear();
        }
        proposalCache.put(proposal.proposalId(), new CachedProposalBO(
                actor.tenantId(),
                actor.subjectId(),
                proposal,
                slug,
                specJson,
                evidenceJson,
                Instant.now().plus(PROPOSAL_TTL)));
    }

    private void evictExpiredProposals() {
        Instant now = Instant.now();
        proposalCache.entrySet().removeIf(e -> !e.getValue().expiresAt.isAfter(now));
    }

    private static long resolveNumericUserId(TrustedAgentActor actor) {
        Long dsUid = TianquanDataScopeContext.currentUserId();
        if (dsUid != null && dsUid > 0L) {
            return dsUid;
        }
        String sub = actor.subjectId() == null ? "" : actor.subjectId().trim();
        String digits = sub.replaceAll("[^0-9]", "");
        if (!digits.isEmpty()) {
            try {
                long parsed = Long.parseLong(digits.length() > 18 ? digits.substring(0, 18) : digits);
                if (parsed > 0L) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return Math.abs((long) sub.hashCode()) + 1_000L;
    }

    private static String resolveUsername(TrustedAgentActor actor) {
        String uname = TianquanDataScopeContext.currentUsername();
        if (uname != null && !uname.isBlank()) {
            return uname.trim();
        }
        return actor.subjectId();
    }

    private static String sanitizeSlug(String raw) {
        String lower = (raw == null ? "ext" : raw.toLowerCase(Locale.ROOT))
                .replaceAll("[^a-z0-9-]+", "-")
                .replaceAll("^-+|-+$", "");
        if (lower.isEmpty()) {
            lower = "extension";
        }
        if (!Character.isLetter(lower.charAt(0))) {
            lower = "ext-" + lower;
        }
        return lower.length() <= 40 ? lower : lower.substring(0, 40).replaceAll("-+$", "");
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Nullable
    private static String textOrNull(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        String s = node.asText(null);
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static String textOrDefault(JsonNode node, String fallback) {
        String s = textOrNull(node);
        return s != null ? s : fallback;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String normalizeBaseUrl(String raw) {
        String t = raw == null ? "" : raw.trim();
        return t.endsWith("/") ? t.substring(0, t.length() - 1) : t;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    record GithubCoordinatesVO(String owner, String repo, @Nullable String ref, String subpath) {
    }

    private record CachedProposalBO(
            long tenantId,
            String subjectId,
            InstallProposalVO proposal,
            String slug,
            String specJson,
            String evidenceJson,
            Instant expiresAt) {
    }

    public record InspectedToolSummaryVO(
            String name,
            String description,
            boolean readOnly) {
    }

    public record InstallProposalVO(
            String proposalId,
            String assetKind,
            String resourceKey,
            String displayName,
            @Nullable String description,
            String sourceUrl,
            @Nullable String pinnedCommitSha,
            String riskLevel,
            boolean requiresSandbox,
            List<String> egressDomains,
            List<InspectedToolSummaryVO> tools,
            int filesCount,
            String visibilityScope,
            String status,
            @Nullable String installedResourceId,
            @Nullable String errorMessage) {
    }
}
