package top.egon.cola.platform.tianji.agent.common.constant;

/** Shared HTTP route path and bean qualifier constants for Tianji Agent Service. */
public final class AgentRoutePaths {
    public static final String CHECKPOINT_RESUME_PATH = "/api/tianji/v1/agent-checkpoints/resume";
    public static final String RUNTIME_TEMPLATE_PATH = "/api/tianji/v2/agent-definitions";
    public static final String LINKED_RUNTIME_SUBMIT_PATH = "/api/tianji/v2/agent-process-dispatches/submit";
    public static final String RESULT_ARTIFACT_VERIFIER = "tianjiAgentResultArtifactVerifier";

    private AgentRoutePaths() { }
}
