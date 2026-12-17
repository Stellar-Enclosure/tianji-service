package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import top.egon.cola.platform.tianquan.auth.starter.TianquanClientCredentialsClient;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Authenticated HTTP client calling Yaoguang Workspace knowledge base listing and multi-KB
 * hybrid retrieval ({@code POST /api/v1/yuheng/admin/workspace/retrieve}) via unified Tianquan M2M JWTs.
 */
@Slf4j
public class YaoguangKnowledgeHttpClient {

    private static final String WORKSPACE_PREFIX = "/api/v1/yuheng/admin/workspace";

    private final RestClient restClient;
    private final TianquanClientCredentialsClient tokenClient;
    private final TianjiIntegratedRuntimeProperties properties;
    private final ObjectMapper objectMapper;

    public YaoguangKnowledgeHttpClient(
            RestClient restClient,
            TianquanClientCredentialsClient tokenClient,
            TianjiIntegratedRuntimeProperties properties,
            ObjectMapper objectMapper) {
        this.restClient = Objects.requireNonNull(restClient, "restClient");
        this.tokenClient = tokenClient;
        this.properties = Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    public List<YaoguangKnowledgeBaseVO> listKnowledgeBases(long tenantId) {
        URI uri = URI.create(normalizeBaseUrl(properties.getYaoguangBaseUrl()) + WORKSPACE_PREFIX + "/knowledge-bases");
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
            JsonNode items = root.path("items");
            if (!items.isArray()) {
                items = root.path("data").path("items");
            }
            if (!items.isArray()) {
                return List.of();
            }
            List<YaoguangKnowledgeBaseVO> out = new ArrayList<>();
            for (JsonNode item : items) {
                String id = textOrNull(item.path("id"));
                if (id == null) {
                    id = textOrNull(item.path("kbId"));
                }
                if (id == null) {
                    continue;
                }
                out.add(new YaoguangKnowledgeBaseVO(
                        id,
                        textOrDefault(item.path("name"), id),
                        textOrDefault(item.path("description"), ""),
                        textOrDefault(item.path("kbScope"), "TENANT_PRIVATE"),
                        textOrDefault(item.path("visibility"), "PRIVATE"),
                        textOrDefault(item.path("chatModel"), ""),
                        textOrDefault(item.path("embeddingModel"), ""),
                        item.path("documentCount").asInt(0)
                ));
            }
            return List.copyOf(out);
        } catch (Exception ex) {
            log.warn("Yaoguang listKnowledgeBases failed tenant={} errorType={} msg={}",
                    tenantId, ex.getClass().getSimpleName(), ex.getMessage());
            return List.of();
        }
    }

    public YaoguangRetrievalResultVO retrieve(long tenantId, String query, List<String> kbIds, int topK, String searchMode) {
        URI uri = URI.create(normalizeBaseUrl(properties.getYaoguangBaseUrl()) + WORKSPACE_PREFIX + "/retrieve");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("query", query);
        payload.put("topK", Math.max(1, Math.min(10, topK)));
        payload.put("searchMode", searchMode == null || searchMode.isBlank() ? "HYBRID" : searchMode.trim().toUpperCase());
        payload.put("autoDiscoverKbs", true);
        if (kbIds != null && !kbIds.isEmpty()) {
            payload.put("kbIds", kbIds);
        }
        try {
            String raw = restClient.post()
                    .uri(uri)
                    .headers(headers -> applyAuthHeaders(headers, tenantId))
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(String.class);
            if (raw == null || raw.isBlank()) {
                return new YaoguangRetrievalResultVO(List.of(), "HYBRID", 0, 0L, 0L);
            }
            JsonNode root = objectMapper.readTree(raw);
            JsonNode container = root.has("hits") ? root : root.path("data");
            JsonNode hitsNode = container.path("hits");
            List<YaoguangHitVO> hits = new ArrayList<>();
            if (hitsNode.isArray()) {
                for (JsonNode hit : hitsNode) {
                    hits.add(new YaoguangHitVO(
                            textOrDefault(hit.path("kbId"), ""),
                            textOrDefault(hit.path("kbName"), ""),
                            textOrDefault(hit.path("kbScope"), ""),
                            textOrDefault(hit.path("chunkId"), ""),
                            textOrDefault(hit.path("documentId"), ""),
                            textOrDefault(hit.path("title"), textOrDefault(hit.path("fileName"), "untitled")),
                            textOrDefault(hit.path("fileName"), ""),
                            textOrDefault(hit.path("headingPath"), ""),
                            textOrDefault(hit.path("excerpt"), ""),
                            hit.path("score").asDouble(0.0d),
                            hit.path("vectorScore").isNumber() ? hit.path("vectorScore").asDouble() : null,
                            hit.path("ftsScore").isNumber() ? hit.path("ftsScore").asDouble() : null
                    ));
                }
            }
            return new YaoguangRetrievalResultVO(
                    List.copyOf(hits),
                    textOrDefault(container.path("searchMode"), "HYBRID"),
                    container.path("authorizedDocCount").asInt(0),
                    container.path("embeddingMs").asLong(0L),
                    container.path("searchMs").asLong(0L)
            );
        } catch (Exception ex) {
            log.warn("Yaoguang hybrid retrieve failed tenant={} errorType={} msg={}",
                    tenantId, ex.getClass().getSimpleName(), ex.getMessage());
            return new YaoguangRetrievalResultVO(List.of(), "HYBRID", 0, 0L, 0L);
        }
    }

    private void applyAuthHeaders(HttpHeaders headers, long tenantId) {
        if (tokenClient != null) {
            String token = tokenClient.getAccessToken(properties.getYaoguangAudience(), properties.getYaoguangScopes());
            if (token != null && !token.isBlank()) {
                headers.setBearerAuth(token);
            }
        }
        headers.set(TianquanClientCredentialsClient.HEADER_TENANT_ID, Long.toString(tenantId));
    }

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

    private static String normalizeBaseUrl(String baseUrl) {
        String trimmed = baseUrl == null ? "" : baseUrl.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    public record YaoguangKnowledgeBaseVO(
            String id,
            String name,
            String description,
            String kbScope,
            String visibility,
            String chatModel,
            String embeddingModel,
            int documentCount) {
    }

    public record YaoguangHitVO(
            String kbId,
            String kbName,
            String kbScope,
            String chunkId,
            String documentId,
            String title,
            String fileName,
            String headingPath,
            String excerpt,
            double score,
            Double vectorScore,
            Double ftsScore) {
    }

    public record YaoguangRetrievalResultVO(
            List<YaoguangHitVO> hits,
            String searchMode,
            int authorizedDocCount,
            long embeddingMs,
            long searchMs) {
    }
}
