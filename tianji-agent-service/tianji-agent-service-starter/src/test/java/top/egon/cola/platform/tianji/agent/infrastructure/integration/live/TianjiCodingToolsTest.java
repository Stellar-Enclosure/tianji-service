package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;


import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor.SubjectType;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.ArtifactViewVO;
import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO.TianjiAgentStreamObserver;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class TianjiCodingToolsTest {

    private static final TrustedAgentActor OWNER = new TrustedAgentActor(11, SubjectType.USER, "user-a");
    private static final String CHAT_ID = "chat-1";
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private HttpServer runner;
    private TianjiAgentObjectStorageService storage;
    private TianjiWorkspaceExecutor executor;

    @BeforeEach
    public void setUp() throws Exception {
        runner = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        runner.createContext("/v1/execute", exchange -> {
            try {
                JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                requests.add(request);
                byte[] body = JSON.writeValueAsBytes(mockRunner(request, cancelled));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        runner.start();
        var properties = new TianjiIntegratedRuntimeProperties();
        properties.setSandboxEnabled(true);
        properties.setSandboxBaseUrl("http://127.0.0.1:" + runner.getAddress().getPort());
        properties.setStorageMode("INLINE");
        storage = new TianjiAgentObjectStorageService(null, properties, mock(YaoguangKnowledgeHttpClient.class),
                mock(YuhengCapabilitiesHttpClient.class), JSON);
        executor = new TianjiCodingKataExecutor(new TianjiKataSandboxHttpClient(RestClient.builder().build(), properties, JSON), JSON);
    }

    @Test
    public void enforcesOnePublishedBudgetAcrossScriptsSkillsAndWorkspaceTools() throws Exception {
        var sandbox = mock(TianjiKataSandboxHttpClient.class);
        when(sandbox.execute(any())).thenAnswer(call -> {
            var request = call.getArgument(0, TianjiKataSandboxHttpClient.SandboxExecutionCommandVO.class);
            assertThat(request.timeoutSeconds()).isEqualTo(4);
            return new TianjiKataSandboxHttpClient.SandboxExecutionResultVO(request.execId(), 0, false, "ok", "",
                    25, "Linux", "sandbox-a", List.of());
        });
        var policy = new TianjiSandboxBudget(3, 4);
        var observer = new Observer();
        var code = new TianjiCodeExecToolCallback(sandbox, storage, JSON, OWNER, CHAT_ID, List.of(), "run-1",
                null, 0, observer, policy);
        var bundle = new TianshuSiCatalogHttpClient.ResolvedSkillBundleVO(1L, "skill", "Skill", "", 1L, true,
                "# Skill", List.of(), true, List.of(), "PRIVATE", "TEST");
        var skill = new TianjiProgressiveSkillTools(List.of(bundle), sandbox, storage, JSON, OWNER, CHAT_ID, List.of(),
                "run-1", null, 0, observer, policy).callbacks().stream()
                .filter(cb -> "run_skill_script".equals(cb.getToolDefinition().name())).findFirst().orElseThrow();
        var project = new TianjiCodingTools(storage.workspaces(), executor, storage, JSON, OWNER, CHAT_ID,
                List.of(), "run-1", null, 0, observer, policy);
        assertThat(JSON.readTree(code.call("{\"code\":\"print(1)\"}")).path("durationMs").asLong()).isEqualTo(25);
        assertThat(JSON.readTree(skill.call("{\"skillKey\":\"skill\",\"scriptPath\":\"main.py\"}"))
                .path("stdout").asText()).isEqualTo("ok");
        assertThat(call(project, "list_directory", "{}").has("revision")).isTrue();
        assertThat(JSON.readTree(code.call("{}")).path("errorCode").asText()).isEqualTo("TOOL_BUDGET_EXCEEDED");
        assertThat(call(project, "list_directory", "{}").path("errorCode").asText()).isEqualTo("TOOL_BUDGET_EXCEEDED");
        verify(sandbox, times(2)).execute(any());
        assertThat(observer.finished).hasSize(5);
    }

    @Test
    public void workspaceBrowserIsReadOnlyOwnerScopedAndLimitsText() {
        var store = storage.workspaces();
        assertThat(store.inspect(OWNER, CHAT_ID, null).files()).isEmpty();
        store.commit(OWNER, CHAT_ID, 0, Map.of("main.py", "print(42)".getBytes(StandardCharsets.UTF_8),
                "large.txt", "a".repeat(100_000).getBytes(StandardCharsets.UTF_8), "blob.dat", new byte[]{0,1}), () -> false);
        var stored = store.inspect(OWNER, CHAT_ID, "main.py");
        assertThat(stored.revision()).isEqualTo(1L);
        assertThat(stored.files()).hasSize(3);
        assertThat(stored.preview().text()).isEqualTo("print(42)");
        assertThat(store.inspect(OWNER, CHAT_ID, "large.txt").preview().truncated()).isTrue();
        assertThat(store.inspect(OWNER, CHAT_ID, "blob.dat").preview().binary()).isTrue();
        assertThatThrownBy(() -> store.inspect(OWNER, CHAT_ID, "../secret")).isInstanceOf(IllegalArgumentException.class);
        assertThat(store.inspect(new TrustedAgentActor(11, SubjectType.USER, "another"), CHAT_ID, null).files()).isEmpty();
    }

    @AfterEach
    public void tearDown() {
        runner.stop(0);
        storage.destroy();
    }

    @Test
    public void persistsFilesAcrossTurnsRunsTestsAndRepairsUsingSandboxResults() throws Exception {
        Observer first = new Observer();
        var tools = tools(OWNER, CHAT_ID, first, 30);
        assertThat(tools.callbacks()).hasSize(14);
        assertThat(call(tools, "list_directory", "{}").path("revision").asLong()).isZero();
        assertThat(call(tools, "write_file", """
                {"path":"main.py","content":"print(missing)\\n","expectedRevision":0}
                """).path("revision").asLong()).isEqualTo(1);
        JsonNode failed = call(tools, "run_command", """
                {"command":"python3 main.py","expectedRevision":1}
                """);
        assertThat(failed.path("exitCode").asInt()).isEqualTo(1);
        assertThat(failed.path("errorCode").asText()).isEqualTo("COMMAND_FAILED");
        assertThat(failed.path("stderr").asText()).contains("NameError");
        assertThat(failed.path("stdout").asText()).isEmpty();
        assertThat(failed.path("revision").asLong()).isEqualTo(1);
        assertThat(requests.getFirst().path("files").get(0).path("path").asText()).isEqualTo("project/main.py");
        assertThat(requests.getFirst().path("language").asText()).isEqualTo("python");
        assertThat(requests.getFirst().path("args").get(0).asText()).isEqualTo("bash");

        JsonNode patched = call(tools, "apply_patch", """
                {"path":"main.py","oldText":"missing","newText":"42","expectedRevision":1}
                """);
        assertThat(patched.path("revision").asLong()).isEqualTo(2);
        JsonNode succeeded = call(tools, "run_tests", """
                {"command":"python3 main.py","expectedRevision":2}
                """);
        assertThat(succeeded.path("exitCode").asInt()).isZero();
        assertThat(succeeded.path("stdout").asText()).contains("42");
        assertThat(succeeded.path("revision").asLong()).isEqualTo(3);
        assertThat(succeeded.path("artifacts")).hasSize(1);
        assertThat(first.artifacts).hasSize(1);
        assertThat(first.started).hasSameSizeAs(first.finished);
        assertThat(first.finished).anyMatch(t -> "FAILED".equals(t.status()) && t.toolName().equals("run_command"));
        assertThat(first.finished.getLast().resultSummary()).contains("exitCode=0");

        // Start a new run with fresh callbacks and a new observer on the same trusted chat.
        var next = tools(OWNER, CHAT_ID, new Observer(), 30);
        JsonNode current = call(next, "list_directory", """
                {"recursive":true}
                """);
        assertThat(current.path("revision").asLong()).isEqualTo(3);
        assertThat(current.path("entries")).hasSize(2);
        assertThat(call(next, "read_file", """
                {"path":"main.py"}
                """).path("content").asText()).isEqualTo("print(42)\n");
        assertThat(call(next, "read_file", """
                {"path":"output/result.txt"}
                """).path("content").asText()).isEqualTo("42\n");
        assertThat(call(next, "search_files", """
                {"query":"42"}
                """).path("matches")).hasSize(2);
        assertThat(call(next, "create_checkpoint", """
                {"name":"known-good","expectedRevision":3}
                """).path("revision").asLong()).isEqualTo(4);
        assertThat(call(next, "move_file", """
                {"from":"main.py","to":"src/app.py","expectedRevision":4}
                """).path("revision").asLong()).isEqualTo(5);
        assertThat(call(next, "delete_file", """
                {"path":"output/result.txt","expectedRevision":5}
                """).path("revision").asLong()).isEqualTo(6);
        JsonNode diff = call(next, "get_diff", """
                {"checkpointName":"known-good"}
                """);
        assertThat(diff.path("diff").asText()).contains("a/main.py", "b/src/app.py", "a/output/result.txt");
        assertThat(call(next, "restore_checkpoint", """
                {"name":"known-good","expectedRevision":6}
                """).path("revision").asLong()).isEqualTo(7);
        assertThat(call(next, "read_file", """
                {"path":"main.py"}
                """).path("content").asText()).isEqualTo("print(42)\n");

        JsonNode zipped = call(next, "package_project", """
                {"fileName":"demo.zip"}
                """);
        byte[] archive = storage.downloadAsset(OWNER, CHAT_ID,
                zipped.path("artifact").path("artifactId").asText(), "ARTIFACT").bytes();
        Map<String, String> contents = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                contents.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertThat(contents).containsEntry("main.py", "print(42)\n").containsEntry("output/result.txt", "42\n");
        JsonNode exported = call(next, "export_artifact", """
                {"path":"main.py","fileName":"hello.py"}
                """);
        byte[] source = storage.downloadAsset(OWNER, CHAT_ID,
                exported.path("artifact").path("artifactId").asText(), "ARTIFACT").bytes();
        assertThat(new String(source, StandardCharsets.UTF_8)).isEqualTo("print(42)\n");
    }

    @Test
    public void rejectsInvalidPathStaleRevisionMalformedManifestTimeoutAndCancellation() throws Exception {
        var observer = new Observer();
        var tools = tools(OWNER, CHAT_ID, observer, 30);
        assertThat(call(tools, "write_file", """
                {"path":"../x.txt","content":"invalid","expectedRevision":0}
                """).path("errorCode").asText()).isEqualTo("INVALID_ARGUMENT");
        assertThat(call(tools, "write_file", """
                {"path":"main.py","content":"print(42)\\n","expectedRevision":0}
                """).path("revision").asLong()).isEqualTo(1);
        assertThat(call(tools, "write_file", """
                {"path":"main.py","content":"old","expectedRevision":0}
                """).path("errorCode").asText()).isEqualTo("WORKSPACE_CONFLICT");
        assertThat(call(tools, "apply_patch", """
                {"path":"main.py","oldText":"not found","newText":"new","expectedRevision":1}
                """).path("errorCode").asText()).isEqualTo("PATCH_CONFLICT");

        assertThat(call(tools, "run_command", """
                {"command":"mock-malformed","expectedRevision":1}
                """).path("errorCode").asText()).isEqualTo("SANDBOX_PROTOCOL_ERROR");
        assertThat(call(tools, "run_command", """
                {"command":"mock-bad-digest","expectedRevision":1}
                """).path("errorCode").asText()).isEqualTo("SANDBOX_PROTOCOL_ERROR");
        JsonNode timeout = call(tools, "run_command", """
                {"command":"mock-timeout","expectedRevision":1}
                """);
        assertThat(timeout.path("timedOut").asBoolean()).isTrue();
        assertThat(timeout.path("errorCode").asText()).isEqualTo("SANDBOX_TIMEOUT");
        assertThat(call(tools, "run_command", """
                {"command":"mock-cancel","expectedRevision":1}
                """).path("errorCode").asText()).isEqualTo("CANCELLED");
        assertThat(storage.workspaces().open(OWNER, CHAT_ID).revision()).isEqualTo(1);
        assertThat(storage.workspaces().open(OWNER, CHAT_ID).files()).containsOnlyKeys("main.py");
        assertThat(observer.started).hasSameSizeAs(observer.finished);
        assertThat(observer.started.stream().map(TianjiAgentToolTraceVO::callId).toList())
                .containsExactlyElementsOf(observer.finished.stream().map(TianjiAgentToolTraceVO::callId).toList());
    }

    @Test
    public void confinesWorkspaceOwnershipAndHonorsCallBudget() throws Exception {
        var observer = new Observer();
        var tools = tools(OWNER, CHAT_ID, observer, 2);
        assertThat(call(tools, "write_file", """
                {"path":"private.txt","content":"private","expectedRevision":0}
                """).path("revision").asLong()).isEqualTo(1);
        assertThat(call(tools, "list_directory", "{}").path("entries")).hasSize(1);
        assertThat(call(tools, "list_directory", "{}").path("errorCode").asText()).isEqualTo("TOOL_BUDGET_EXCEEDED");
        TrustedAgentActor otherOwner = new TrustedAgentActor(11, SubjectType.USER, "user-b");
        TrustedAgentActor otherTenant = new TrustedAgentActor(12, SubjectType.USER, "user-a");
        for (TrustedAgentActor other : List.of(otherOwner, otherTenant)) {
            assertThat(call(tools(other, CHAT_ID, new Observer(), 4), "list_directory", "{}").path("entries")).isEmpty();
        }
        assertThat(call(tools(OWNER, "chat-2", new Observer(), 4), "list_directory", "{}").path("entries")).isEmpty();
        assertThat(observer.started).hasSize(3);
        assertThat(observer.finished).hasSize(3);
    }

    @Test
    public void persistsTurnAttachmentsAndRejectsLimitViolationsWithoutDispatch() throws Exception {
        var attachment = storage.uploadAttachment(OWNER, CHAT_ID, "sample.txt", "text/plain",
                "attachment body".getBytes(StandardCharsets.UTF_8));
        var loaded = storage.loadAttachmentsForTurn(OWNER, CHAT_ID, List.of(attachment.attachmentId()));
        var tools = new TianjiCodingTools(storage.workspaces(), executor, storage, JSON, OWNER, CHAT_ID,
                loaded, "run-1", null, 0, new Observer(), 20, 10);
        JsonNode directory = call(tools, "list_directory", """
                {"recursive":true}
                """);
        assertThat(directory.path("revision").asLong()).isEqualTo(1);
        assertThat(directory.path("entries").get(0).path("path").asText()).isEqualTo("input/sample.txt");
        assertThat(call(tools, "read_file", """
                {"path":"input/sample.txt"}
                """).path("content").asText()).isEqualTo("attachment body");
        assertThat(call(tools, "write_file", JSON.writeValueAsString(Map.of(
                "path", "oversize.txt", "content", "x".repeat(TianjiWorkspacePaths.MAX_FILE_BYTES + 1),
                "expectedRevision", 1))).path("errorCode").asText()).isEqualTo("WORKSPACE_LIMIT");
        assertThat(call(tools, "write_file", """
                {"path":"input","content":"conflicting path","expectedRevision":1}
                """).path("errorCode").asText()).isEqualTo("INVALID_ARGUMENT");
        assertThat(call(tools, "run_command", """
                {"command":"python3 main.py","timeoutSeconds":11,"expectedRevision":1}
                """).path("errorCode").asText()).isEqualTo("INVALID_ARGUMENT");
        assertThat(requests).isEmpty();
        assertThat(storage.workspaces().open(OWNER, CHAT_ID).revision()).isEqualTo(1);
        assertThat(storage.workspaces().open(OWNER, CHAT_ID).files()).containsOnlyKeys("input/sample.txt");
    }

    @Test
    public void comparesAndSetsConcurrentWritersAndCleansExpiredOrDeletedScopes() throws Exception {
        var service = new TianjiWorkspaceService(null, storage, JSON, Clock.fixed(
                Instant.parse("2026-12-20T01:00:00Z"), ZoneOffset.UTC));
        long revision = service.open(OWNER, CHAT_ID).revision();
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var left = workers.submit(() -> commitConcurrently(service, revision, "left.txt", start));
            var right = workers.submit(() -> commitConcurrently(service, revision, "right.txt", start));
            start.countDown();
            assertThat(List.of(left.get(5, TimeUnit.SECONDS), right.get(5, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("SUCCEEDED", "WORKSPACE_CONFLICT");
        }
        assertThat(service.open(OWNER, CHAT_ID).revision()).isEqualTo(1);
        assertThat(service.open(OWNER, CHAT_ID).files()).hasSize(1);
        assertThat(service.purgeExpired(Instant.parse("2026-12-28T01:00:00Z"), 10)).isEqualTo(1);
        assertThat(service.open(OWNER, CHAT_ID).revision()).isZero();
        assertThat(service.open(OWNER, CHAT_ID).files()).isEmpty();
        service.delete(OWNER, CHAT_ID);
        assertThatThrownBy(() -> service.open(OWNER, CHAT_ID)).isInstanceOf(TianjiWorkspaceService.WorkspaceException.class);
    }

    private String commitConcurrently(TianjiWorkspaceService service, long revision, String file, CountDownLatch start)
            throws InterruptedException {
        start.await();
        try {
            service.commit(OWNER, CHAT_ID, revision, Map.of(file, "text".getBytes(StandardCharsets.UTF_8)), () -> false);
            return "SUCCEEDED";
        } catch (TianjiWorkspaceService.WorkspaceException conflict) {
            return conflict.code();
        }
    }

    private TianjiCodingTools tools(TrustedAgentActor actor, String chat, Observer observer, int budget) {
        return new TianjiCodingTools(storage.workspaces(), executor, storage, JSON, actor, chat, List.of(),
                "run-1", null, 0, observer, budget, 30);
    }

    private static JsonNode call(TianjiCodingTools tools, String toolName, String args) throws IOException {
        String response = tools.callbacks().stream().filter(t -> toolName.equals(t.getToolDefinition().name()))
                .findFirst().orElseThrow().call(args);
        return JSON.readTree(response);
    }

    public static Map<String, Object> mockRunner(JsonNode request, AtomicBoolean cancelled) throws IOException {
        String execId = request.path("execId").asText();
        String command = request.path("args").get(1).asText();
        String manifestName = request.path("args").get(2).asText();
        Map<String, byte[]> workspace = new LinkedHashMap<>();
        for (JsonNode input : request.path("files")) {
            String path = input.path("path").asText();
            assertThat(path).startsWith(TianjiCodingKataExecutor.PROJECT_PREFIX);
            workspace.put(path.substring(TianjiCodingKataExecutor.PROJECT_PREFIX.length()),
                    Base64.getDecoder().decode(input.path("contentBase64").asText()));
        }
        int exitCode = 0;
        String stdout = "";
        String stderr = "";
        boolean timedOut = command.equals("mock-timeout");
        if (timedOut) {
            exitCode = 124;
        } else if (command.equals("mock-cancel")) {
            cancelled.set(true);
            workspace.put("cancelled.txt", "cancelled".getBytes(StandardCharsets.UTF_8));
        } else if (command.equals("mock-malformed")) {
            workspace.put("../escape.txt", "invalid".getBytes(StandardCharsets.UTF_8));
        } else if (command.equals("python3 main.py")) {
            String code = new String(workspace.get("main.py"), StandardCharsets.UTF_8);
            if (code.contains("missing")) {
                exitCode = 1;
                stderr = "NameError: name 'missing' is not defined";
            } else {
                stdout = "42\n";
                workspace.put("output/result.txt", stdout.getBytes(StandardCharsets.UTF_8));
            }
        }
        List<Map<String, Object>> files = new ArrayList<>();
        if (!timedOut) {
            workspace.forEach((path, data) -> files.add(Map.of("path", path,
                    "contentBase64", Base64.getEncoder().encodeToString(data),
                    "sha256", command.equals("mock-bad-digest") ? "invalid" : TianjiWorkspacePaths.sha256(data))));
        }
        byte[] manifest = JSON.writeValueAsBytes(Map.of("version", 1, "exitCode", exitCode,
                "timedOut", timedOut, "files", files));
        return Map.of("execId", execId, "exitCode", 0, "timedOut", false, "stdout", stdout, "stderr", stderr,
                "durationMs", 10, "kernel", "fixture-kata", "sandboxHost", "runner-fixture",
                "artifacts", List.of(Map.of("fileName", manifestName, "mimeType", "application/json",
                        "contentBase64", Base64.getEncoder().encodeToString(manifest),
                        "sha256", TianjiWorkspacePaths.sha256(manifest))));
    }

    private final class Observer implements TianjiAgentStreamObserver {
        private final List<TianjiAgentToolTraceVO> started = new CopyOnWriteArrayList<>();
        private final List<TianjiAgentToolTraceVO> finished = new CopyOnWriteArrayList<>();
        private final List<ArtifactViewVO> artifacts = new CopyOnWriteArrayList<>();

        @Override public void onToolCallStarted(TianjiAgentToolTraceVO event) { started.add(event); }
        @Override public void onToolCallFinished(TianjiAgentToolTraceVO event) { finished.add(event); }
        @Override public void onArtifact(ArtifactViewVO artifact) { artifacts.add(artifact); }
        @Override public boolean isCancelled() { return cancelled.get(); }
    }
}
