package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;


import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.client.RestClient;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;

/**
 * Opt-in local contract fixture for the existing Runner script. Only the fixed harmless test
 * programs below may execute, in the JUnit temporary directory. No cluster is contacted.
 */
public class TianjiCodingKataContractTest {

    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final TrustedAgentActor ACTOR = new TrustedAgentActor(41, TrustedAgentActor.SubjectType.USER, "fixture");
    private static final String CHAT_ID = "coding-contract";
    private static final String PYTHON = """
            from pathlib import Path
            import sys
            Path("main.py").write_text("print(42)", encoding="utf-8")
            Path("output/result.txt").write_text("42", encoding="utf-8")
            print("PYTHON_OK")
            print("PYTHON_DIAGNOSTIC", file=sys.stderr)
            """;
    private static final String BASH = "printf '%s' 'bash-written' > bash.txt; printf '%s\\n' 'BASH_OK'; "
            + "printf '%s\\n' 'BASH_DIAGNOSTIC' >&2; exit 7";
    private static final String LONG_OUTPUT = """
            import sys
            print("x" * 12000)
            print("y" * 13000, file=sys.stderr)
            """;
    private static final String ESCAPED_OUTPUT = """
            import sys
            sys.stdout.write(chr(1) * 8192)
            sys.stderr.write(chr(2) * 8192)
            """;
    private static final String TIMEOUT = """
            from pathlib import Path
            import time
            Path("timeout.txt").write_text("discard me")
            time.sleep(3)
            """;
    private static final String UNSUPPORTED_FILE = """
            from pathlib import Path
            Path("too-large.txt").write_text("a" * (1024 * 1024 + 1))
            """;
    private static final String MISSING_MANIFEST = """
            from pathlib import Path
            Path("absent-manifest.txt").write_text("discard me")
            """;
    private static final Set<String> COMMANDS = Set.of(PYTHON, BASH, LONG_OUTPUT, ESCAPED_OUTPUT, TIMEOUT,
            UNSUPPORTED_FILE, MISSING_MANIFEST);

    @TempDir
    public Path temporary;
    private final AtomicReference<Throwable> fixtureFailure = new AtomicReference<>();

    @Test
    public void verifiesExistingRunnerContractWithActualFixedPythonAndBashPrograms() throws Exception {
        String source = System.getProperty("tianji.kata.runner-fixture");
        assumeTrue(source != null && !source.isBlank(), "Set tianji.kata.runner-fixture to the existing Runner YAML");
        Path manifest = Path.of(source);
        assumeTrue(Files.isRegularFile(manifest), "Runner manifest must be available");
        prepareRunner(manifest);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/execute", this::executeFixture);
        server.start();
        var properties = new TianjiIntegratedRuntimeProperties();
        properties.setSandboxEnabled(true);
        properties.setSandboxBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setStorageMode("INLINE");
        var storage = new TianjiAgentObjectStorageService(null, properties, mock(YaoguangKnowledgeHttpClient.class),
                mock(YuhengCapabilitiesHttpClient.class), JSON);
        try {
            var executor = new TianjiCodingKataExecutor(
                    new TianjiKataSandboxHttpClient(RestClient.builder().build(), properties, JSON), JSON);
            var tools = new TianjiCodingTools(storage.workspaces(), executor, storage, JSON, ACTOR,
                    CHAT_ID, List.of(), "fixture-run", null, 0, TianjiAgentToolTraceVO.TianjiAgentStreamObserver.NOOP, 30, 10);

            JsonNode python = run(tools, "python", PYTHON, 0, 10);
            assertThat(python.path("revision").asLong()).isEqualTo(1);
            assertThat(python.path("exitCode").asInt()).isZero();
            assertThat(python.path("stdout").asText()).contains("PYTHON_OK");
            assertThat(python.path("stderr").asText()).contains("PYTHON_DIAGNOSTIC");
            assertThat(python.path("stdoutTruncated").booleanValue()).isFalse();
            assertThat(python.path("stderrTruncated").booleanValue()).isFalse();
            assertThat(python.path("artifacts")).hasSize(1);

            JsonNode bash = run(tools, "bash", BASH, 1, 10);
            assertThat(bash.path("exitCode").asInt()).isEqualTo(7);
            assertThat(bash.path("errorCode").asText()).isEqualTo("COMMAND_FAILED");
            assertThat(bash.path("revision").asLong()).isEqualTo(2);
            assertThat(bash.path("stdout").asText()).contains("BASH_OK");
            assertThat(bash.path("stderr").asText()).contains("BASH_DIAGNOSTIC");

            JsonNode longOutput = run(tools, "python", LONG_OUTPUT, 2, 10);
            assertThat(longOutput.path("revision").asLong()).isEqualTo(2);
            assertThat(longOutput.path("stdout").asText()).hasSize(8192);
            assertThat(longOutput.path("stderr").asText()).hasSize(8192);
            assertThat(longOutput.path("stdoutTruncated").asBoolean()).isTrue();
            assertThat(longOutput.path("stderrTruncated").asBoolean()).isTrue();

            JsonNode escaped = run(tools, "python", ESCAPED_OUTPUT, 2, 10);
            assertThat(escaped.toString().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(48 * 1024);
            assertThat(escaped.path("stdoutTruncated").asBoolean()).isTrue();
            assertThat(escaped.path("stderrTruncated").asBoolean()).isTrue();

            JsonNode timedOut = run(tools, "python", TIMEOUT, 2, 2);
            assertThat(timedOut.path("timedOut").asBoolean()).isTrue();
            assertThat(timedOut.path("errorCode").asText()).isEqualTo("SANDBOX_TIMEOUT");
            assertThat(timedOut.path("revision").asLong()).isEqualTo(2);

            JsonNode oversized = run(tools, "python", UNSUPPORTED_FILE, 2, 10);
            assertThat(oversized.path("errorCode").asText()).isEqualTo("SANDBOX_PROTOCOL_ERROR");
            assertThat(oversized.path("revision").asLong()).isEqualTo(2);
            assertThat(oversized.path("execId").asText()).isNotBlank();
            assertThat(oversized.path("durationMs").asLong()).isNotNegative();
            assertThat(oversized.path("stderr").asText()).isEqualTo("Unsupported workspace file");
            assertThat(oversized.toString()).doesNotContain(temporary.toString(), "Traceback", "/workspace/runs");

            JsonNode absent = run(tools, "python", MISSING_MANIFEST, 2, 10);
            assertThat(absent.path("errorCode").asText()).isEqualTo("SANDBOX_PROTOCOL_ERROR");
            assertThat(absent.path("revision").asLong()).isEqualTo(2);
            assertThat(absent.path("execId").asText()).isNotBlank();
            assertThat(storage.workspaces().open(ACTOR, CHAT_ID).files())
                    .containsOnlyKeys("main.py", "bash.txt", "output/result.txt");

            JsonNode artifact = call(tools, "package_project", Map.of("fileName", "project.zip"));
            byte[] archive = storage.downloadAsset(ACTOR, CHAT_ID,
                    artifact.path("artifact").path("artifactId").asText(), "ARTIFACT").bytes();
            Map<String, String> extracted = new LinkedHashMap<>();
            try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
                for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    extracted.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
            assertThat(extracted).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "main.py", "print(42)", "bash.txt", "bash-written", "output/result.txt", "42"));
            assertThat(fixtureFailure.get()).isNull();
        } finally {
            server.stop(0);
            storage.destroy();
        }
    }

    private void prepareRunner(Path manifest) throws IOException {
        List<String> lines = Files.readAllLines(manifest, StandardCharsets.UTF_8);
        int start = lines.indexOf("  runner.py: |");
        assertThat(start).isNotNegative();
        StringBuilder script = new StringBuilder();
        for (int i = start + 1; i < lines.size() && !lines.get(i).equals("---"); i++) {
            String line = lines.get(i);
            assertThat(line.isBlank() || line.startsWith("    ")).isTrue();
            script.append(line.isBlank() ? "" : line.substring(4)).append('\n');
        }
        // Only replace storage locations. The actual Runner's command, timeout, output,
        // artifact scanning and result code remain unmodified.
        String fixture = script.toString()
                .replace("WORKSPACE_ROOT = \"/workspace/runs\"", "WORKSPACE_ROOT = os.path.join(os.path.dirname(__file__), 'runs')")
                .replace("PREINSTALLED_SITE = \"/opt/preinstalled\"", "PREINSTALLED_SITE = os.path.join(os.path.dirname(__file__), 'site')")
                .replace("PIP_CACHE_DIR = \"/tmp/pip-cache\"", "PIP_CACHE_DIR = os.path.join(os.path.dirname(__file__), 'cache')")
                .replace("CA_CERT_PATH = \"/etc/sandbox-ca/ca.crt\"", "CA_CERT_PATH = os.path.join(os.path.dirname(__file__), 'absent.crt')")
                .replace("os.path.join(\"/tmp\", f\"run-{exec_id}\")",
                        "os.path.join(os.path.dirname(__file__), f'tmp-{exec_id}')");
        assertThat(fixture).doesNotContain("WORKSPACE_ROOT = \"/workspace/runs\"", "PIP_CACHE_DIR = \"/tmp/pip-cache\"",
                "os.path.join(\"/tmp\", f\"run-{exec_id}\")");
        Files.writeString(temporary.resolve("runner_fixture.py"), fixture);
        Files.writeString(temporary.resolve("driver.py"), """
                import json
                import sys
                import runner_fixture
                print(json.dumps(runner_fixture.run_isolated(json.load(sys.stdin))))
                """);
    }

    private void executeFixture(HttpExchange exchange) throws IOException {
        Process process = null;
        try {
            byte[] request = exchange.getRequestBody().readAllBytes();
            assertThat(Long.parseLong(exchange.getRequestHeaders().getFirst("Content-Length"))).isEqualTo(request.length);
            JsonNode payload = JSON.readTree(request);
            String command = payload.path("args").get(1).asText();
            assertThat(COMMANDS).contains(command);
            assertThat(payload.path("language").asText()).isEqualTo("python");
            assertThat(payload.path("packages").size()).isZero();
            Path result = Files.createTempFile(temporary, "runner-result-", ".json");
            Path errors = Files.createTempFile(temporary, "runner-errors-", ".txt");
            process = new ProcessBuilder("python3", temporary.resolve("driver.py").toString())
                    .directory(temporary.toFile())
                    .redirectOutput(result.toFile()).redirectError(errors.toFile()).start();
            try (var stdin = process.getOutputStream()) {
                stdin.write(request);
            }
            if (!process.waitFor(15, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IllegalStateException("Local Runner fixture failed: " + Files.readString(errors));
            }
            ObjectNode body = (ObjectNode) JSON.readTree(Files.readAllBytes(result));
            if (MISSING_MANIFEST.equals(command)) {
                // Emulate a lost response artifact after the real benign command completed.
                ArrayNode artifacts = JSON.createArrayNode();
                for (JsonNode item : body.path("artifacts")) {
                    if (!item.path("fileName").asText().startsWith(TianjiCodingKataExecutor.MANIFEST_PREFIX)) {
                        artifacts.add(item);
                    }
                }
                body.set("artifacts", artifacts);
            }
            byte[] response = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
        } catch (Throwable failure) {
            fixtureFailure.compareAndSet(null, failure);
            byte[] error = "{\"error\":\"fixture_failure\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, error.length);
            exchange.getResponseBody().write(error);
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            exchange.close();
        }
    }

    private static JsonNode run(TianjiCodingTools tools, String language, String command, int revision, int timeout) throws Exception {
        return call(tools, "run_command", Map.of("language", language, "command", command,
                "expectedRevision", revision, "timeoutSeconds", timeout));
    }

    private static JsonNode call(TianjiCodingTools tools, String toolName, Map<String, Object> args) throws Exception {
        var callback = tools.callbacks().stream().filter(tool -> tool.getToolDefinition().name().equals(toolName))
                .findFirst().orElseThrow();
        return JSON.readTree(callback.call(JSON.writeValueAsString(args)));
    }
}
