package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;


import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.ArtifactViewVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiAgentObjectStorageService.LoadedAttachmentVO;
import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO.TianjiAgentStreamObserver;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiKataSandboxHttpClient.SandboxExecutionCommandVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiKataSandboxHttpClient.SandboxExecutionResultVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiKataSandboxHttpClient.SandboxInputFileVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiKataSandboxHttpClient.SandboxRawArtifactVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianshuSiCatalogHttpClient.ResolvedSkillBundleVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianshuSiCatalogHttpClient.SkillBundledFileVO;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Progressive {@code skill-v1} tool suite ({@code load_skill}, {@code read_skill_file},
 * {@code run_skill_script}) implementing Anthropic-style Agent Skills progressive disclosure:
 * system prompt holds only {@code skillKey + description}, while full {@code SKILL.md}, bundled
 * references, and Kata microVM script executions are loaded on demand.
 */
@Slf4j
public final class TianjiProgressiveSkillTools {

    public static final String TOOL_LOAD_SKILL = "load_skill";
    public static final String TOOL_READ_SKILL_FILE = "read_skill_file";
    public static final String TOOL_RUN_SKILL_SCRIPT = "run_skill_script";

    private static final String LOAD_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "skillKey": {
                  "type": "string",
                  "description": "Skill key from <available_skills> to load full SKILL.md instructions and file manifest"
                }
              },
              "required": ["skillKey"]
            }
            """;

    private static final String READ_FILE_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "skillKey": {"type": "string", "description": "Skill key"},
                "path": {"type": "string", "description": "Relative file path inside the skill bundle (e.g. references/guide.md)"}
              },
              "required": ["skillKey", "path"]
            }
            """;

    private static final String RUN_SCRIPT_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "skillKey": {"type": "string", "description": "Skill key"},
                "scriptPath": {"type": "string", "description": "Relative script path inside the skill bundle (e.g. scripts/run.py)"},
                "args": {
                  "type": "array",
                  "items": {"type": "string"},
                  "description": "Command-line arguments passed to the script"
                },
                "packages": {
                  "type": "array",
                  "items": {"type": "string"},
                  "description": "Optional Python packages required by the script"
                }
              },
              "required": ["skillKey", "scriptPath"]
            }
            """;

    private final Map<String, ResolvedSkillBundleVO> skillsByKey;
    @Nullable
    private final TianjiKataSandboxHttpClient sandboxClient;
    @Nullable
    private final TianjiAgentObjectStorageService storageService;
    private final ObjectMapper objectMapper;
    private final TrustedAgentActor actor;
    private final String chatId;
    private final List<LoadedAttachmentVO> turnAttachments;
    private final String runId;
    @Nullable
    private final String parentRunId;
    private final int depth;
    private final TianjiAgentStreamObserver observer;
    private final TianjiSandboxBudget budget;

    private final List<TianjiAgentToolTraceVO> traces = new CopyOnWriteArrayList<>();
    private final List<ArtifactViewVO> generatedArtifacts = new CopyOnWriteArrayList<>();

    public TianjiProgressiveSkillTools(
            List<ResolvedSkillBundleVO> visibleSkills,
            @Nullable TianjiKataSandboxHttpClient sandboxClient,
            @Nullable TianjiAgentObjectStorageService storageService,
            ObjectMapper objectMapper,
            TrustedAgentActor actor,
            String chatId,
            List<LoadedAttachmentVO> turnAttachments,
            String runId,
            @Nullable String parentRunId,
            int depth,
            TianjiAgentStreamObserver observer) {
        this(visibleSkills, sandboxClient, storageService, objectMapper, actor, chatId,
                turnAttachments, runId, parentRunId, depth, observer, new TianjiSandboxBudget(50, 35));
    }

    public TianjiProgressiveSkillTools(
            List<ResolvedSkillBundleVO> visibleSkills,
            @Nullable TianjiKataSandboxHttpClient sandboxClient,
            @Nullable TianjiAgentObjectStorageService storageService,
            ObjectMapper objectMapper,
            TrustedAgentActor actor,
            String chatId,
            List<LoadedAttachmentVO> turnAttachments,
            String runId,
            @Nullable String parentRunId,
            int depth,
            TianjiAgentStreamObserver observer,
            TianjiSandboxBudget budget) {
        Map<String, ResolvedSkillBundleVO> map = new LinkedHashMap<>();
        if (visibleSkills != null) {
            for (ResolvedSkillBundleVO s : visibleSkills) {
                map.putIfAbsent(s.skillKey(), s);
                if (s.name() != null && !s.name().isBlank()) {
                    map.putIfAbsent(s.name(), s);
                }
            }
        }
        this.skillsByKey = Map.copyOf(map);
        this.sandboxClient = sandboxClient;
        this.storageService = storageService;
        this.objectMapper = objectMapper;
        this.actor = actor;
        this.chatId = chatId;
        this.turnAttachments = turnAttachments == null ? List.of() : List.copyOf(turnAttachments);
        this.runId = runId;
        this.parentRunId = parentRunId;
        this.depth = depth;
        this.observer = observer;
        this.budget = budget;
    }

    public List<ToolCallback> callbacks() {
        List<ToolCallback> list = new ArrayList<>();
        list.add(new LoadSkillCallback());
        list.add(new ReadSkillFileCallback());
        if (sandboxClient != null) {
            list.add(new RunSkillScriptCallback());
        }
        return List.copyOf(list);
    }

    public List<TianjiAgentToolTraceVO> traces() {
        return List.copyOf(traces);
    }

    public List<ArtifactViewVO> generatedArtifacts() {
        return List.copyOf(generatedArtifacts);
    }

    private final class LoadSkillCallback implements ToolCallback {

        @Override
        public ToolDefinition getToolDefinition() {
            return ToolDefinition.builder()
                    .name(TOOL_LOAD_SKILL)
                    .description("Load full SKILL.md instructions and bundled file list for an available skill.")
                    .inputSchema(LOAD_SCHEMA)
                    .build();
        }

        @Override
        public String call(String toolInput) {
            long start = System.currentTimeMillis();
            String callId = "skill-" + UUID.randomUUID().toString().substring(0, 12);
            String safeArgs = toolInput == null || toolInput.isBlank() ? "{}" : toolInput;
            String skillKey = "";
            try {
                skillKey = objectMapper.readTree(safeArgs).path("skillKey").asText("").trim();
            } catch (Exception ignored) {
            }
            observer.onToolCallStarted(new TianjiAgentToolTraceVO(
                    callId, "SKILL", TOOL_LOAD_SKILL, skillKey, runId, parentRunId, depth, safeArgs,
                    null, 0, 0L, "RUNNING", List.of()));

            ResolvedSkillBundleVO bundle = skillsByKey.get(skillKey);
            long latency = System.currentTimeMillis() - start;
            if (bundle == null) {
                TianjiAgentToolTraceVO miss = new TianjiAgentToolTraceVO(
                        callId, "SKILL", TOOL_LOAD_SKILL, skillKey, runId, parentRunId, depth, safeArgs,
                        "Skill not found: " + skillKey, 0, latency, "FAILED", List.of());
                traces.add(miss);
                observer.onToolCallFinished(miss);
                return "{\"error\":\"Skill not found or not visible: " + skillKey.replace("\"", "'") + "\"}";
            }

            List<String> filePaths = bundle.files().stream().map(SkillBundledFileVO::path).toList();
            TianjiAgentToolTraceVO ok = new TianjiAgentToolTraceVO(
                    callId, "SKILL", TOOL_LOAD_SKILL, bundle.skillKey(), runId, parentRunId, depth, safeArgs,
                    "Loaded SKILL.md (" + filePaths.size() + " bundled files)", 1, latency, "SUCCEEDED", List.of());
            traces.add(ok);
            observer.onToolCallFinished(ok);
            try {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("skillKey", bundle.skillKey());
                out.put("name", bundle.name());
                out.put("version", bundle.version());
                out.put("requiresSandbox", bundle.requiresSandbox());
                out.put("skillMarkdown", bundle.skillMarkdown());
                out.put("files", filePaths);
                return objectMapper.writeValueAsString(out);
            } catch (Exception ex) {
                return bundle.skillMarkdown();
            }
        }
    }

    private final class ReadSkillFileCallback implements ToolCallback {

        @Override
        public ToolDefinition getToolDefinition() {
            return ToolDefinition.builder()
                    .name(TOOL_READ_SKILL_FILE)
                    .description("Read a bundled reference, template, or script file inside a loaded skill-v1 package.")
                    .inputSchema(READ_FILE_SCHEMA)
                    .build();
        }

        @Override
        public String call(String toolInput) {
            long start = System.currentTimeMillis();
            String callId = "skillf-" + UUID.randomUUID().toString().substring(0, 12);
            String safeArgs = toolInput == null || toolInput.isBlank() ? "{}" : toolInput;
            String skillKey = "";
            String path = "";
            try {
                JsonNode n = objectMapper.readTree(safeArgs);
                skillKey = n.path("skillKey").asText("").trim();
                path = n.path("path").asText("").trim();
            } catch (Exception ignored) {
            }
            String target = skillKey + ":" + path;
            observer.onToolCallStarted(new TianjiAgentToolTraceVO(
                    callId, "SKILL", TOOL_READ_SKILL_FILE, target, runId, parentRunId, depth, safeArgs,
                    null, 0, 0L, "RUNNING", List.of()));

            ResolvedSkillBundleVO bundle = skillsByKey.get(skillKey);
            String searchPath = path;
            SkillBundledFileVO matched = bundle == null ? null : bundle.files().stream()
                    .filter(f -> f.path().equals(searchPath))
                    .findFirst()
                    .orElse(null);
            long latency = System.currentTimeMillis() - start;
            if (matched == null) {
                TianjiAgentToolTraceVO fail = new TianjiAgentToolTraceVO(
                        callId, "SKILL", TOOL_READ_SKILL_FILE, target, runId, parentRunId, depth, safeArgs,
                        "Bundled file not found", 0, latency, "FAILED", List.of());
                traces.add(fail);
                observer.onToolCallFinished(fail);
                return "{\"error\":\"Bundled file not found: " + target.replace("\"", "'") + "\"}";
            }
            String content = matched.isBase64()
                    ? new String(Base64.getDecoder().decode(matched.content()), StandardCharsets.UTF_8)
                    : matched.content();
            TianjiAgentToolTraceVO ok = new TianjiAgentToolTraceVO(
                    callId, "SKILL", TOOL_READ_SKILL_FILE, target, runId, parentRunId, depth, safeArgs,
                    "Read " + content.length() + " chars", 1, latency, "SUCCEEDED", List.of());
            traces.add(ok);
            observer.onToolCallFinished(ok);
            try {
                return objectMapper.writeValueAsString(Map.of(
                        "skillKey", bundle.skillKey(),
                        "path", matched.path(),
                        "content", content));
            } catch (Exception ex) {
                return content;
            }
        }
    }

    private final class RunSkillScriptCallback implements ToolCallback {

        @Override
        public ToolDefinition getToolDefinition() {
            return ToolDefinition.builder()
                    .name(TOOL_RUN_SKILL_SCRIPT)
                    .description("Execute a bundled script from a skill-v1 package inside the isolated Kata Containers microVM sandbox.")
                    .inputSchema(RUN_SCRIPT_SCHEMA)
                    .build();
        }

        @Override
        public String call(String toolInput) {
            long start = System.currentTimeMillis();
            String callId = "skillsbx-" + UUID.randomUUID().toString().substring(0, 12);
            String safeArgs = toolInput == null || toolInput.isBlank() ? "{}" : toolInput;
            String skillKey = "";
            String scriptPath = "";
            List<String> args = new ArrayList<>();
            List<String> packages = new ArrayList<>();
            try {
                JsonNode n = objectMapper.readTree(safeArgs);
                skillKey = n.path("skillKey").asText("").trim();
                scriptPath = n.path("scriptPath").asText("").trim();
                if (n.path("args").isArray()) {
                    n.path("args").forEach(a -> args.add(a.asText("")));
                }
                if (n.path("packages").isArray()) {
                    n.path("packages").forEach(p -> {
                        if (p.isTextual() && !p.asText().isBlank()) {
                            packages.add(p.asText().trim());
                        }
                    });
                }
            } catch (Exception ignored) {
            }
            String target = skillKey + ":" + scriptPath;
            observer.onToolCallStarted(new TianjiAgentToolTraceVO(
                    callId, "SANDBOX", TOOL_RUN_SKILL_SCRIPT, target, runId, parentRunId, depth, safeArgs,
                    null, 0, 0L, "RUNNING", List.of()));

            ResolvedSkillBundleVO bundle = skillsByKey.get(skillKey);
            if (bundle == null || sandboxClient == null) {
                long latency = System.currentTimeMillis() - start;
                TianjiAgentToolTraceVO fail = new TianjiAgentToolTraceVO(
                        callId, "SANDBOX", TOOL_RUN_SKILL_SCRIPT, target, runId, parentRunId, depth, safeArgs,
                        "Skill or sandbox unavailable", 0, latency, "FAILED", List.of());
                traces.add(fail);
                observer.onToolCallFinished(fail);
                return "{\"error\":\"Skill not found or sandbox unavailable\"}";
            }

            try {
                TianjiWorkspaceService.ensureActive(observer::isCancelled);
                budget.consume();
                List<SandboxInputFileVO> stagedFiles = new ArrayList<>();
                stagedFiles.add(new SandboxInputFileVO("SKILL.md", bundle.skillMarkdown().getBytes(StandardCharsets.UTF_8)));
                for (SkillBundledFileVO f : bundle.files()) {
                    byte[] raw = f.isBase64()
                            ? Base64.getDecoder().decode(f.content())
                            : f.content().getBytes(StandardCharsets.UTF_8);
                    stagedFiles.add(new SandboxInputFileVO(f.path(), raw));
                }
                for (LoadedAttachmentVO att : turnAttachments) {
                    stagedFiles.add(new SandboxInputFileVO("input/" + att.meta().fileName(), att.bytes()));
                }

                String lang = scriptPath.endsWith(".sh") ? "bash" : "python";
                SandboxExecutionResultVO res = sandboxClient.execute(new SandboxExecutionCommandVO(
                        callId, lang, null, scriptPath, args, stagedFiles, packages, budget.timeoutSeconds()));
                TianjiWorkspaceService.ensureActive(observer::isCancelled);

                List<Map<String, Object>> artifactSummaries = new ArrayList<>();
                if (storageService != null) {
                    for (SandboxRawArtifactVO rawArt : res.artifacts()) {
                        ArtifactViewVO stored = storageService.storeSandboxArtifact(
                                actor, chatId, rawArt.fileName(), rawArt.mimeType(), rawArt.bytes());
                        generatedArtifacts.add(stored);
                        observer.onArtifact(stored);
                        artifactSummaries.add(Map.of(
                                "artifactId", stored.artifactId(),
                                "fileName", stored.fileName(),
                                "mimeType", stored.mimeType(),
                                "sizeBytes", stored.sizeBytes()));
                    }
                }

                long latency = System.currentTimeMillis() - start;
                String status = res.timedOut() ? "TIMED_OUT" : res.exitCode() == 0 ? "SUCCEEDED" : "FAILED";
                TianjiAgentToolTraceVO done = new TianjiAgentToolTraceVO(
                        callId, "SANDBOX", TOOL_RUN_SKILL_SCRIPT, target, runId, parentRunId, depth, safeArgs,
                        "exit=" + res.exitCode() + " kernel=" + res.kernel(), artifactSummaries.size(), latency, status, List.of());
                traces.add(done);
                observer.onToolCallFinished(done);

                Map<String, Object> out = new LinkedHashMap<>();
                out.put("execId", res.execId());
                out.put("durationMs", res.durationMs());
                out.put("sandboxId", res.sandboxHost());
                out.put("exitCode", res.exitCode());
                out.put("timedOut", res.timedOut());
                out.put("kernel", res.kernel());
                out.put("stdout", res.stdout());
                out.put("stderr", res.stderr());
                out.put("artifacts", artifactSummaries);
                return objectMapper.writeValueAsString(out);
            } catch (Exception ex) {
                long latency = System.currentTimeMillis() - start;
                String codeName = ex instanceof TianjiWorkspaceService.WorkspaceException known
                        ? known.code() : "SANDBOX_UNAVAILABLE";
                String msg = "CANCELLED".equals(codeName) ? "CANCELLED" : "FAILED";
                TianjiAgentToolTraceVO fail = new TianjiAgentToolTraceVO(
                        callId, "SANDBOX", TOOL_RUN_SKILL_SCRIPT, target, runId, parentRunId, depth, safeArgs,
                        codeName, 0, latency, msg, List.of());
                traces.add(fail);
                observer.onToolCallFinished(fail);
                return "{\"error\":\"Sandbox execution failed\",\"errorCode\":\"" + codeName + "\"}";
            }
        }
    }
}
