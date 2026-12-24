package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;


import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.ArtifactViewVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiAgentObjectStorageService.LoadedAttachmentVO;
import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO.TianjiAgentStreamObserver;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiWorkspaceService.WorkspaceException;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiWorkspaceService.WorkspaceViewVO;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Run-scoped Coding Agent functions. The service only executes code through the sandbox executor. */
public final class TianjiCodingTools {

    private static final int MAX_INPUT_CHARS = TianjiWorkspacePaths.MAX_FILE_BYTES * 2;
    private static final int MAX_RESULT_BYTES = 48 * 1024;
    private static final String REVISION_DESCRIPTION =
            "Pass the latest revision returned by list_directory or any successful operation. Refresh after a conflict.";

    private final TianjiWorkspaceService workspaces;
    private final TianjiWorkspaceExecutor executor;
    private final TianjiAgentObjectStorageService storage;
    private final ObjectMapper json;
    private final TrustedAgentActor actor;
    private final String chatId;
    private final List<LoadedAttachmentVO> attachments;
    private final String runId;
    private final String parentRunId;
    private final int depth;
    private final TianjiAgentStreamObserver observer;
    private final TianjiSandboxBudget budget;
    private final int timeoutSeconds;
    private final List<TianjiAgentToolTraceVO> traces = new CopyOnWriteArrayList<>();
    private final List<ArtifactViewVO> artifacts = new CopyOnWriteArrayList<>();
    private boolean attachmentsImported;

    public TianjiCodingTools(TianjiWorkspaceService workspaceService, TianjiWorkspaceExecutor executor,
                             TianjiAgentObjectStorageService storageService, ObjectMapper objectMapper,
                             TrustedAgentActor actor, String chatId, List<LoadedAttachmentVO> attachments,
                             String runId, @Nullable String parentRunId, int depth,
                             TianjiAgentStreamObserver observer, int maxToolCalls, int timeoutSeconds) {
        this(workspaceService, executor, storageService, objectMapper, actor, chatId, attachments, runId,
                parentRunId, depth, observer, new TianjiSandboxBudget(maxToolCalls, timeoutSeconds));
    }

    public TianjiCodingTools(TianjiWorkspaceService workspaceService, TianjiWorkspaceExecutor executor,
                      TianjiAgentObjectStorageService storageService, ObjectMapper objectMapper,
                      TrustedAgentActor actor, String chatId, List<LoadedAttachmentVO> attachments,
                      String runId, @Nullable String parentRunId, int depth,
                      TianjiAgentStreamObserver observer, TianjiSandboxBudget budget) {
        this.workspaces = Objects.requireNonNull(workspaceService, "workspace service");
        this.executor = Objects.requireNonNull(executor, "workspace executor");
        this.storage = Objects.requireNonNull(storageService, "object storage");
        this.json = Objects.requireNonNull(objectMapper, "object mapper").copy()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.actor = Objects.requireNonNull(actor, "actor");
        if (chatId == null || !chatId.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new IllegalArgumentException("Invalid chat workspace identifier");
        }
        this.chatId = chatId;
        this.attachments = attachments == null ? List.of() : List.copyOf(attachments);
        this.runId = Objects.requireNonNull(runId, "run identifier");
        this.parentRunId = parentRunId;
        this.depth = depth;
        this.observer = Objects.requireNonNull(observer, "observer");
        this.budget = budget;
        this.timeoutSeconds = budget.timeoutSeconds();
    }

    public List<ToolCallback> callbacks() {
        return List.of(
                tool("list_directory", "List persistent workspace files and directories, the current revision and checkpoints.",
                        fields("path", string("Relative directory. Omit or use . for the workspace root."),
                                "recursive", bool("Include nested files. Default false."),
                                "maxEntries", integer("Maximum entries, 1–64.")), List.of(), this::listDirectory),
                tool("read_file", "Read a range of lines from a UTF-8 workspace file.",
                        fields("path", string("Workspace-relative file path."),
                                "startLine", integer("First line, starting at 1."), "maxLines", integer("Maximum lines, 1–200.")),
                        List.of("path"), this::readFile),
                tool("write_file", "Create or replace a UTF-8 workspace file.",
                        fields("path", string("Workspace-relative file path."), "content", string("Complete UTF-8 text."),
                                "expectedRevision", integer(REVISION_DESCRIPTION)), List.of("path", "content", "expectedRevision"), this::writeFile),
                tool("apply_patch", "Replace one unique exact occurrence of oldText in a UTF-8 file. The replacement is atomic.",
                        fields("path", string("Workspace-relative file path."), "oldText", string("Exact nonempty original text."),
                                "newText", string("Replacement text, may be empty."), "expectedRevision", integer(REVISION_DESCRIPTION)),
                        List.of("path", "oldText", "newText", "expectedRevision"), this::applyPatch),
                tool("search_files", "Search UTF-8 workspace files for literal text.",
                        fields("query", string("Nonempty literal query."), "path", string("Optional relative directory."),
                                "caseSensitive", bool("Case-sensitive search. Default false.")),
                        List.of("query"), this::searchFiles),
                tool("move_file", "Move or rename one workspace file. Existing destinations are rejected.",
                        fields("from", string("Existing relative file path."), "to", string("New relative file path."),
                                "expectedRevision", integer(REVISION_DESCRIPTION)), List.of("from", "to", "expectedRevision"), this::moveFile),
                tool("delete_file", "Delete one workspace file.",
                        fields("path", string("Existing relative file path."), "expectedRevision", integer(REVISION_DESCRIPTION)),
                        List.of("path", "expectedRevision"), this::deleteFile),
                tool("get_diff", "Show bounded text changes from the previous workspace snapshot or a named checkpoint.",
                        fields("checkpointName", string("Optional checkpoint name."), "path", string("Optional exact file path.")),
                        List.of(), this::getDiff),
                tool("run_command", "Execute a Python snippet or Bash command inside Kata using the current workspace. "
                                + "Changes from a completed command are persisted. A failed command can return diagnostics.",
                        fields("command", string("Command or Python snippet."), "language", Map.of(
                                        "type", "string", "enum", List.of("bash", "python"), "description", "Default bash."),
                                "timeoutSeconds", integer("Time limit up to the configured sandbox timeout."),
                                "expectedRevision", integer(REVISION_DESCRIPTION)), List.of("command", "expectedRevision"),
                        (args, callId) -> run(args, callId, false)),
                tool("run_tests", "Run the workspace's test command inside Kata. Return the real exit code and diagnostics. "
                                + "Default command: python3 -m unittest discover.",
                        fields("command", string("Optional Bash test command."), "timeoutSeconds", integer("Time limit in seconds."),
                                "expectedRevision", integer(REVISION_DESCRIPTION)), List.of("expectedRevision"),
                        (args, callId) -> run(args, callId, true)),
                tool("create_checkpoint", "Create a named immutable workspace checkpoint.",
                        fields("name", string("Unique short checkpoint name."), "expectedRevision", integer(REVISION_DESCRIPTION)),
                        List.of("name", "expectedRevision"), this::createCheckpoint),
                tool("restore_checkpoint", "Restore the workspace to a named checkpoint and advance the revision.",
                        fields("name", string("Existing checkpoint name."), "expectedRevision", integer(REVISION_DESCRIPTION)),
                        List.of("name", "expectedRevision"), this::restoreCheckpoint),
                tool("package_project", "Package all current workspace files into a downloadable ZIP artifact.",
                        fields("fileName", string("Optional archive name ending in .zip.")), List.of(), this::packageProject),
                tool("export_artifact", "Publish one workspace file as a downloadable artifact.",
                        fields("path", string("Existing relative file path."), "fileName", string("Optional downloaded name.")),
                        List.of("path"), this::exportArtifact)
        );
    }

    public List<TianjiAgentToolTraceVO> traces() {
        return List.copyOf(traces);
    }

    public List<ArtifactViewVO> generatedArtifacts() {
        return List.copyOf(artifacts);
    }

    private ToolCallback tool(String name, String description, Map<String, Object> parameters,
                              List<String> required, Operation operation) {
        String schema = writeJson(Map.of("type", "object", "properties", parameters,
                "required", required, "additionalProperties", false));
        ToolDefinition definition = ToolDefinition.builder().name(name).description(description).inputSchema(schema).build();
        Set<String> allowed = Set.copyOf(parameters.keySet());
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                return invoke(name, allowed, operation, toolInput);
            }
        };
    }

    private ToolCallback tool(String name, String description, Map<String, Object> parameters,
                              List<String> required, Function<JsonNode, Map<String, Object>> operation) {
        return tool(name, description, parameters, required, (args, ignored) -> operation.apply(args));
    }

    private String invoke(String toolName, Set<String> allowed, Operation operation, String input) {
        long start = System.nanoTime();
        String callId = "coding-" + UUID.randomUUID().toString().replace("-", "");
        String kind = toolName.equals("run_command") || toolName.equals("run_tests") ? "SANDBOX" : "WORKSPACE";
        String captured = TianjiWorkspacePaths.clip(input == null ? "{}" : input, 8_192);
        Map<String, Object> result;
        try {
            observer.onToolCallStarted(trace(callId, kind, toolName, captured, null, 0, "RUNNING"));
            budget.consume();
            active();
            JsonNode args = parseArgs(input, allowed);
            importAttachments();
            result = operation.apply(args, callId);
        } catch (WorkspaceException failure) {
            result = error(failure.code(), failure.getMessage());
        } catch (IllegalArgumentException failure) {
            result = error("INVALID_ARGUMENT", "Invalid workspace tool arguments or workspace limit exceeded");
        } catch (Exception failure) {
            result = error("WORKSPACE_UNAVAILABLE", "Workspace tool execution failed");
        }
        String errorCode = (String) result.get("errorCode");
        String status = errorCode == null ? "SUCCEEDED"
                : "CANCELLED".equals(errorCode) ? "CANCELLED"
                : "SANDBOX_TIMEOUT".equals(errorCode) ? "TIMED_OUT" : "FAILED";
        long latency = Math.max(0L, (System.nanoTime() - start) / 1_000_000L);
        String summary = toolName + " " + status
                + (result.containsKey("revision") ? " revision=" + result.get("revision") : "")
                + (errorCode == null ? "" : " " + errorCode)
                + (result.containsKey("exitCode") ? " exitCode=" + result.get("exitCode") : "");
        var finished = trace(callId, kind, toolName, captured, summary, latency, status);
        traces.add(finished);
        observer.onToolCallFinished(finished);
        return boundedJson(result);
    }

    private TianjiAgentToolTraceVO trace(String callId, String kind, String name, String args, String summary,
                                         long duration, String status) {
        return new TianjiAgentToolTraceVO(callId, kind, name, "workspace", runId, parentRunId, depth,
                args, summary, 0, duration, status, List.of());
    }

    private JsonNode parseArgs(String raw, Set<String> allowed) {
        String input = raw == null || raw.isBlank() ? "{}" : raw;
        if (input.length() > MAX_INPUT_CHARS) throw new IllegalArgumentException("Tool input too large");
        try {
            JsonNode args = json.readTree(input);
            if (args == null || !args.isObject()) throw new IllegalArgumentException("Tool input must be an object");
            var keys = args.fieldNames();
            while (keys.hasNext()) {
                if (!allowed.contains(keys.next())) throw new IllegalArgumentException("Unknown tool argument");
            }
            return args;
        } catch (IOException failure) {
            throw new IllegalArgumentException("Malformed tool input");
        }
    }

    private synchronized void importAttachments() {
        if (attachmentsImported || attachments.isEmpty()) {
            attachmentsImported = true;
            return;
        }
        WorkspaceViewVO view = open();
        var files = mutable(view);
        for (LoadedAttachmentVO attachment : attachments) {
            String name = attachment.meta().fileName();
            String path = TianjiWorkspacePaths.file("input/" + name);
            byte[] existing = files.get(path);
            if (existing != null && !Arrays.equals(existing, attachment.bytes())) {
                path = TianjiWorkspacePaths.file("input/" + attachment.meta().assetId() + "-" + name);
            }
            if (files.containsKey(path) && !Arrays.equals(files.get(path), attachment.bytes())) {
                throw new WorkspaceException("WORKSPACE_CONFLICT", "Attachment conflicts with an existing workspace file");
            }
            files.put(path, attachment.bytes());
        }
        commit(view, files);
        attachmentsImported = true;
    }

    private Map<String, Object> listDirectory(JsonNode args) {
        var view = open();
        String directory = TianjiWorkspacePaths.directory(optionalText(args, "path", ""));
        String prefix = directory.isEmpty() ? "" : directory + "/";
        boolean recursive = optionalBoolean(args, "recursive", false);
        int maximum = optionalInt(args, "maxEntries", 64, 1, 64);
        if (!directory.isEmpty() && view.files().keySet().stream().noneMatch(path -> path.startsWith(prefix))) {
            throw new WorkspaceException("FILE_NOT_FOUND", "Directory does not exist");
        }
        var entries = new TreeMap<String, Map<String, Object>>();
        for (var file : view.files().entrySet()) {
            if (!file.getKey().startsWith(prefix)) continue;
            String rest = file.getKey().substring(prefix.length());
            int slash = rest.indexOf('/');
            if (!recursive && slash >= 0) {
                String child = prefix + rest.substring(0, slash);
                entries.putIfAbsent(child, Map.of("path", child, "kind", "DIRECTORY"));
            } else {
                entries.put(file.getKey(), Map.of("path", file.getKey(), "kind", "FILE",
                        "sizeBytes", file.getValue().length));
            }
        }
        return response(view.revision(), fields("entries", entries.values().stream().limit(maximum).toList(),
                "count", entries.size(), "truncated", entries.size() > maximum,
                "checkpoints", workspaces.checkpoints(actor, chatId)));
    }

    private Map<String, Object> readFile(JsonNode args) {
        var view = open();
        String path = requiredPath(args, "path");
        String text = TianjiWorkspacePaths.text(requireFile(view, path));
        int start = optionalInt(args, "startLine", 1, 1, Integer.MAX_VALUE);
        int max = optionalInt(args, "maxLines", 100, 1, 200);
        String[] lines = text.split("\n", -1);
        int from = Math.min(lines.length, start - 1);
        int to = Math.min(lines.length, from + max);
        String selected = String.join("\n", Arrays.copyOfRange(lines, from, to));
        return response(view.revision(), fields("path", path, "content", TianjiWorkspacePaths.clip(selected, 8_192),
                "startLine", start, "endLine", to, "totalLines", lines.length,
                "truncated", to < lines.length || selected.length() > 8_192));
    }

    private Map<String, Object> writeFile(JsonNode args) {
        WorkspaceViewVO view = requireRevision(args);
        String path = requiredPath(args, "path");
        byte[] bytes = TianjiWorkspacePaths.encodeText(requiredText(args, "content"));
        var files = mutable(view);
        files.put(path, bytes);
        return response(commit(view, files), fields("path", path, "sizeBytes", bytes.length,
                "sha256", TianjiWorkspacePaths.sha256(bytes)));
    }

    private Map<String, Object> applyPatch(JsonNode args) {
        var view = requireRevision(args);
        String path = requiredPath(args, "path");
        String text = TianjiWorkspacePaths.text(requireFile(view, path));
        String oldText = requiredText(args, "oldText");
        if (oldText.isEmpty()) throw new IllegalArgumentException("Patch original text is empty");
        String newText = requiredText(args, "newText");
        int index = text.indexOf(oldText);
        if (index < 0 || text.indexOf(oldText, index + 1) >= 0) {
            throw new WorkspaceException("PATCH_CONFLICT", "Patch original text must match exactly one occurrence");
        }
        byte[] replacement = TianjiWorkspacePaths.encodeText(text.substring(0, index) + newText
                + text.substring(index + oldText.length()));
        var files = mutable(view);
        files.put(path, replacement);
        return response(commit(view, files), fields("path", path, "sizeBytes", replacement.length));
    }

    private Map<String, Object> searchFiles(JsonNode args) {
        var view = open();
        String query = requiredText(args, "query");
        if (query.isBlank() || query.length() > 256) throw new IllegalArgumentException("Invalid search query");
        String directory = TianjiWorkspacePaths.directory(optionalText(args, "path", ""));
        String prefix = directory.isEmpty() ? "" : directory + "/";
        boolean caseSensitive = optionalBoolean(args, "caseSensitive", false);
        String target = caseSensitive ? query : query.toLowerCase(Locale.ROOT);
        List<Map<String, Object>> matches = new ArrayList<>();
        boolean truncated = false;
        for (var file : view.files().entrySet()) {
            if (!file.getKey().startsWith(prefix)) continue;
            String text;
            try {
                text = TianjiWorkspacePaths.text(file.getValue());
            } catch (IllegalArgumentException binary) {
                continue;
            }
            String[] lines = text.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                if (!(caseSensitive ? line : line.toLowerCase(Locale.ROOT)).contains(target)) continue;
                if (matches.size() >= 50) {
                    truncated = true;
                    break;
                }
                matches.add(Map.of("path", file.getKey(), "line", i + 1, "text", TianjiWorkspacePaths.clip(line, 160)));
            }
            if (truncated) break;
        }
        return response(view.revision(), fields("matches", matches, "truncated", truncated));
    }

    private Map<String, Object> moveFile(JsonNode args) {
        var view = requireRevision(args);
        String from = requiredPath(args, "from");
        String to = requiredPath(args, "to");
        byte[] bytes = requireFile(view, from);
        if (view.files().containsKey(to)) throw new WorkspaceException("FILE_EXISTS", "Destination already exists");
        var files = mutable(view);
        files.remove(from);
        files.put(to, bytes);
        return response(commit(view, files), fields("from", from, "to", to));
    }

    private Map<String, Object> deleteFile(JsonNode args) {
        var view = requireRevision(args);
        String path = requiredPath(args, "path");
        requireFile(view, path);
        var files = mutable(view);
        files.remove(path);
        return response(commit(view, files), fields("path", path, "deleted", true));
    }

    private Map<String, Object> getDiff(JsonNode args) {
        var view = workspaces.diff(actor, chatId, optionalText(args, "checkpointName", null));
        String path = optionalText(args, "path", null);
        if (path != null) path = TianjiWorkspacePaths.file(path);
        var names = new TreeSet<>(view.before().keySet());
        names.addAll(view.after().keySet());
        StringBuilder diff = new StringBuilder();
        int changes = 0;
        for (String name : names) {
            if (path != null && !path.equals(name)) continue;
            byte[] before = view.before().get(name);
            byte[] after = view.after().get(name);
            if (Arrays.equals(before, after)) continue;
            changes++;
            if (diff.length() < TianjiWorkspacePaths.MAX_OUTPUT_CHARS) appendDiff(diff, name, before, after);
        }
        return response(view.revision(), fields("changedFiles", changes,
                "diff", TianjiWorkspacePaths.clip(diff.toString(), TianjiWorkspacePaths.MAX_OUTPUT_CHARS),
                "truncated", diff.length() >= TianjiWorkspacePaths.MAX_OUTPUT_CHARS));
    }

    private static void appendDiff(StringBuilder output, String name, byte[] before, byte[] after) {
        output.append("--- ").append(before == null ? "/dev/null" : "a/" + name).append('\n')
                .append("+++ ").append(after == null ? "/dev/null" : "b/" + name).append('\n');
        String[] oldLines;
        String[] newLines;
        try {
            oldLines = before == null ? new String[0] : TianjiWorkspacePaths.text(before).split("\n", -1);
            newLines = after == null ? new String[0] : TianjiWorkspacePaths.text(after).split("\n", -1);
        } catch (IllegalArgumentException binary) {
            output.append("Binary file changed\n");
            return;
        }
        int start = 0;
        while (start < oldLines.length && start < newLines.length && oldLines[start].equals(newLines[start])) start++;
        int oldEnd = oldLines.length;
        int newEnd = newLines.length;
        while (oldEnd > start && newEnd > start && oldLines[oldEnd - 1].equals(newLines[newEnd - 1])) {
            oldEnd--;
            newEnd--;
        }
        output.append("@@ -").append(start + 1).append(',').append(oldEnd - start)
                .append(" +").append(start + 1).append(',').append(newEnd - start).append(" @@\n");
        for (int i = start; i < oldEnd && output.length() < TianjiWorkspacePaths.MAX_OUTPUT_CHARS; i++) {
            output.append('-').append(TianjiWorkspacePaths.clip(oldLines[i], TianjiWorkspacePaths.MAX_OUTPUT_CHARS)).append('\n');
        }
        for (int i = start; i < newEnd && output.length() < TianjiWorkspacePaths.MAX_OUTPUT_CHARS; i++) {
            output.append('+').append(TianjiWorkspacePaths.clip(newLines[i], TianjiWorkspacePaths.MAX_OUTPUT_CHARS)).append('\n');
        }
    }

    private Map<String, Object> run(JsonNode args, String callId, boolean tests) {
        var view = requireRevision(args);
        String command = tests ? optionalText(args, "command", "python3 -m unittest discover") : requiredText(args, "command");
        if (command.isBlank() || command.length() > 12_000) throw new IllegalArgumentException("Invalid command");
        String language = tests ? "bash" : optionalText(args, "language", "bash");
        if (!List.of("bash", "python").contains(language)) throw new IllegalArgumentException("Invalid language");
        int timeout = optionalInt(args, "timeoutSeconds", timeoutSeconds, 1, timeoutSeconds);
        active();
        TianjiWorkspaceExecutor.ResultVO execution;
        try {
            execution = executor.execute(callId, language, command, view.files(), timeout, observer::isCancelled);
        } catch (TianjiWorkspaceExecutor.ProtocolFailure failure) {
            return response(view.revision(), fields("execId", failure.execId(), "durationMs", failure.durationMs(),
                    "errorCode", "SANDBOX_PROTOCOL_ERROR", "error", failure.getMessage(), "stderr", failure.getMessage()));
        }
        active();
        var out = new LinkedHashMap<String, Object>();
        out.put("execId", callId);
        out.put("exitCode", execution.exitCode());
        out.put("timedOut", execution.timedOut());
        out.put("stdout", execution.stdout());
        out.put("stderr", execution.stderr());
        out.put("stdoutTruncated", execution.stdoutTruncated());
        out.put("stderrTruncated", execution.stderrTruncated());
        out.put("sandboxId", execution.sandboxId());
        out.put("durationMs", execution.durationMs());
        if (execution.timedOut()) {
            out.put("errorCode", "SANDBOX_TIMEOUT");
            out.put("error", "Sandbox command timed out; workspace was not changed");
            return response(view.revision(), out);
        }
        long revision = commit(view, execution.updatedFiles());
        // Only ordinary files returned through the validated project manifest can become auto artifacts.
        List<Map<String, Object>> produced = new ArrayList<>();
        boolean artifactWarning = false;
        for (var file : execution.updatedFiles().entrySet()) {
            if (produced.size() >= 8 || !file.getKey().startsWith("output/")
                    || Arrays.equals(view.files().get(file.getKey()), file.getValue())) continue;
            try {
                active();
                ArtifactViewVO artifact = publish(file.getKey().substring(file.getKey().lastIndexOf('/') + 1),
                        file.getValue());
                produced.add(artifactSummary(artifact));
            } catch (RuntimeException failure) {
                artifactWarning = true;
                break;
            }
        }
        out.put("artifacts", produced);
        if (artifactWarning) out.put("artifactWarning", "Workspace was saved, but automatic artifact export was incomplete");
        if (execution.exitCode() != 0) {
            out.put("errorCode", tests ? "TESTS_FAILED" : "COMMAND_FAILED");
            out.put("error", "Command exited with a nonzero status; inspect the diagnostics and workspace");
        }
        return response(revision, out);
    }

    private Map<String, Object> createCheckpoint(JsonNode args) {
        var view = requireRevision(args);
        String name = requiredText(args, "name");
        long revision = workspaces.createCheckpoint(actor, chatId, name, view.revision(), observer::isCancelled);
        return response(revision, fields("checkpointName", name));
    }

    private Map<String, Object> restoreCheckpoint(JsonNode args) {
        var view = requireRevision(args);
        String name = requiredText(args, "name");
        long revision = workspaces.restoreCheckpoint(actor, chatId, name, view.revision(), observer::isCancelled);
        return response(revision, fields("checkpointName", name, "restored", true));
    }

    private Map<String, Object> packageProject(JsonNode args) {
        var view = open();
        String name = optionalText(args, "fileName", "project.zip");
        if (!name.toLowerCase(Locale.ROOT).endsWith(".zip")) throw new IllegalArgumentException("Archive must end in .zip");
        byte[] archive;
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
                for (var file : view.files().entrySet()) {
                    active();
                    ZipEntry entry = new ZipEntry(TianjiWorkspacePaths.file(file.getKey()));
                    entry.setTime(0L);
                    zip.putNextEntry(entry);
                    zip.write(file.getValue());
                    zip.closeEntry();
                }
            }
            archive = bytes.toByteArray();
        } catch (IOException failure) {
            throw new WorkspaceException("ARTIFACT_FAILED", "Project archive could not be created");
        }
        active();
        return response(view.revision(), fields("artifact", artifactSummary(publish(name, archive)), "fileCount", view.files().size()));
    }

    private Map<String, Object> exportArtifact(JsonNode args) {
        var view = open();
        String path = requiredPath(args, "path");
        String name = optionalText(args, "fileName", path.substring(path.lastIndexOf('/') + 1));
        byte[] bytes = requireFile(view, path);
        active();
        return response(view.revision(), fields("artifact", artifactSummary(publish(name, bytes))));
    }

    private ArtifactViewVO publish(String fileName, byte[] bytes) {
        String safe = TianjiWorkspacePaths.file(fileName);
        if (safe.contains("/")) throw new IllegalArgumentException("Artifact name must be a file name");
        // Browser-facing executable document types remain downloadable binary content.
        String mime = URLConnection.guessContentTypeFromName(safe);
        if (safe.endsWith(".zip")) mime = "application/zip";
        if (mime == null || mime.contains("html") || mime.contains("javascript") || mime.contains("svg")) {
            mime = "application/octet-stream";
        }
        ArtifactViewVO artifact = storage.storeSandboxArtifact(actor, chatId, safe, mime, bytes);
        artifacts.add(artifact);
        observer.onArtifact(artifact);
        return artifact;
    }

    private static Map<String, Object> artifactSummary(ArtifactViewVO artifact) {
        return fields("artifactId", artifact.artifactId(), "fileName", artifact.fileName(),
                "mimeType", artifact.mimeType(), "sizeBytes", artifact.sizeBytes());
    }

    private void active() {
        TianjiWorkspaceService.ensureActive(observer::isCancelled);
    }

    private WorkspaceViewVO open() {
        active();
        return workspaces.open(actor, chatId);
    }

    private WorkspaceViewVO requireRevision(JsonNode args) {
        JsonNode revision = args.path("expectedRevision");
        if (!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 0) {
            throw new IllegalArgumentException("Expected revision is required");
        }
        var view = open();
        if (view.revision() != revision.longValue()) {
            throw new WorkspaceException("WORKSPACE_CONFLICT", "Workspace revision changed; call list_directory before retrying");
        }
        return view;
    }

    private long commit(WorkspaceViewVO view, Map<String, byte[]> files) {
        return workspaces.commit(actor, chatId, view.revision(), files, observer::isCancelled);
    }

    private static byte[] requireFile(WorkspaceViewVO view, String path) {
        byte[] bytes = view.files().get(path);
        if (bytes == null) throw new WorkspaceException("FILE_NOT_FOUND", "Workspace file does not exist");
        return bytes;
    }

    private static Map<String, byte[]> mutable(WorkspaceViewVO view) {
        return new TreeMap<>(view.files());
    }

    private static String requiredPath(JsonNode args, String field) {
        return TianjiWorkspacePaths.file(requiredText(args, field));
    }

    private static String requiredText(JsonNode args, String field) {
        JsonNode value = args.path(field);
        if (!value.isTextual()) throw new IllegalArgumentException("Text argument is required");
        return value.textValue();
    }

    private static String optionalText(JsonNode args, String field, String defaultValue) {
        return args.has(field) ? requiredText(args, field) : defaultValue;
    }

    private static boolean optionalBoolean(JsonNode args, String field, boolean defaultValue) {
        if (!args.has(field)) return defaultValue;
        if (!args.path(field).isBoolean()) throw new IllegalArgumentException("Invalid boolean argument");
        return args.path(field).booleanValue();
    }

    private static int optionalInt(JsonNode args, String field, int defaultValue, int minimum, int maximum) {
        if (!args.has(field)) return defaultValue;
        JsonNode value = args.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt()
                || value.intValue() < minimum || value.intValue() > maximum) {
            throw new IllegalArgumentException("Invalid numeric argument");
        }
        return value.intValue();
    }

    private static Map<String, Object> response(long revision, Map<String, Object> values) {
        var result = new LinkedHashMap<String, Object>();
        result.put("revision", revision);
        result.putAll(values);
        return result;
    }

    private static Map<String, Object> error(String code, String message) {
        return fields("errorCode", code, "error", message);
    }

    private String boundedJson(Map<String, Object> result) {
        String original = writeJson(result);
        if (original.getBytes(StandardCharsets.UTF_8).length <= MAX_RESULT_BYTES) return original;
        var bounded = new LinkedHashMap<>(result);
        for (String field : List.of("stdout", "stderr", "content", "diff")) {
            if (bounded.get(field) instanceof String text) {
                String clipped = TianjiWorkspacePaths.clip(text, 2048);
                bounded.put(field, clipped);
                if (!text.equals(clipped) && ("stdout".equals(field) || "stderr".equals(field))) {
                    bounded.put(field + "Truncated", true);
                }
            }
        }
        for (String field : List.of("matches", "entries")) {
            if (bounded.get(field) instanceof List<?> entries) bounded.put(field, entries.stream().limit(8).toList());
        }
        bounded.put("truncated", true);
        String compact = writeJson(bounded);
        if (compact.getBytes(StandardCharsets.UTF_8).length <= MAX_RESULT_BYTES) return compact;
        var fallback = new LinkedHashMap<String, Object>();
        if (result.containsKey("revision")) fallback.put("revision", result.get("revision"));
        if (result.containsKey("errorCode")) fallback.put("errorCode", result.get("errorCode"));
        if (result.containsKey("exitCode")) fallback.put("exitCode", result.get("exitCode"));
        if (result.containsKey("execId")) fallback.put("execId", result.get("execId"));
        if (result.containsKey("durationMs")) fallback.put("durationMs", result.get("durationMs"));
        if (result.containsKey("stdout")) fallback.put("stdoutTruncated", true);
        if (result.containsKey("stderr")) fallback.put("stderrTruncated", true);
        fallback.put("truncated", true);
        return writeJson(fallback);
    }

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception failure) {
            throw new IllegalStateException("Workspace response could not be encoded", failure);
        }
    }

    private static Map<String, Object> fields(Object... pairs) {
        var result = new LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) {
            result.put((String) pairs[i], pairs[i + 1]);
        }
        return result;
    }

    private static Map<String, String> string(String description) {
        return Map.of("type", "string", "description", description);
    }

    private static Map<String, String> integer(String description) {
        return Map.of("type", "integer", "description", description);
    }

    private static Map<String, String> bool(String description) {
        return Map.of("type", "boolean", "description", description);
    }

    @FunctionalInterface
    private interface Operation {
        Map<String, Object> apply(JsonNode args, String callId);
    }
}
