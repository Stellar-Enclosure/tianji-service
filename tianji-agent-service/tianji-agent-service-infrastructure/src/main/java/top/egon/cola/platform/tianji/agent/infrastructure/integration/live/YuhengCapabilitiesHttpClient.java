package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.lang.Nullable;
import org.springframework.web.client.RestClient;
import top.egon.cola.platform.tianquan.auth.starter.TianquanClientCredentialsClient;

import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Authenticated HTTP client calling Yuheng Model Access Gateway's Gemini native capabilities:
 * <ul>
 *   <li>{@code POST /v1/audio/transcriptions} for speech-to-text echoing on voice attachments</li>
 *   <li>{@code POST /v1/grounding/search} ({@code mode = SEARCH | URL_CONTEXT}) for Google Search &amp; URL Context</li>
 * </ul>
 */
@Slf4j
public class YuhengCapabilitiesHttpClient {

    public static final String MODE_SEARCH = "SEARCH";
    public static final String MODE_URL_CONTEXT = "URL_CONTEXT";

    private final RestClient restClient;
    @Nullable
    private final TianquanClientCredentialsClient tokenClient;
    private final TianjiIntegratedRuntimeProperties properties;
    private final ObjectMapper objectMapper;

    public YuhengCapabilitiesHttpClient(
            RestClient restClient,
            @Nullable TianquanClientCredentialsClient tokenClient,
            TianjiIntegratedRuntimeProperties properties,
            ObjectMapper objectMapper) {
        this.restClient = Objects.requireNonNull(restClient, "restClient");
        this.tokenClient = tokenClient;
        this.properties = Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    @Nullable
    public String transcribeAudio(
            long tenantId,
            String fileName,
            String mimeType,
            byte[] audioBytes,
            @Nullable String model) {
        if (audioBytes == null || audioBytes.length == 0) {
            return null;
        }
        URI uri = URI.create(normalizeBaseUrl(properties.getYuhengModelBaseUrl()) + "/v1/audio/transcriptions");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", (model == null || model.isBlank()) ? properties.getDefaultModel() : model.trim());
        body.put("audioBase64", Base64.getEncoder().encodeToString(audioBytes));
        body.put("mimeType", (mimeType == null || mimeType.isBlank()) ? "audio/webm" : mimeType.trim());
        try {
            String raw = restClient.post()
                    .uri(uri)
                    .headers(headers -> applyAuthHeaders(headers, tenantId))
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(String.class);
            if (raw == null || raw.isBlank()) {
                return null;
            }
            JsonNode root = objectMapper.readTree(raw);
            JsonNode textNode = root.has("text") ? root.path("text") : root.path("data").path("text");
            String text = textNode.asText(null);
            return (text == null || text.isBlank()) ? null : text.trim();
        } catch (Exception ex) {
            log.warn("Yuheng audio transcription failed tenant={} file={} errorType={} msg={}",
                    tenantId, fileName, ex.getClass().getSimpleName(), ex.getMessage());
            return null;
        }
    }

    public GroundingResultVO executeGrounding(
            long tenantId,
            @Nullable String actingSubject,
            String mode,
            String query,
            @Nullable List<String> urls,
            @Nullable String model) {
        URI uri = URI.create(normalizeBaseUrl(properties.getYuhengModelBaseUrl()) + "/v1/grounding/search");
        String normalizedMode = MODE_URL_CONTEXT.equalsIgnoreCase(mode) ? MODE_URL_CONTEXT : MODE_SEARCH;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", (model == null || model.isBlank()) ? properties.getDefaultModel() : model.trim());
        body.put("mode", normalizedMode);
        body.put("query", query);
        if (urls != null && !urls.isEmpty()) {
            body.put("urls", urls);
        }
        if (actingSubject != null && !actingSubject.isBlank()) {
            body.put("user", actingSubject.trim());
        }
        body.put("maxOutputTokens", 2048);

        String raw = restClient.post()
                .uri(uri)
                .headers(headers -> applyAuthHeaders(headers, tenantId))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(String.class);
        if (raw == null || raw.isBlank()) {
            return new GroundingResultVO("", List.of(), List.of(), null);
        }
        try {
            JsonNode root = objectMapper.readTree(raw);
            JsonNode data = (root.has("answer") || root.has("text") || root.has("sources")) ? root : root.path("data");
            String answer = textOrNull(data.path("answer"));
            if (answer == null) {
                answer = data.path("text").asText("");
            }
            String searchEntryHtml = textOrNull(data.path("searchEntryPointHtml"));

            List<String> searchQueries = new ArrayList<>();
            if (data.path("webSearchQueries").isArray()) {
                for (JsonNode q : data.path("webSearchQueries")) {
                    if (q.isTextual() && !q.asText().isBlank()) {
                        searchQueries.add(q.asText().trim());
                    }
                }
            }

            List<WebSourceVO> sources = new ArrayList<>();
            JsonNode sourcesNode = data.path("sources");
            if (sourcesNode.isArray()) {
                for (JsonNode src : sourcesNode) {
                    String srcUri = textOrNull(src.path("uri"));
                    if (srcUri == null) {
                        srcUri = textOrNull(src.path("url"));
                    }
                    if (srcUri == null) {
                        continue;
                    }
                    String title = textOrNull(src.path("title"));
                    String domain = textOrNull(src.path("domain"));
                    if (domain == null) {
                        try {
                            domain = URI.create(srcUri).getHost();
                        } catch (Exception ignored) {
                            domain = "";
                        }
                    }
                    String snippet = textOrNull(src.path("snippet"));
                    if (snippet == null) {
                        snippet = textOrNull(src.path("excerpt"));
                    }
                    sources.add(new WebSourceVO(
                            title == null ? (domain == null || domain.isBlank() ? srcUri : domain) : title,
                            srcUri,
                            domain == null ? "" : domain,
                            snippet == null ? "" : snippet));
                }
            }
            return new GroundingResultVO(answer, List.copyOf(sources), List.copyOf(searchQueries), searchEntryHtml);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to parse Yuheng grounding response: " + ex.getMessage(), ex);
        }
    }

    private void applyAuthHeaders(HttpHeaders headers, long tenantId) {
        if (tokenClient != null) {
            String token = tokenClient.getAccessToken(properties.getYuhengAudience(), properties.getYuhengScopes());
            if (token != null && !token.isBlank()) {
                headers.setBearerAuth(token);
            }
        }
        headers.set(TianquanClientCredentialsClient.HEADER_TENANT_ID, Long.toString(tenantId));
    }

    @Nullable
    private static String textOrNull(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        String val = node.asText(null);
        return val == null || val.isBlank() ? null : val.trim();
    }

    private static String normalizeBaseUrl(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    public record WebSourceVO(String title, String uri, String domain, String snippet) {
    }

    public record GroundingResultVO(
            String answer,
            List<WebSourceVO> sources,
            List<String> webSearchQueries,
            @Nullable String searchEntryPointHtml) {
    }
}
