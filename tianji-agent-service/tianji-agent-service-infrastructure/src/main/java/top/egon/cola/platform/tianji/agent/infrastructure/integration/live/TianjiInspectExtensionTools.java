package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;


import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO.TianjiAgentStreamObserver;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.InstallProposalVO;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Spring AI {@link ToolCallback} implementations for {@code inspect_mcp} and {@code inspect_skill},
 * allowing users to paste an external HTTPS MCP endpoint or a GitHub Skill URL directly into the chat
 * composer so the Agent inspects, security-scans, and emits an interactive {@code AgentInstallCard}.
 */
@Slf4j
public final class TianjiInspectExtensionTools {

    public static final String TOOL_INSPECT_MCP = "inspect_mcp";
    public static final String TOOL_INSPECT_SKILL = "inspect_skill";

    private static final String MCP_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "url": {
                  "type": "string",
                  "description": "Public HTTPS remote MCP server endpoint URL pasted by the user"
                }
              },
              "required": ["url"]
            }
            """;

    private static final String SKILL_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "githubUrl": {
                  "type": "string",
                  "description": "Public https://github.com/<owner>/<repo>[/tree/<ref>/<subpath>] URL containing SKILL.md"
                }
              },
              "required": ["githubUrl"]
            }
            """;

    private final TianjiExtensionOnboardingService onboardingService;
    private final ObjectMapper objectMapper;
    private final TrustedAgentActor actor;
    private final String runId;
    @Nullable
    private final String parentRunId;
    private final int depth;
    private final TianjiAgentStreamObserver observer;

    private final List<TianjiAgentToolTraceVO> traces = new CopyOnWriteArrayList<>();
    private final List<InstallProposalVO> proposals = new CopyOnWriteArrayList<>();

    public TianjiInspectExtensionTools(
            TianjiExtensionOnboardingService onboardingService,
            ObjectMapper objectMapper,
            TrustedAgentActor actor,
            String runId,
            @Nullable String parentRunId,
            int depth,
            TianjiAgentStreamObserver observer) {
        this.onboardingService = onboardingService;
        this.objectMapper = objectMapper;
        this.actor = actor;
        this.runId = runId;
        this.parentRunId = parentRunId;
        this.depth = depth;
        this.observer = observer;
    }

    public List<ToolCallback> callbacks() {
        return List.of(new InspectMcpTool(), new InspectSkillTool());
    }

    public List<TianjiAgentToolTraceVO> traces() {
        return List.copyOf(traces);
    }

    public List<InstallProposalVO> proposals() {
        return List.copyOf(proposals);
    }

    private final class InspectMcpTool implements ToolCallback {

        @Override
        public ToolDefinition getToolDefinition() {
            return ToolDefinition.builder()
                    .name(TOOL_INSPECT_MCP)
                    .description("Inspect an external HTTPS MCP server URL when the user asks to connect, inspect, or onboard a remote MCP endpoint. Emits a one-click install card scoped to the user (SELF).")
                    .inputSchema(MCP_SCHEMA)
                    .build();
        }

        @Override
        public String call(String toolInput) {
            long start = System.currentTimeMillis();
            String callId = "insp-mcp-" + UUID.randomUUID().toString().substring(0, 10);
            String safeArgs = toolInput == null || toolInput.isBlank() ? "{}" : toolInput;
            String url = "";
            try {
                url = objectMapper.readTree(safeArgs).path("url").asText("").trim();
            } catch (Exception ignored) {
            }
            observer.onToolCallStarted(new TianjiAgentToolTraceVO(
                    callId, "INSPECT", TOOL_INSPECT_MCP, url, runId, parentRunId, depth, safeArgs,
                    null, 0, 0L, "RUNNING", List.of()));
            try {
                InstallProposalVO proposal = onboardingService.inspectMcpEndpoint(actor, url);
                proposals.add(proposal);
                observer.onInstallProposal(proposal);
                long latency = System.currentTimeMillis() - start;
                TianjiAgentToolTraceVO ok = new TianjiAgentToolTraceVO(
                        callId, "INSPECT", TOOL_INSPECT_MCP, url, runId, parentRunId, depth, safeArgs,
                        "Discovered " + proposal.tools().size() + " MCP tool(s), ready for SELF install",
                        proposal.tools().size(), latency, "SUCCEEDED", List.of());
                traces.add(ok);
                observer.onToolCallFinished(ok);

                Map<String, Object> out = new LinkedHashMap<>();
                out.put("proposalId", proposal.proposalId());
                out.put("displayName", proposal.displayName());
                out.put("resourceKey", proposal.resourceKey());
                out.put("riskLevel", proposal.riskLevel());
                out.put("toolCount", proposal.tools().size());
                out.put("visibilityScope", "SELF");
                out.put("message", "Install card emitted to UI. Prompt the user to review the tools and click '接入' to activate it under personal SELF visibility.");
                return objectMapper.writeValueAsString(out);
            } catch (Exception ex) {
                long latency = System.currentTimeMillis() - start;
                String err = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                TianjiAgentToolTraceVO fail = new TianjiAgentToolTraceVO(
                        callId, "INSPECT", TOOL_INSPECT_MCP, url, runId, parentRunId, depth, safeArgs,
                        err, 0, latency, "FAILED", List.of());
                traces.add(fail);
                observer.onToolCallFinished(fail);
                return "{\"error\":\"MCP inspection failed: " + err.replace("\"", "'") + "\"}";
            }
        }
    }

    private final class InspectSkillTool implements ToolCallback {

        @Override
        public ToolDefinition getToolDefinition() {
            return ToolDefinition.builder()
                    .name(TOOL_INSPECT_SKILL)
                    .description("Inspect a GitHub Skill URL (containing SKILL.md) when the user pastes a GitHub link to onboard a Skill. Pins the 40-hex commit SHA, scans files, and emits a one-click SELF install card.")
                    .inputSchema(SKILL_SCHEMA)
                    .build();
        }

        @Override
        public String call(String toolInput) {
            long start = System.currentTimeMillis();
            String callId = "insp-skill-" + UUID.randomUUID().toString().substring(0, 10);
            String safeArgs = toolInput == null || toolInput.isBlank() ? "{}" : toolInput;
            String githubUrl = "";
            try {
                githubUrl = objectMapper.readTree(safeArgs).path("githubUrl").asText("").trim();
            } catch (Exception ignored) {
            }
            observer.onToolCallStarted(new TianjiAgentToolTraceVO(
                    callId, "INSPECT", TOOL_INSPECT_SKILL, githubUrl, runId, parentRunId, depth, safeArgs,
                    null, 0, 0L, "RUNNING", List.of()));
            try {
                InstallProposalVO proposal = onboardingService.inspectGithubSkill(actor, githubUrl);
                proposals.add(proposal);
                observer.onInstallProposal(proposal);
                long latency = System.currentTimeMillis() - start;
                TianjiAgentToolTraceVO ok = new TianjiAgentToolTraceVO(
                        callId, "INSPECT", TOOL_INSPECT_SKILL, githubUrl, runId, parentRunId, depth, safeArgs,
                        "Pinned commit " + (proposal.pinnedCommitSha() == null ? "" : proposal.pinnedCommitSha().substring(0, 8))
                                + ", scanned " + proposal.filesCount() + " file(s)",
                        proposal.filesCount(), latency, "SUCCEEDED", List.of());
                traces.add(ok);
                observer.onToolCallFinished(ok);

                Map<String, Object> out = new LinkedHashMap<>();
                out.put("proposalId", proposal.proposalId());
                out.put("displayName", proposal.displayName());
                out.put("resourceKey", proposal.resourceKey());
                out.put("pinnedCommitSha", proposal.pinnedCommitSha());
                out.put("filesCount", proposal.filesCount());
                out.put("requiresSandbox", proposal.requiresSandbox());
                out.put("riskLevel", proposal.riskLevel());
                out.put("visibilityScope", "SELF");
                out.put("message", "Skill install card emitted to UI. Tell the user the pinned commit and scanned summary, and invite them to click '接入' to install under personal SELF visibility.");
                return objectMapper.writeValueAsString(out);
            } catch (Exception ex) {
                long latency = System.currentTimeMillis() - start;
                String err = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                TianjiAgentToolTraceVO fail = new TianjiAgentToolTraceVO(
                        callId, "INSPECT", TOOL_INSPECT_SKILL, githubUrl, runId, parentRunId, depth, safeArgs,
                        err, 0, latency, "FAILED", List.of());
                traces.add(fail);
                observer.onToolCallFinished(fail);
                return "{\"error\":\"GitHub Skill inspection failed: " + err.replace("\"", "'") + "\"}";
            }
        }
    }
}
