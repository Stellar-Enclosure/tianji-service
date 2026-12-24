package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiKataSandboxHttpClient.SandboxExecutionCommandVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiKataSandboxHttpClient.SandboxInputFileVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiKataSandboxHttpClient.SandboxRawArtifactVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiWorkspaceService.WorkspaceException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Reuses the existing Runner. Its temporary workspace has no storage credentials, and the
 * returned complete manifest is validated before it can replace the caller's snapshot.
 */
public final class TianjiCodingKataExecutor implements TianjiWorkspaceExecutor {

    public static final String PROJECT_PREFIX = "project/";
    public static final String MANIFEST_PREFIX = "coding-manifest-";
    private static final int MAX_COMMAND_CHARS = 12_000;
    private static final int MAX_STD_BYTES = 8_192;

    // This code runs inside the existing Kata Runner, never in the Tianji service process.
    // The child receives a workspace-local HOME, cwd and OUTPUT_DIR. Its result is collected
    // after execution, through a bounded manifest of ordinary relative files only.
    private static final String WORKSPACE_ENTRY = """
            import base64
            import hashlib
            import json
            import os
            import resource
            import stat
            import subprocess
            import sys
            import tempfile

            MAX_FILES = 128
            MAX_FILE = 1024 * 1024
            MAX_TOTAL = 4 * 1024 * 1024
            MAX_STD = 8192

            language, command, manifest_name, timeout_text = sys.argv[1:5]
            root = os.path.realpath("project")
            output = os.environ["OUTPUT_DIR"]
            os.makedirs(root, exist_ok=True)
            project_output = os.path.join(root, "output")
            os.makedirs(project_output, exist_ok=True)
            env = dict(os.environ)
            env["HOME"] = root
            env["OUTPUT_DIR"] = project_output
            env["PYTHONDONTWRITEBYTECODE"] = "1"

            def bound_child_file_size():
                resource.setrlimit(resource.RLIMIT_FSIZE, (MAX_FILE * 2, MAX_FILE * 2))

            timed_out = False
            with tempfile.TemporaryFile() as out, tempfile.TemporaryFile() as err:
                argv = ["python3", "-c", command] if language == "python" else ["bash", "-c", command]
                child = subprocess.Popen(argv, cwd=root, env=env, stdin=subprocess.DEVNULL,
                                         stdout=out, stderr=err, preexec_fn=bound_child_file_size)
                try:
                    exit_code = child.wait(timeout=max(0.2, int(timeout_text) - 1))
                except subprocess.TimeoutExpired:
                    child.kill()
                    child.wait()
                    timed_out = True
                    exit_code = 124
                out.seek(0)
                err.seek(0)
                stdout = out.read(MAX_STD + 1)
                stderr = err.read(MAX_STD + 1)
                stdout_truncated = len(stdout) > MAX_STD
                stderr_truncated = len(stderr) > MAX_STD
                sys.stdout.buffer.write(stdout[:MAX_STD])
                sys.stderr.buffer.write(stderr[:MAX_STD])

            files = []
            total = 0
            directories = 0
            if not timed_out:
                if not stat.S_ISDIR(os.lstat(root).st_mode) or os.path.realpath(root) != root:
                    raise ValueError("Invalid workspace root")
                for directory, children, names, dirfd in os.fwalk(root, follow_symlinks=False):
                    directories += 1
                    if directories > MAX_FILES * 12:
                        raise ValueError("Workspace directory limit exceeded")
                    if os.path.commonpath([root, os.path.realpath(directory)]) != root:
                        raise ValueError("Invalid workspace directory")
                    for name in children:
                        if not stat.S_ISDIR(os.stat(name, dir_fd=dirfd, follow_symlinks=False).st_mode):
                            raise ValueError("Workspace contains an unsupported directory entry")
                    for name in sorted(names):
                        full = os.path.join(directory, name)
                        rel = os.path.relpath(full, root)
                        if len(files) >= MAX_FILES or len(rel) > 240:
                            raise ValueError("Workspace file limit exceeded")
                        fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=dirfd)
                        with os.fdopen(fd, "rb") as stream:
                            info = os.fstat(stream.fileno())
                            if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size > MAX_FILE:
                                raise ValueError("Unsupported workspace file")
                            data = stream.read(MAX_FILE + 1)
                        total += len(data)
                        if len(data) > MAX_FILE or total > MAX_TOTAL:
                            raise ValueError("Workspace byte limit exceeded")
                        files.append({"path": rel, "contentBase64": base64.b64encode(data).decode("ascii"),
                                      "sha256": hashlib.sha256(data).hexdigest()})
            manifest = {"version": 1, "exitCode": exit_code, "timedOut": timed_out, "files": files,
                        "stdoutTruncated": stdout_truncated, "stderrTruncated": stderr_truncated}
            with open(os.path.join(output, manifest_name), "x", encoding="utf-8") as stream:
                json.dump(manifest, stream, separators=(",", ":"), ensure_ascii=False)
            """;

    private final TianjiKataSandboxHttpClient client;
    private final ObjectMapper json;

    public TianjiCodingKataExecutor(TianjiKataSandboxHttpClient client, ObjectMapper objectMapper) {
        this.client = Objects.requireNonNull(client, "sandbox client");
        this.json = Objects.requireNonNull(objectMapper, "object mapper").copy()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @Override
    public ResultVO execute(String execId, String language, String command, Map<String, byte[]> files,
                            int timeoutSeconds, BooleanSupplier cancelled) {
        if (execId == null || !execId.matches("[A-Za-z0-9_-]{1,48}")
                || !List.of("python", "bash").contains(language)
                || command == null || command.isBlank() || command.length() > MAX_COMMAND_CHARS
                || command.indexOf(0) >= 0 || timeoutSeconds < 1 || timeoutSeconds > 60) {
            throw new IllegalArgumentException("Invalid sandbox command");
        }
        TianjiWorkspaceService.ensureActive(cancelled);
        Map<String, byte[]> input = TianjiWorkspacePaths.freeze(files);
        List<SandboxInputFileVO> staged = new ArrayList<>(input.size());
        input.forEach((path, bytes) -> staged.add(new SandboxInputFileVO(PROJECT_PREFIX + path, bytes)));
        String manifestName = MANIFEST_PREFIX + execId + ".json";
        long started = System.nanoTime();
        TianjiKataSandboxHttpClient.SandboxExecutionResultVO response;
        try {
            response = client.execute(new SandboxExecutionCommandVO(execId, "python", WORKSPACE_ENTRY,
                    null, List.of(language, command, manifestName, Integer.toString(timeoutSeconds)),
                    staged, List.of(), timeoutSeconds));
        } catch (RuntimeException failure) {
            TianjiWorkspaceService.ensureActive(cancelled);
            throw new ProtocolFailure(execId, elapsed(started), "Sandbox runner did not return a usable response");
        }
        TianjiWorkspaceService.ensureActive(cancelled);
        long duration = response.durationMs();
        if (!execId.equals(response.execId()) || duration < 0 || duration > 600_000
                || response.sandboxHost() == null || response.sandboxHost().isBlank()) {
            throw invalid(execId, elapsed(started));
        }
        if (response.timedOut()) {
            // No verified child-result manifest exists. Do not return wrapper diagnostics.
            return new ResultVO(124, true, "", "Sandbox runner timed out before producing a verified manifest",
                    input, response.sandboxHost(), duration,
                    !response.stdout().isEmpty(), !response.stderr().isEmpty());
        }
        if (response.exitCode() != 0) throw new ProtocolFailure(execId, duration, wrapperDiagnostic(response.stderr()));
        List<SandboxRawArtifactVO> manifests = response.artifacts().stream()
                .filter(artifact -> manifestName.equals(artifact.fileName())).toList();
        if (manifests.size() != 1) throw invalid(execId, duration);
        SandboxRawArtifactVO artifact = manifests.getFirst();
        if (artifact.bytes().length <= 0 || artifact.bytes().length > TianjiWorkspacePaths.MAX_SNAPSHOT_BYTES
                || !TianjiWorkspacePaths.sha256(artifact.bytes()).equals(artifact.sha256())) {
            throw invalid(execId, duration);
        }
        try {
            JsonNode manifest = json.readTree(artifact.bytes());
            boolean legacy = manifest.isObject() && manifest.size() == 4
                    && !manifest.has("stdoutTruncated") && !manifest.has("stderrTruncated");
            boolean current = manifest.isObject() && manifest.size() == 6
                    && manifest.path("stdoutTruncated").isBoolean() && manifest.path("stderrTruncated").isBoolean();
            if ((!legacy && !current) || !manifest.path("version").isIntegralNumber()
                    || manifest.path("version").intValue() != 1
                    || !manifest.path("exitCode").isIntegralNumber() || !manifest.path("exitCode").canConvertToInt()
                    || !manifest.path("timedOut").isBoolean() || !manifest.path("files").isArray()) {
                throw invalid(execId, duration);
            }
            int exitCode = manifest.path("exitCode").intValue();
            boolean timedOut = manifest.path("timedOut").booleanValue();
            JsonNode entries = manifest.path("files");
            boolean stdoutTruncated = current ? manifest.path("stdoutTruncated").booleanValue()
                    : possiblyTruncated(response.stdout());
            boolean stderrTruncated = current ? manifest.path("stderrTruncated").booleanValue()
                    : possiblyTruncated(response.stderr());
            if (timedOut) {
                if (exitCode != 124 || !entries.isEmpty()) throw invalid(execId, duration);
                return new ResultVO(exitCode, true, response.stdout(), response.stderr(), input,
                        response.sandboxHost(), duration, stdoutTruncated, stderrTruncated);
            }
            if (exitCode < -255 || exitCode > 255 || entries.size() > TianjiWorkspacePaths.MAX_FILES) throw invalid(execId, duration);
            Map<String, byte[]> updated = new LinkedHashMap<>();
            long total = 0;
            for (JsonNode entry : entries) {
                if (!entry.isObject() || entry.size() != 3 || !entry.path("path").isTextual()
                        || !entry.path("contentBase64").isTextual() || !entry.path("sha256").isTextual()) {
                    throw invalid(execId, duration);
                }
                String path = TianjiWorkspacePaths.file(entry.path("path").textValue());
                String b64 = entry.path("contentBase64").textValue();
                if (b64.length() > 4 * ((TianjiWorkspacePaths.MAX_FILE_BYTES + 2) / 3)) throw invalid(execId, duration);
                byte[] bytes = Base64.getDecoder().decode(b64);
                total += bytes.length;
                if (bytes.length > TianjiWorkspacePaths.MAX_FILE_BYTES
                        || total > TianjiWorkspacePaths.MAX_TOTAL_BYTES
                        || !TianjiWorkspacePaths.sha256(bytes).equals(entry.path("sha256").textValue())
                        || updated.putIfAbsent(path, bytes) != null) {
                    throw invalid(execId, duration);
                }
            }
            TianjiWorkspaceService.ensureActive(cancelled);
            return new ResultVO(exitCode, false, response.stdout(), response.stderr(), updated,
                    response.sandboxHost(), duration, stdoutTruncated, stderrTruncated);
        } catch (WorkspaceException | ProtocolFailure failure) {
            throw failure;
        } catch (Exception failure) {
            throw invalid(execId, duration);
        }
    }

    private static boolean possiblyTruncated(String output) {
        return output.getBytes(StandardCharsets.UTF_8).length >= MAX_STD_BYTES;
    }

    private static long elapsed(long started) {
        return Math.min(600_000, Math.max(0, (System.nanoTime() - started) / 1_000_000L));
    }

    private static ProtocolFailure invalid(String execId, long durationMs) {
        return new ProtocolFailure(execId, durationMs, "Sandbox did not return a valid complete workspace snapshot");
    }

    private static String wrapperDiagnostic(String stderr) {
        // Return only fixed, actionable diagnostics. Raw wrapper tracebacks may disclose host paths.
        if (stderr != null) {
            for (String known : List.of("Workspace directory limit exceeded", "Workspace file limit exceeded",
                    "Workspace byte limit exceeded", "Unsupported workspace file",
                    "Workspace contains an unsupported directory entry", "Invalid workspace directory",
                    "Invalid workspace root")) {
                if (stderr.lines().anyMatch(line -> line.equals("ValueError: " + known))) return known;
            }
        }
        return "Sandbox workspace collection failed; no changes were saved";
    }

}
