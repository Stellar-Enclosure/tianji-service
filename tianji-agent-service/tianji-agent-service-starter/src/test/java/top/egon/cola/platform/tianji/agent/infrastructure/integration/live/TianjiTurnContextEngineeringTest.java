package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;



import top.egon.cola.platform.tianji.agent.common.live.TianjiContextPolicyVO;
import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import top.egon.cola.platform.tianji.agent.common.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.TurnContextContentVO;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.ChatMessageVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiTurnContextAssembler.AssembledTurnContextVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiTurnContextAssembler.AssemblyInputVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiTurnContextAssembler.BudgetExceededAssemblyException;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiTurnContextAssembler.EvidenceSlotVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiTurnContextAssembler.MemoryCandidateSlotVO;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.TurnContextManifestViewVO;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TianjiTurnContextEngineeringTest {

    private static final TrustedAgentActor USER_A = TrustedAgentActor.verified(
            100L, TrustedAgentActor.SubjectType.USER, "alice", "https://tianquan.stellar.internal/tenants/100");
    private static final TrustedAgentActor USER_B = TrustedAgentActor.verified(
            100L, TrustedAgentActor.SubjectType.USER, "bob", "https://tianquan.stellar.internal/tenants/100");

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    public void progressiveTrimmingDropsZ3ThenZ2ThenOldestCompleteZ4TurnsKeepingToolPairsIntact() {
        TianjiTurnContextAssembler assembler = new TianjiTurnContextAssembler(objectMapper);

        TianjiAgentToolTraceVO toolCall = new TianjiAgentToolTraceVO(
                "call-1", "RAG", "yaoguang_knowledge_search", "kb-1",
                "run-prev", null, 0, "{\"query\":\"SOP\"}", "Found 2 chunks", 2, 18L, "OK", List.of());

        List<ChatMessageVO> history = List.of(
                new ChatMessageVO("u-1", "user", "Turn 1 old question ".repeat(260), "c-1", null,
                        "ops-agent", null, null, null, List.of(), List.of(), null, "COMPLETED", Instant.now()),
                new ChatMessageVO("a-1", "assistant", "Turn 1 old answer ".repeat(260), "c-1", "run-1",
                        "ops-agent", "Ops", 1L, "gemini-3-8-flash", List.of(toolCall), List.of(), null, "COMPLETED", Instant.now()),
                new ChatMessageVO("u-2", "user", "Turn 2 recent question", "c-2", null,
                        "ops-agent", null, null, null, List.of(), List.of(), null, "COMPLETED", Instant.now()),
                new ChatMessageVO("a-2", "assistant", "Turn 2 recent answer", "c-2", "run-2",
                        "ops-agent", "Ops", 1L, "gemini-3-8-flash", List.of(toolCall), List.of(), null, "COMPLETED", Instant.now())
        );

        List<MemoryCandidateSlotVO> memories = List.of(
                new MemoryCandidateSlotVO("agent:ops-agent", "mem-high", 1L, "PREFERENCE", "Always classify P1/P2.", 0.95d, 0, false),
                new MemoryCandidateSlotVO("user:profile", "mem-low", 1L, "PREFERENCE", "Verbose background preference ".repeat(140), 0.72d, 0, false)
        );
        List<EvidenceSlotVO> evidences = List.of(
                new EvidenceSlotVO("chunk-1", "1", "Primary SOP chunk", 0.98d, 0),
                new EvidenceSlotVO("chunk-2", "1", "Large secondary chunk ".repeat(260), 0.61d, 0)
        );

        // Tight 4096-token window with maxOutput=2800 -> outputReserve=3005 -> inputBudget=1091 tokens
        TianjiContextPolicyVO tightPolicy = new TianjiContextPolicyVO(
                4_096, 1, TianjiContextPolicyVO.CompactionPolicyVO.defaults(), 4_096, true);

        AssembledTurnContextVO assembled = assembler.assemble(new AssemblyInputVO(
                "turn-3",
                "ops-agent",
                2L,
                "a".repeat(64),
                "ops_agent",
                "gemini-3-8-flash",
                2_800,
                4_000,
                tightPolicy,
                "You are Ops Incident Triage Agent.",
                List.of(),
                List.of(),
                List.of(),
                null,
                memories,
                evidences,
                history,
                List.of(),
                "Analyze current alert T1_RECON_9001.",
                null,
                List.of()));

        assertThat(assembled.estimatedInputTokens()).isLessThanOrEqualTo(4_096 - assembled.outputReserve());
        assertThat(assembled.trims()).isNotEmpty();
        assertThat(assembled.trims().getFirst().zone()).isEqualTo("Z3");
        // Kept turn u-2 has 4 ADK events: user -> model(functionCall) -> user(functionResponse) -> model(answer)
        assertThat(assembled.adkHistoryEvents()).hasSize(4);
        assertThat(assembled.adkHistoryEvents().get(1).content().orElseThrow().parts().orElseThrow().getFirst().functionCall())
                .isPresent();
        assertThat(assembled.adkHistoryEvents().get(2).content().orElseThrow().parts().orElseThrow().getFirst().functionResponse())
                .isPresent();
    }

    @Test
    public void throwsBudgetExceededWhenNonTrimmableInputExceedsWindow() {
        TianjiTurnContextAssembler assembler = new TianjiTurnContextAssembler(objectMapper);
        TianjiContextPolicyVO tinyPolicy = new TianjiContextPolicyVO(
                4_096, 2, TianjiContextPolicyVO.CompactionPolicyVO.defaults(), 4_096, true);

        assertThatThrownBy(() -> assembler.assemble(new AssemblyInputVO(
                "turn-over",
                "ops-agent",
                1L,
                "b".repeat(64),
                "ops_agent",
                "gemini-3-8-flash",
                2_048,
                4_000,
                tinyPolicy,
                "System prompt",
                List.of(),
                List.of(),
                List.of(),
                null,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                "Huge user payload ".repeat(1_500),
                null,
                List.of())))
                .isInstanceOf(BudgetExceededAssemblyException.class)
                .satisfies(ex -> assertThat(((AgentLedgerException) ex).code())
                        .isEqualTo(AgentErrorCodeEnum.TIANJI_BUDGET_EXCEEDED));
    }

    @Test
    public void offloadsLargeToolOutputsSortsToolsDeterministicallyAndIsolatesReadsByOwnerAndChat() throws Exception {
        TianjiAgentObjectStorageService storage = buildInlineStorage();
        String bigPayload = "LINE_DATA_0123456789_ABCDEFGHIJKLMNOPQRSTUVWXYZ\n".repeat(150);

        ToolCallback zebraTool = simpleTool("zebra_mcp_tool", bigPayload);
        ToolCallback alphaTool = simpleTool("alpha_small_tool", "short-ok");

        List<ToolCallback> userATools = TianjiToolResultOffloadSupport.wrapAndSortTools(
                List.of(zebraTool, alphaTool), storage, objectMapper, USER_A, "chat-alice-1", 1024);

        assertThat(userATools).extracting(t -> t.getToolDefinition().name())
                .containsExactly("alpha_small_tool", "read_tool_result", "zebra_mcp_tool");

        assertThat(userATools.get(0).call("{}")).isEqualTo("short-ok");

        String offloadedJson = userATools.get(2).call("{}");
        var node = objectMapper.readTree(offloadedJson);
        assertThat(node.path("offloaded").asBoolean()).isTrue();
        String ref = node.path("artifactRef").asText();
        assertThat(ref).startsWith("offload-");

        // User A can read slices via read_tool_result
        String sliceJson = userATools.get(1).call("{\"ref\":\"" + ref + "\",\"offsetChars\":0,\"limitChars\":120}");
        var sliceNode = objectMapper.readTree(sliceJson);
        assertThat(sliceNode.path("returnedChars").asInt()).isEqualTo(120);
        assertThat(sliceNode.path("content").asText()).isEqualTo(bigPayload.substring(0, 120));

        // User B cannot read User A's offloaded artifactRef!
        List<ToolCallback> userBTools = TianjiToolResultOffloadSupport.wrapAndSortTools(
                List.of(alphaTool), storage, objectMapper, USER_B, "chat-alice-1", 1024);
        String deniedJson = userBTools.get(1).call("{\"ref\":\"" + ref + "\"}");
        assertThat(deniedJson).contains("OFFLOAD_NOT_FOUND");
    }

    @Test
    public void encryptsRedactedTurnContextIsolatesUsersComputesDiffAndPurgesAfter7Days() {
        TianjiAgentObjectStorageService storage = buildInlineStorage();
        byte[] testMasterKey = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        TianjiContextContentCryptoService crypto = new TianjiContextContentCryptoService(
                testMasterKey, Duration.ofDays(7), objectMapper);
        TianjiTurnContextManifestRepository repo = new TianjiTurnContextManifestRepository(null, objectMapper);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        TianjiContextObservabilityMetrics metrics = new TianjiContextObservabilityMetrics(meterRegistry, null);
        TianjiTurnContextService service = new TianjiTurnContextService(repo, storage, crypto, metrics, false);
        TianjiTurnContextAssembler assembler = new TianjiTurnContextAssembler(objectMapper);

        // Turn 1 for User A containing a secret-like string
        AssembledTurnContextVO turn1 = assembler.assemble(new AssemblyInputVO(
                "u-1", "enterprise-knowledge-assistant", 2L, "c".repeat(64), "eka",
                "gemini-3-8-flash", 1024, 8000, TianjiContextPolicyVO.defaults(),
                "System Z0", List.of(), List.of(), List.of(), null, List.of(), List.of(),
                List.of(), List.of(),
                "Please debug token Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJhbGljZSJ9.signature123456 and password=MySuperSecret99",
                null, List.of()));
        service.recordCompletedTurn(
                USER_A, "chat-a", "run-a1", "u-1", "enterprise-knowledge-assistant", 2L, "c".repeat(64),
                "gemini-3-8-flash", true, turn1, 180L, 90L, 42L, "Checked configuration safely.", List.of());

        // Turn 2 for User A in same chat -> diff computed
        AssembledTurnContextVO turn2 = assembler.assemble(new AssemblyInputVO(
                "u-2", "enterprise-knowledge-assistant", 2L, "c".repeat(64), "eka",
                "gemini-3-8-flash", 1024, 8000, TianjiContextPolicyVO.defaults(),
                "System Z0", List.of(), List.of(), List.of(), null, List.of(),
                List.of(new EvidenceSlotVO("chunk-77", "1", "Retrieved KB SOP", 0.91d, 0)),
                List.of(), List.of(),
                "Follow-up question on SOP", null, List.of()));
        service.recordCompletedTurn(
                USER_A, "chat-a", "run-a2", "u-2", "enterprise-knowledge-assistant", 2L, "c".repeat(64),
                "gemini-3-8-flash", true, turn2, 240L, 120L, 55L, "Here is the SOP answer.", List.of());

        TurnContextManifestViewVO manifest2 = service.getOwnedManifest(USER_A, "run-a2");
        assertThat(manifest2.contentAvailable()).isTrue();
        assertThat(manifest2.previousTurnDiff()).isNotNull();
        assertThat(manifest2.previousTurnDiff().previousRunId()).isEqualTo("run-a1");
        assertThat(manifest2.previousTurnDiff().addedSources()).contains("RAG:chunk-77");

        // Decrypted content for User A must have secrets redacted!
        TurnContextContentVO content1 = service.getOwnedContent(USER_A, "run-a1");
        String renderedUserMsg = content1.messages().getLast().content();
        assertThat(renderedUserMsg).contains("[REDACTED]")
                .doesNotContain("MySuperSecret99")
                .doesNotContain("signature123456");

        // User B must NEVER see User A's manifest or decrypted content!
        assertThatThrownBy(() -> service.getOwnedManifest(USER_B, "run-a1"))
                .isInstanceOf(AgentLedgerException.class)
                .satisfies(ex -> assertThat(((AgentLedgerException) ex).code())
                        .isEqualTo(AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND));
        assertThatThrownBy(() -> service.getOwnedContent(USER_B, "run-a1"))
                .isInstanceOf(AgentLedgerException.class);

        // Metrics carry agent_key / model_alias / tenant and NEVER userId!
        assertThat(meterRegistry.find("tianji_context_tokens").summaries()).isNotEmpty();
        meterRegistry.getMeters().forEach(m ->
                assertThat(m.getId().getTags()).extracting(io.micrometer.core.instrument.Tag::getKey)
                        .doesNotContain("userId", "user_id", "owner_id"));

        // Simulate 8 days later -> S3 encrypted content deleted, metadata still readable!
        var cleanup = service.runRetentionCleanup(Instant.now().plus(Duration.ofDays(8)));
        assertThat(cleanup.expiredContentCleared()).isEqualTo(2);
        TurnContextManifestViewVO afterExpiry = service.getOwnedManifest(USER_A, "run-a1");
        assertThat(afterExpiry.contentAvailable()).isFalse();
        assertThatThrownBy(() -> service.getOwnedContent(USER_A, "run-a1"))
                .isInstanceOf(AgentLedgerException.class);
    }

    private TianjiAgentObjectStorageService buildInlineStorage() {
        TianjiIntegratedRuntimeProperties props = new TianjiIntegratedRuntimeProperties();
        props.setStorageMode("INLINE");
        org.springframework.web.client.RestClient restClient = org.springframework.web.client.RestClient.create();
        return new TianjiAgentObjectStorageService(
                null,
                props,
                new YaoguangKnowledgeHttpClient(restClient, null, props, objectMapper),
                new YuhengCapabilitiesHttpClient(restClient, null, props, objectMapper),
                objectMapper);
    }

    private static ToolCallback simpleTool(String name, String output) {
        ToolDefinition def = ToolDefinition.builder()
                .name(name)
                .description("Test tool " + name)
                .inputSchema("{\"type\":\"object\",\"properties\":{}}")
                .build();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return def;
            }

            @Override
            public String call(String toolInput) {
                return output;
            }
        };
    }
}
