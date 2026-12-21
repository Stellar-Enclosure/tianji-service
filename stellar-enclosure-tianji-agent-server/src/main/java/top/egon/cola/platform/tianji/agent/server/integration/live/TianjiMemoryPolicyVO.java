package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Published governed long-term memory policy resolved from a pinned Tianshu SI Agent version.
 * Strictly bounded to the authenticated user's own {@code agent:{agentKey}} and {@code user:profile} scopes.
 */
public record TianjiMemoryPolicyVO(
        boolean enabled,
        List<String> kinds,
        int recallLimit,
        String maxSensitivity,
        String writeMode,
        double minConfidence,
        int maxWritesPerTurn,
        int maxActiveEntries,
        boolean profileRead,
        boolean profileWrite,
        String retentionPolicyRef) {

    private static final Set<String> ALLOWED_KINDS = Set.of("PREFERENCE", "FACT", "EXPERIENCE");
    private static final Set<String> ALLOWED_SENSITIVITY = Set.of("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED");

    public TianjiMemoryPolicyVO {
        List<String> normalizedKinds = new ArrayList<>();
        if (kinds != null) {
            Set<String> seen = new LinkedHashSet<>();
            for (String kind : kinds) {
                if (kind == null) {
                    continue;
                }
                String upper = kind.trim().toUpperCase(Locale.ROOT);
                if (ALLOWED_KINDS.contains(upper) && seen.add(upper)) {
                    normalizedKinds.add(upper);
                }
            }
        }
        kinds = normalizedKinds.isEmpty() ? List.of("PREFERENCE", "FACT") : List.copyOf(normalizedKinds);
        recallLimit = Math.max(1, Math.min(50, recallLimit));
        String upperSens = maxSensitivity == null ? "INTERNAL" : maxSensitivity.trim().toUpperCase(Locale.ROOT);
        maxSensitivity = ALLOWED_SENSITIVITY.contains(upperSens) ? upperSens : "INTERNAL";
        String upperMode = writeMode == null ? "AUTO" : writeMode.trim().toUpperCase(Locale.ROOT);
        writeMode = "DISABLED".equals(upperMode) ? "DISABLED" : "AUTO";
        minConfidence = Math.max(0.0d, Math.min(1.0d, Double.isFinite(minConfidence) ? minConfidence : 0.7d));
        maxWritesPerTurn = Math.max(0, Math.min(20, maxWritesPerTurn));
        maxActiveEntries = Math.max(1, Math.min(5_000, maxActiveEntries));
        retentionPolicyRef = (retentionPolicyRef == null || retentionPolicyRef.isBlank())
                ? "tianji-memory-default@1"
                : retentionPolicyRef.trim();
    }

    public static TianjiMemoryPolicyVO defaults() {
        return new TianjiMemoryPolicyVO(
                true,
                List.of("PREFERENCE", "FACT"),
                8,
                "INTERNAL",
                "AUTO",
                0.7d,
                5,
                500,
                true,
                true,
                "tianji-memory-default@1");
    }

    public static TianjiMemoryPolicyVO read(JsonNode spec) {
        if (spec == null || !spec.isObject() || !spec.path("memoryPolicy").isObject()) {
            return defaults();
        }
        JsonNode node = spec.path("memoryPolicy");
        boolean enabled = !node.has("enabled") || node.path("enabled").asBoolean(true);
        List<String> kinds = new ArrayList<>();
        if (node.path("kinds").isArray()) {
            for (JsonNode item : node.path("kinds")) {
                if (item.isTextual()) {
                    kinds.add(item.asText());
                }
            }
        }
        int recallLimit = node.path("recallLimit").isInt() ? node.path("recallLimit").asInt(8) : 8;
        String maxSensitivity = node.path("maxSensitivity").asText("INTERNAL");
        String writeMode = node.path("writeMode").asText("AUTO");
        double minConfidence = node.path("minConfidence").isNumber() ? node.path("minConfidence").asDouble(0.7d) : 0.7d;
        int maxWritesPerTurn = node.path("maxWritesPerTurn").isInt() ? node.path("maxWritesPerTurn").asInt(5) : 5;
        int maxActiveEntries = node.path("maxActiveEntries").isInt() ? node.path("maxActiveEntries").asInt(500) : 500;
        JsonNode profile = node.path("profile");
        boolean profileRead = !profile.isObject() || !profile.has("read") || profile.path("read").asBoolean(true);
        boolean profileWrite = !profile.isObject() || !profile.has("write") || profile.path("write").asBoolean(true);
        String retentionRef = node.path("retentionPolicyRef").asText("tianji-memory-default@1");
        return new TianjiMemoryPolicyVO(
                enabled,
                kinds,
                recallLimit,
                maxSensitivity,
                writeMode,
                minConfidence,
                maxWritesPerTurn,
                maxActiveEntries,
                profileRead,
                profileWrite,
                retentionRef);
    }
}
