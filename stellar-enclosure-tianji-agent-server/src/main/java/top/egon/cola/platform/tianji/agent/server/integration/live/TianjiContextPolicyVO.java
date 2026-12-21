package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;

/**
 * Published context engineering policy resolved from a pinned Tianshu SI Agent version.
 */
public record TianjiContextPolicyVO(
        int windowTokens,
        int historyMinKeepTurns,
        CompactionPolicyVO compaction,
        int toolResultOffloadBytes,
        boolean captureContent) {

    public static final int DEFAULT_WINDOW_TOKENS = 128_000;
    public static final int DEFAULT_HISTORY_MIN_KEEP_TURNS = 2;
    public static final int DEFAULT_OFFLOAD_BYTES = 4_096;

    public TianjiContextPolicyVO {
        windowTokens = clamp(windowTokens, 4_096, 2_000_000);
        historyMinKeepTurns = clamp(historyMinKeepTurns, 0, 100);
        compaction = compaction == null ? CompactionPolicyVO.defaults() : compaction;
        toolResultOffloadBytes = clamp(toolResultOffloadBytes, 512, 1_048_576);
    }

    public static TianjiContextPolicyVO defaults() {
        return new TianjiContextPolicyVO(
                DEFAULT_WINDOW_TOKENS,
                DEFAULT_HISTORY_MIN_KEEP_TURNS,
                CompactionPolicyVO.defaults(),
                DEFAULT_OFFLOAD_BYTES,
                true);
    }

    public static TianjiContextPolicyVO read(JsonNode spec, Map<String, Integer> modelWindows, String modelAlias) {
        int defaultWindow = modelWindows != null && modelAlias != null && modelWindows.containsKey(modelAlias)
                ? modelWindows.get(modelAlias)
                : DEFAULT_WINDOW_TOKENS;
        if (spec == null || !spec.isObject() || !spec.path("contextPolicy").isObject()) {
            return new TianjiContextPolicyVO(
                    defaultWindow,
                    DEFAULT_HISTORY_MIN_KEEP_TURNS,
                    CompactionPolicyVO.defaults(),
                    DEFAULT_OFFLOAD_BYTES,
                    true);
        }
        JsonNode node = spec.path("contextPolicy");
        int window = node.path("windowTokens").isInt() ? node.path("windowTokens").asInt(defaultWindow) : defaultWindow;
        int minKeep = node.path("historyMinKeepTurns").isInt()
                ? node.path("historyMinKeepTurns").asInt(DEFAULT_HISTORY_MIN_KEEP_TURNS)
                : DEFAULT_HISTORY_MIN_KEEP_TURNS;
        int offloadBytes = node.path("toolResultOffloadBytes").isInt()
                ? node.path("toolResultOffloadBytes").asInt(DEFAULT_OFFLOAD_BYTES)
                : DEFAULT_OFFLOAD_BYTES;
        boolean capture = !node.has("captureContent") || node.path("captureContent").asBoolean(true);
        return new TianjiContextPolicyVO(
                window,
                minKeep,
                CompactionPolicyVO.read(node.path("compaction")),
                offloadBytes,
                capture);
    }

    public record CompactionPolicyVO(
            boolean enabled,
            double triggerRatio,
            int afterTurns,
            int summaryMaxTokens) {

        public CompactionPolicyVO {
            triggerRatio = Math.max(0.1d, Math.min(0.95d, Double.isFinite(triggerRatio) ? triggerRatio : 0.6d));
            afterTurns = clamp(afterTurns, 2, 200);
            summaryMaxTokens = clamp(summaryMaxTokens, 128, 16_000);
        }

        public static CompactionPolicyVO defaults() {
            return new CompactionPolicyVO(true, 0.6d, 12, 1_500);
        }

        public static CompactionPolicyVO read(JsonNode node) {
            if (node == null || !node.isObject()) {
                return defaults();
            }
            boolean enabled = !node.has("enabled") || node.path("enabled").asBoolean(true);
            double ratio = node.path("triggerRatio").isNumber() ? node.path("triggerRatio").asDouble(0.6d) : 0.6d;
            int turns = node.path("afterTurns").isInt() ? node.path("afterTurns").asInt(12) : 12;
            int maxTokens = node.path("summaryMaxTokens").isInt() ? node.path("summaryMaxTokens").asInt(1_500) : 1_500;
            return new CompactionPolicyVO(enabled, ratio, turns, maxTokens);
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
