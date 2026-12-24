package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.lang.Nullable;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * HTTP client dispatching isolated code &amp; Skill script executions to the zero-trust
 * Kata Containers ({@code kata-clh} Cloud Hypervisor + {@code runtime-rs}) warm pool
 * ({@code agent-sandbox-runner.agent-sandbox-test.svc.cluster.local:18090/v1/execute}).
 */
@Slf4j
public class TianjiKataSandboxHttpClient {

    private final RestClient restClient;
    private final TianjiIntegratedRuntimeProperties properties;
    private final ObjectMapper objectMapper;

    public TianjiKataSandboxHttpClient(
            RestClient restClient,
            TianjiIntegratedRuntimeProperties properties,
            ObjectMapper objectMapper) {
        this.restClient = Objects.requireNonNull(restClient, "restClient");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    public SandboxExecutionResultVO execute(SandboxExecutionCommandVO command) {
        if (!properties.isSandboxEnabled()) {
            throw new IllegalStateException("Kata sandbox execution is disabled");
        }
        URI uri = URI.create(normalizeBaseUrl(properties.getSandboxBaseUrl()) + "/v1/execute");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("execId", command.execId() == null || command.execId().isBlank()
                ? "exec-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16)
                : command.execId());
        payload.put("language", command.language() == null || command.language().isBlank()
                ? "python" : command.language().trim().toLowerCase());
        if (command.code() != null && !command.code().isBlank()) {
            payload.put("code", command.code());
        }
        if (command.entryScript() != null && !command.entryScript().isBlank()) {
            payload.put("entryScript", command.entryScript());
        }
        if (command.args() != null && !command.args().isEmpty()) {
            payload.put("args", command.args());
        }
        if (command.packages() != null && !command.packages().isEmpty()) {
            payload.put("packages", command.packages());
        }
        payload.put("timeoutSeconds", command.timeoutSeconds() != null
                ? Math.max(1, Math.min(60, command.timeoutSeconds())) : 30);

        if (command.files() != null && !command.files().isEmpty()) {
            List<Map<String, String>> fileEntries = new ArrayList<>();
            for (SandboxInputFileVO f : command.files()) {
                fileEntries.add(Map.of(
                        "path", f.path(),
                        "contentBase64", Base64.getEncoder().encodeToString(f.bytes())));
            }
            payload.put("files", fileEntries);
        }

        byte[] requestBytes;
        try {
            requestBytes = objectMapper.writeValueAsBytes(payload);
        } catch (Exception serEx) {
            throw new IllegalStateException("Failed to serialize Kata sandbox execution payload", serEx);
        }
        String raw = restClient.post()
                .uri(uri)
                .contentType(MediaType.APPLICATION_JSON)
                .contentLength(requestBytes.length)
                .accept(MediaType.APPLICATION_JSON)
                .body(requestBytes)
                .retrieve()
                .body(String.class);
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("Empty response from Kata sandbox runner");
        }
        try {
            JsonNode root = objectMapper.readTree(raw);
            List<SandboxRawArtifactVO> artifacts = new ArrayList<>();
            JsonNode arts = root.path("artifacts");
            if (arts.isArray()) {
                for (JsonNode a : arts) {
                    String b64 = a.path("contentBase64").asText("");
                    if (b64.isEmpty()) {
                        continue;
                    }
                    byte[] bytes = Base64.getDecoder().decode(b64);
                    artifacts.add(new SandboxRawArtifactVO(
                            a.path("fileName").asText("output.bin"),
                            a.path("mimeType").asText("application/octet-stream"),
                            bytes,
                            a.path("sha256").asText("")));
                }
            }
            return new SandboxExecutionResultVO(
                    root.path("execId").asText(""),
                    root.path("exitCode").asInt(-1),
                    root.path("timedOut").asBoolean(false),
                    root.path("stdout").asText(""),
                    root.path("stderr").asText(""),
                    root.path("durationMs").asLong(0L),
                    root.path("kernel").asText(""),
                    root.path("sandboxHost").asText(""),
                    List.copyOf(artifacts));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to decode Kata sandbox response: " + ex.getMessage(), ex);
        }
    }

    private static String normalizeBaseUrl(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    public record SandboxInputFileVO(String path, byte[] bytes) {
    }

    public record SandboxExecutionCommandVO(
            @Nullable String execId,
            String language,
            @Nullable String code,
            @Nullable String entryScript,
            @Nullable List<String> args,
            @Nullable List<SandboxInputFileVO> files,
            @Nullable List<String> packages,
            @Nullable Integer timeoutSeconds) {
    }

    public record SandboxRawArtifactVO(
            String fileName,
            String mimeType,
            byte[] bytes,
            String sha256) {
    }

    public record SandboxExecutionResultVO(
            String execId,
            int exitCode,
            boolean timedOut,
            String stdout,
            String stderr,
            long durationMs,
            String kernel,
            String sandboxHost,
            List<SandboxRawArtifactVO> artifacts) {
    }
}
