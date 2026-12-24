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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Spring AI {@link ToolCallback} executing isolated Python or Bash code inside a hardware-virtualized
 * Kata Containers ({@code kata-clh}) microVM, staging any turn attachments into {@code input/<name>}
 * and persisting generated charts/files into Ceph S3 ({@code agent-artifacts/}).
 */
@Slf4j
public class TianjiCodeExecToolCallback implements ToolCallback {

    public static final String TOOL_NAME = "code_exec";
    private static final String SCHEMA = """
            {
              "type": "object",
              "properties": {
                "language": {
                  "type": "string",
                  "enum": ["python", "bash"],
                  "description": "Execution language (default: python)"
                },
                "code": {
                  "type": "string",
                  "description": "Python or Bash code to run inside the isolated Kata microVM. Save charts or output files into os.environ['OUTPUT_DIR'] (e.g. output/chart.png) so the user receives downloadable/previewable artifacts. Any user-uploaded attachments for this turn are available under input/<fileName>."
                },
                "packages": {
                  "type": "array",
                  "items": {"type": "string"},
                  "description": "Optional Python packages required (matplotlib, openpyxl, pypdf, python-docx, tabulate, pyyaml are pre-installed)"
                }
              },
              "required": ["code"]
            }
            """;

    private final TianjiKataSandboxHttpClient sandboxClient;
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

    public TianjiCodeExecToolCallback(
            TianjiKataSandboxHttpClient sandboxClient,
            TianjiAgentObjectStorageService storageService,
            ObjectMapper objectMapper,
            TrustedAgentActor actor,
            String chatId,
            List<LoadedAttachmentVO> turnAttachments,
            String runId,
            @Nullable String parentRunId,
            int depth,
            TianjiAgentStreamObserver observer) {
        this(sandboxClient, storageService, objectMapper, actor, chatId,
                turnAttachments, runId, parentRunId, depth, observer, new TianjiSandboxBudget(50, 30));
    }

    public TianjiCodeExecToolCallback(
            TianjiKataSandboxHttpClient sandboxClient,
            TianjiAgentObjectStorageService storageService,
            ObjectMapper objectMapper,
            TrustedAgentActor actor,
            String chatId,
            List<LoadedAttachmentVO> turnAttachments,
            String runId,
            @Nullable String parentRunId,
            int depth,
            TianjiAgentStreamObserver observer,
            TianjiSandboxBudget budget) {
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

    @Override
    public ToolDefinition getToolDefinition() {
        return ToolDefinition.builder()
                .name(TOOL_NAME)
                .description("Execute Python or Bash code inside an isolated Kata Containers microVM for data analysis, calculations, CSV/Excel/PDF processing, or Matplotlib chart generation.")
                .inputSchema(SCHEMA)
                .build();
    }

    @Override
    public String call(String toolInput) {
        long start = System.currentTimeMillis();
        String callId = "sbx-" + UUID.randomUUID().toString().substring(0, 12);
        String safeArgs = toolInput == null || toolInput.isBlank() ? "{}" : toolInput;
        String language = "python";
        String code = "";
        List<String> packages = new ArrayList<>();
        try {
            JsonNode root = objectMapper.readTree(safeArgs);
            if (root.hasNonNull("language")) {
                language = root.path("language").asText("python");
            }
            code = root.path("code").asText("");
            if (root.path("packages").isArray()) {
                for (JsonNode p : root.path("packages")) {
                    if (p.isTextual() && !p.asText().isBlank()) {
                        packages.add(p.asText().trim());
                    }
                }
            }
        } catch (Exception ex) {
            return "{\"error\":\"Invalid JSON arguments for code_exec\"}";
        }

        observer.onToolCallStarted(new TianjiAgentToolTraceVO(
                callId, "SANDBOX", TOOL_NAME, "kata-clh:" + language, runId, parentRunId, depth, safeArgs,
                null, 0, 0L, "RUNNING", List.of()));

        try {
            TianjiWorkspaceService.ensureActive(observer::isCancelled);
            budget.consume();
            List<SandboxInputFileVO> inputFiles = new ArrayList<>();
            for (LoadedAttachmentVO att : turnAttachments) {
                inputFiles.add(new SandboxInputFileVO("input/" + att.meta().fileName(), att.bytes()));
            }
            SandboxExecutionResultVO res = sandboxClient.execute(new SandboxExecutionCommandVO(
                    callId, language, code, null, List.of(), inputFiles, packages, budget.timeoutSeconds()));
            TianjiWorkspaceService.ensureActive(observer::isCancelled);

            List<Map<String, Object>> artifactSummaries = new ArrayList<>();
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

            long latency = System.currentTimeMillis() - start;
            String status = res.timedOut() ? "TIMED_OUT" : res.exitCode() == 0 ? "SUCCEEDED" : "FAILED";
            String summary = "exit=" + res.exitCode() + " kernel=" + res.kernel()
                    + (artifactSummaries.isEmpty() ? "" : (" artifacts=" + artifactSummaries.size()));
            TianjiAgentToolTraceVO finished = new TianjiAgentToolTraceVO(
                    callId, "SANDBOX", TOOL_NAME, "kata-clh:" + language, runId, parentRunId, depth, safeArgs,
                    summary, artifactSummaries.size(), latency, status, List.of());
            traces.add(finished);
            observer.onToolCallFinished(finished);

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
            TianjiAgentToolTraceVO failed = new TianjiAgentToolTraceVO(
                    callId, "SANDBOX", TOOL_NAME, "kata-clh:" + language, runId, parentRunId, depth, safeArgs,
                    codeName, 0, latency, msg, List.of());
            traces.add(failed);
            observer.onToolCallFinished(failed);
            return "{\"error\":\"Sandbox execution failed\",\"errorCode\":\"" + codeName + "\"}";
        }
    }

    public List<TianjiAgentToolTraceVO> traces() {
        return List.copyOf(traces);
    }

    public List<ArtifactViewVO> generatedArtifacts() {
        return List.copyOf(generatedArtifacts);
    }
}
