package top.egon.cola.platform.tianji.agent.server.integration.live;

/** Actual retrieval execution summary exposed by both synchronous and SSE responses. */
public record TianjiRagExecutionVO(String requestedMode, String effectiveMode, String searchMode,
        int rounds, int toolCalls, String stopReason, boolean degraded) {
    public java.util.Map<String, Object> toMap() {
        return java.util.Map.of("requestedMode", requestedMode, "effectiveMode", effectiveMode,
                "searchMode", searchMode, "rounds", rounds, "toolCalls", toolCalls, "stopReason", stopReason, "degraded", degraded);
    }
}
