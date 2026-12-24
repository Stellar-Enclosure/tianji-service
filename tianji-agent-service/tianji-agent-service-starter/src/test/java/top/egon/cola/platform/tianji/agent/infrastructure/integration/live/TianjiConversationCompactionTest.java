package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;


import top.egon.cola.platform.tianji.agent.common.live.TianjiContextPolicyVO;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.web.client.RestClient;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.ChatMessageVO;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.ChatSessionDetailVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiSiAgentChatRepository.ChatStateRecordVO;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.RollingSummaryStateVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiTurnContextAssembler.AssembledTurnContextVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiTurnContextAssembler.AssemblyInputVO;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

public class TianjiConversationCompactionTest {

    private static final TrustedAgentActor USER_A = TrustedAgentActor.verified(
            100L, TrustedAgentActor.SubjectType.USER, "alice", "https://tianquan.stellar.internal/tenants/100");
    private static final TrustedAgentActor USER_B = TrustedAgentActor.verified(
            100L, TrustedAgentActor.SubjectType.USER, "bob", "https://tianquan.stellar.internal/tenants/100");

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    public void compactsMultiTurnHistoryPreservingEarlyConstraintsIsolatesUsersAndHandlesConcurrentTurnAppend() {
        TianjiSiAgentChatRepository chatRepo = new TianjiSiAgentChatRepository(null, objectMapper);
        TianjiTurnContextAssembler assembler = new TianjiTurnContextAssembler(objectMapper);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        TianjiContextObservabilityMetrics metrics = new TianjiContextObservabilityMetrics(meterRegistry, null);
        TianjiIntegratedRuntimeProperties props = new TianjiIntegratedRuntimeProperties();
        props.setDefaultModel("gemini-3-8-flash");
        props.setAllowedModels(List.of("gemini-3-8-flash"));

        AtomicInteger compactorCalls = new AtomicInteger();
        ChatModel stubCompactorModel = (Prompt prompt) -> {
            int n = compactorCalls.incrementAndGet();
            String combined = prompt.getInstructions().stream()
                    .map(m -> m.getText() == null ? "" : m.getText())
                    .reduce("", (a, b) -> a + "\n" + b);
            assertThat(combined).doesNotContain("MyRawSecret777");
            return new ChatResponse(List.of(new Generation(new AssistantMessage(
                    "## Goal & Constraints\n- Strict rule from Turn 1: MUST format incident tags as [INC-P1].\n"
                            + "## Key Facts & Tool Outcomes\n- Compaction pass #" + n + " with redacted=[REDACTED].\n"
                            + "## Decisions & Open Items\n- Continue triage."))));
        };

        TianshuSiCatalogHttpClient offlineTianshu = new TianshuSiCatalogHttpClient(
                RestClient.create(), null, props, objectMapper);
        TianjiConversationCompactionService compactor = new TianjiConversationCompactionService(
                offlineTianshu, stubCompactorModel, assembler, chatRepo, props, metrics);

        try {
            // Seed 14 complete turns for User A (Turn 1 includes an early constraint + secret canary)
            List<ChatMessageVO> messages = new ArrayList<>();
            for (int t = 1; t <= 14; t++) {
                String userText = t == 1
                        ? "Constraint: always prefix tags with [INC-P1]. Debug password=MyRawSecret777"
                        : "Turn " + t + " diagnostic follow-up question";
                messages.add(new ChatMessageVO("u-" + t, "user", userText, "c-" + t, null,
                        "ops-incident-triage-agent", null, null, null, List.of(), List.of(), null, "COMPLETED", Instant.now()));
                messages.add(new ChatMessageVO("a-" + t, "assistant", "Turn " + t + " verified finding.", "c-" + t, "run-" + t,
                        "ops-incident-triage-agent", "Ops", 1L, "gemini-3-8-flash", List.of(), List.of(), null, "COMPLETED", Instant.now()));
            }
            chatRepo.insert(USER_A, "chat-a1", new ChatStateRecordVO(
                    "Ops Session", "ops-incident-triage-agent", List.of(), messages), Instant.now());

            // Also insert an independent chat for User B with identical chatId to verify strict OwnerKey isolation
            chatRepo.insert(USER_B, "chat-a1", new ChatStateRecordVO(
                    "Bob Session", "ops-incident-triage-agent", List.of(), List.of()), Instant.now());

            TianjiContextPolicyVO policy = new TianjiContextPolicyVO(
                    128_000,
                    3,
                    new TianjiContextPolicyVO.CompactionPolicyVO(true, 0.6d, 12, 600),
                    4_096,
                    true);

            var uncompacted = assembler.extractCompleteTurns(messages, null, "ops_incident_triage_agent");
            assertThat(compactor.shouldCompactAsync(policy, uncompacted)).isTrue();

            RollingSummaryStateVO rev1 = compactor.compactSessionNow(
                    USER_A, "chat-a1", "ops-incident-triage-agent", policy, "async").orElseThrow();
            assertThat(rev1.summaryRevision()).isEqualTo(1L);
            // 14 turns - keepRecent(3) = compacted through u-11!
            assertThat(rev1.summarizedThroughTurnId()).isEqualTo("u-11");
            assertThat(rev1.summary()).contains("[INC-P1]").doesNotContain("MyRawSecret777");

            // User B's session with the same chatId must remain completely untouched (null rollingSummary)!
            ChatSessionDetailVO bobSession = chatRepo.findById(USER_B, "chat-a1").orElseThrow();
            assertThat(bobSession.rollingSummary()).isNull();

            // Simulate concurrent Turn 15 appended while another summary merge runs -> messages must NOT be lost!
            ChatSessionDetailVO latestA = chatRepo.findById(USER_A, "chat-a1").orElseThrow();
            List<ChatMessageVO> withTurn15 = new ArrayList<>(latestA.messages());
            withTurn15.add(new ChatMessageVO("u-15", "user", "Turn 15 question", "c-15", null,
                    "ops-incident-triage-agent", null, null, null, List.of(), List.of(), null, "COMPLETED", Instant.now()));
            withTurn15.add(new ChatMessageVO("a-15", "assistant", "Turn 15 answer", "c-15", "run-15",
                    "ops-incident-triage-agent", "Ops", 1L, "gemini-3-8-flash", List.of(), List.of(), null, "COMPLETED", Instant.now()));
            chatRepo.updateState(USER_A, "chat-a1", new ChatStateRecordVO(
                    latestA.title(), latestA.agentKey(), latestA.kbIds(), withTurn15, latestA.rollingSummary()), Instant.now());

            // Assemble Turn 16 using persisted rollingSummary -> Z1 has summary rev 1, Z4 has ONLY turns 12, 13, 14, 15 (4 turns)!
            ChatSessionDetailVO beforeTurn16 = chatRepo.findById(USER_A, "chat-a1").orElseThrow();
            assertThat(beforeTurn16.messages()).hasSize(30);
            AssembledTurnContextVO assembled16 = assembler.assemble(new AssemblyInputVO(
                    "u-16",
                    "ops-incident-triage-agent",
                    1L,
                    "d".repeat(64),
                    "ops_incident_triage_agent",
                    "gemini-3-8-flash",
                    1_024,
                    4_000,
                    policy,
                    "You are Ops Agent.",
                    List.of(),
                    List.of(),
                    List.of(),
                    TianjiConversationCompactionService.toSlot(beforeTurn16.rollingSummary()),
                    List.of(),
                    List.of(),
                    beforeTurn16.messages(),
                    List.of(),
                    "Summarize current incident state.",
                    null,
                    List.of()));
            assertThat(assembled16.zones().get("Z1").tokens()).isGreaterThan(0);
            assertThat(assembled16.zones().get("Z4").itemCount()).isEqualTo(4);
            assertThat(assembled16.finalSystemInstruction()).contains("[INC-P1]");

            assertThat(meterRegistry.find("tianji_context_compaction_total")
                    .tag("mode", "async").counter()).isNotNull();
        } finally {
            compactor.destroy();
        }
    }

    @Test
    public void syncFallbackCompactionPreventsBudgetExceededWhenHistoryExceedsTightWindow() {
        TianjiSiAgentChatRepository chatRepo = new TianjiSiAgentChatRepository(null, objectMapper);
        TianjiTurnContextAssembler assembler = new TianjiTurnContextAssembler(objectMapper);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        TianjiContextObservabilityMetrics metrics = new TianjiContextObservabilityMetrics(meterRegistry, null);
        TianjiIntegratedRuntimeProperties props = new TianjiIntegratedRuntimeProperties();
        props.setDefaultModel("gemini-3-8-flash");
        props.setAllowedModels(List.of("gemini-3-8-flash"));

        ChatModel stubCompactorModel = (Prompt prompt) -> new ChatResponse(List.of(
                new Generation(new AssistantMessage("## Goal & Constraints\n- Compacted 3 large turns cleanly."))));

        TianshuSiCatalogHttpClient offlineTianshu = new TianshuSiCatalogHttpClient(
                RestClient.create(), null, props, objectMapper);
        TianjiConversationCompactionService compactor = new TianjiConversationCompactionService(
                offlineTianshu, stubCompactorModel, assembler, chatRepo, props, metrics);

        try {
            // 4 large complete turns with minKeepTurns=4 -> Z4 trimming alone cannot drop below 4 turns,
            // so without sync compaction fallback this 4096-window turn would throw TIANJI_BUDGET_EXCEEDED!
            List<ChatMessageVO> largeHistory = new ArrayList<>();
            for (int t = 1; t <= 4; t++) {
                largeHistory.add(new ChatMessageVO("u-" + t, "user", "Detailed log line ".repeat(140), "c-" + t, null,
                        "ops-agent", null, null, null, List.of(), List.of(), null, "COMPLETED", Instant.now()));
                largeHistory.add(new ChatMessageVO("a-" + t, "assistant", "Detailed diagnosis ".repeat(140), "c-" + t, "run-" + t,
                        "ops-agent", "Ops", 1L, "gemini-3-8-flash", List.of(), List.of(), null, "COMPLETED", Instant.now()));
            }
            chatRepo.insert(USER_A, "chat-tight", new ChatStateRecordVO(
                    "Tight Window", "ops-agent", List.of(), largeHistory), Instant.now());

            TianjiContextPolicyVO tightPolicy = new TianjiContextPolicyVO(
                    4_096,
                    4,
                    new TianjiContextPolicyVO.CompactionPolicyVO(true, 0.6d, 12, 300),
                    4_096,
                    true);

            AssembledTurnContextVO assembled = assembler.assembleWithSyncCompactionFallback(
                    new AssemblyInputVO(
                            "u-5",
                            "ops-agent",
                            1L,
                            "e".repeat(64),
                            "ops_agent",
                            "gemini-3-8-flash",
                            1_024,
                            2_000,
                            tightPolicy,
                            "You are Ops Agent.",
                            List.of(),
                            List.of(),
                            List.of(),
                            null,
                            List.of(),
                            List.of(),
                            largeHistory,
                            List.of(),
                            "Final question after large history.",
                            null,
                            List.of()),
                    compactor.buildSyncFallback(USER_A, "chat-tight", "ops-agent", tightPolicy));

            assertThat(assembled.syncCompactionTriggered()).isTrue();
            assertThat(assembled.activeSummary()).isNotNull();
            assertThat(assembled.activeSummary().summaryRevision()).isEqualTo(1L);
            assertThat(assembled.zones().get("Z1").tokens()).isGreaterThan(0);

            // Persisted into User A's chat session as well!
            ChatSessionDetailVO updated = chatRepo.findById(USER_A, "chat-tight").orElseThrow();
            assertThat(updated.rollingSummary()).isNotNull();
            assertThat(updated.rollingSummary().summaryRevision()).isEqualTo(1L);
            assertThat(meterRegistry.find("tianji_context_compaction_total")
                    .tag("mode", "sync").counter().count()).isEqualTo(1.0d);
        } finally {
            compactor.destroy();
        }
    }
}
