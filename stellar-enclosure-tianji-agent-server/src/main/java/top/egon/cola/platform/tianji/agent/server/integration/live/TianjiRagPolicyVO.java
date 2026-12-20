package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Locale;

/** Published retrieval policy. Budgets are enforced by the host around Agent Flow calls. */
public record TianjiRagPolicyVO(String orchestrationMode, String searchMode, int maxRounds,
        int maxToolCalls, int maxModelCalls, int topK, int maxEvidenceTokens, int timeoutSeconds,
        boolean rerankEnabled, boolean queryRewriteEnabled) {

    public TianjiRagPolicyVO {
        orchestrationMode = mode(orchestrationMode, "AGENTIC", "WORKFLOW", "AGENTIC", "AUTO");
        searchMode = mode(searchMode, "HYBRID", "HYBRID", "VECTOR", "KEYWORD");
        require(maxRounds, 1, 8); require(maxToolCalls, 1, 32); require(maxModelCalls, 1, 32);
        require(topK, 1, 30); require(maxEvidenceTokens, 1024, 64000); require(timeoutSeconds, 5, 300);
    }

    public static TianjiRagPolicyVO read(JsonNode spec) {
        JsonNode policy = spec.path("ragPolicy");
        return new TianjiRagPolicyVO(policy.path("orchestrationMode").asText(policy.isObject() ? "WORKFLOW" : "AGENTIC"),
                policy.path("searchMode").asText("HYBRID"), policy.path("maxRounds").asInt(3),
                policy.path("maxToolCalls").asInt(8), policy.path("maxModelCalls").asInt(10),
                policy.path("topK").asInt(8), policy.path("maxEvidenceTokens").asInt(16000),
                policy.path("timeoutSeconds").asInt(60), policy.path("rerankEnabled").asBoolean(false),
                policy.path("queryRewriteEnabled").asBoolean(true));
    }

    public static TianjiRagPolicyVO legacy() {
        return new TianjiRagPolicyVO("AGENTIC", "HYBRID", 3, 8, 10, 8, 16000, 120, false, true);
    }

    public TianjiRagPolicyVO overrides(String requestedMode, String requestedSearchMode) {
        return new TianjiRagPolicyVO(requestedMode == null ? orchestrationMode : requestedMode,
                requestedSearchMode == null ? searchMode : requestedSearchMode, maxRounds, maxToolCalls,
                maxModelCalls, topK, maxEvidenceTokens, timeoutSeconds, rerankEnabled, queryRewriteEnabled);
    }

    private static String mode(String value, String fallback, String... allowed) {
        String result = value == null || value.isBlank() ? fallback : value.trim().toUpperCase(Locale.ROOT);
        if (!java.util.Set.of(allowed).contains(result)) throw new IllegalArgumentException("Unsupported RAG mode");
        return result;
    }

    private static void require(int value, int min, int max) {
        if (value < min || value > max) throw new IllegalArgumentException("RAG policy limit out of bounds");
    }
}
