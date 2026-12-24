package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Set;

/** A policy is derived only from the selected published SI version, never from a chat request. */
public record TianjiSandboxPolicyVO(String mode, int maxToolCalls, int timeoutSeconds) {
    public static final TianjiSandboxPolicyVO INHERIT = new TianjiSandboxPolicyVO("INHERIT", 50, 30);
    public static final TianjiSandboxPolicyVO DISABLED = new TianjiSandboxPolicyVO("DISABLED", 1, 1);

    static TianjiSandboxPolicyVO read(JsonNode spec) {
        if (spec == null || !spec.isObject()) return DISABLED;
        if (!spec.has("sandbox")) return INHERIT;
        JsonNode policy = spec.path("sandbox");
        if (!policy.isObject()) throw invalid();
        var names = policy.fieldNames();
        while (names.hasNext()) {
            if (!Set.of("mode", "maxToolCalls", "timeoutSeconds").contains(names.next())) throw invalid();
        }
        String mode = policy.has("mode") ? policy.path("mode").asText() : "INHERIT";
        if (policy.has("mode") && !Set.of("SCRIPT", "WORKSPACE", "DISABLED").contains(mode)) throw invalid();
        return new TianjiSandboxPolicyVO(mode, limit(policy, "maxToolCalls", 50, 50), limit(policy, "timeoutSeconds", 30, 60));
    }

    boolean scripts(TianjiIntegratedRuntimeProperties props) {
        return props.isSandboxEnabled() && !"DISABLED".equals(mode);
    }

    boolean workspace(TianjiIntegratedRuntimeProperties props, String key, String chatId, int depth) {
        return scripts(props) && props.isCodingEnabled() && depth == 0 && chatId != null && !chatId.isBlank()
                && ("WORKSPACE".equals(mode) || ("INHERIT".equals(mode) && props.getDefaultChatAgentKey().equals(key)));
    }

    private static int limit(JsonNode node, String key, int fallback, int limit) {
        if (!node.has(key)) return fallback;
        var v = node.get(key);
        if (!v.isIntegralNumber() || !v.canConvertToInt() || v.intValue() < 1 || v.intValue() > limit) throw invalid();
        return v.intValue();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid published sandbox policy");
    }
}
