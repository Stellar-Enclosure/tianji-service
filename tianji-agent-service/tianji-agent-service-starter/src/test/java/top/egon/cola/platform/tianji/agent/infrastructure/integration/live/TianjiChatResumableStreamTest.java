package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;


import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import top.egon.cola.platform.tianji.agent.common.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO.TianjiAgentStreamObserver;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.ChatSessionDetailVO;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.CreateChatCommand;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.SendChatMessageCommand;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiSiAgentFlowExecutionService.InteractiveSiAgentCommand;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiSiAgentFlowExecutionService.SiAgentInteractiveExecutionResultVO;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.TokenUsageVO;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies decoupled Virtual Thread producer execution, WAL Stream {@code id: <millis>-<seq>}
 * emission, mid-stream network-drop catch-up via {@code Last-Event-ID}, in-flight {@code clientMessageId}
 * deduplication (preventing double LLM billing), {@code activeRun} page-refresh discovery,
 * cross-user {@code OwnerKey} 404 isolation, and post-TTL PostgreSQL fallback.
 */
public class TianjiChatResumableStreamTest {

    private static final String ISSUER = "https://tianquan.stellar.internal/tenants/1";
    private static final TrustedAgentActor USER_A =
            TrustedAgentActor.verified(1L, TrustedAgentActor.SubjectType.USER, "user-a", ISSUER);
    private static final TrustedAgentActor USER_B =
            TrustedAgentActor.verified(1L, TrustedAgentActor.SubjectType.USER, "user-b", ISSUER);

    @Test
    public void midStreamDisconnectContinuesProducerInBackgroundAndResumesExactMissedTokensViaLastEventId() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        TianjiIntegratedRuntimeProperties props = new TianjiIntegratedRuntimeProperties();
        props.getStreamWal().setRedisEnabled(false);
        props.getStreamWal().setDeltaBatchChars(1); // flush every chunk deterministically in test
        props.getStreamWal().setDeltaBatchWindowMs(0L);

        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        TianjiContextObservabilityMetrics metrics = new TianjiContextObservabilityMetrics(meterRegistry, null);
        TianjiChatStreamWalService walService = new TianjiChatStreamWalService(props, metrics);
        TianjiSiAgentChatRepository chatRepo = new TianjiSiAgentChatRepository(null, mapper);

        AtomicInteger modelInvocations = new AtomicInteger(0);
        CountDownLatch clientDroppedLatch = new CountDownLatch(1);
        CountDownLatch producerFinishedLatch = new CountDownLatch(1);
        List<String> tokenChunks = List.of("第一段：", "容器就绪探针", "用于摘除", "未就绪流量", "，保障零停机发布。");

        TianjiSiAgentFlowExecutionService execService = mock(TianjiSiAgentFlowExecutionService.class);
        when(execService.executeInteractive(any(), any(InteractiveSiAgentCommand.class), any()))
                .thenAnswer(inv -> {
                    int callNo = modelInvocations.incrementAndGet();
                    TianjiAgentStreamObserver obs = inv.getArgument(2);
                    String runId = "run-elevator-" + callNo;
                    obs.onRunStarted(runId, null, "portal-general-assistant", "门户通用智能助手", 1L, 0);
                    obs.onDelta(tokenChunks.get(0));
                    obs.onDelta(tokenChunks.get(1));
                    // Wait for simulated elevator network drop after first 2 delta chunks
                    assertThat(clientDroppedLatch.await(5, TimeUnit.SECONDS)).isTrue();
                    // Check activeRun visibility during mid-flight generation (simulates F5 refresh)
                    obs.onDelta(tokenChunks.get(2));
                    obs.onDelta(tokenChunks.get(3));
                    obs.onDelta(tokenChunks.get(4));
                    String full = String.join("", tokenChunks);
                    producerFinishedLatch.countDown();
                    return new SiAgentInteractiveExecutionResultVO(
                            runId, null, 0, "COMPLETED",
                            "portal-general-assistant", "门户通用智能助手", 1L, "sha",
                            "gemini-3-8-flash", "agent-flow-starter", full,
                            List.of(), List.of(), List.of(), null, List.of(), List.of(),
                            new TokenUsageVO(100, 50, 150), 120L, null, List.of());
                });

        TianjiSiAgentChatService chatService = new TianjiSiAgentChatService(chatRepo, execService, props, mapper)
                .withStreamWalService(walService, metrics);
        ChatSessionDetailVO chat = chatService.createChat(USER_A, new CreateChatCommand("断网续推测试", "portal-general-assistant", List.of()));

        // 1. Simulate client disconnecting right after receiving run_started + first 2 delta frames (3 SSE blocks total)
        ByteArrayOutputStream firstConnBuffer = new ByteArrayOutputStream();
        AtomicInteger framesReceivedBeforeDrop = new AtomicInteger(0);
        OutputStream droppingStream = new OutputStream() {
            @Override
            public void write(int b) {
                firstConnBuffer.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                firstConnBuffer.write(b, off, len);
                String text = new String(b, off, len, StandardCharsets.UTF_8);
                if (text.endsWith("\n\n") && framesReceivedBeforeDrop.incrementAndGet() >= 3) {
                    // Check activeRun is exposed on getChat while producer is still running!
                    ChatSessionDetailVO midFlightDetail = chatService.getChat(USER_A, chat.chatId());
                    assertThat(midFlightDetail.activeRun()).isNotNull();
                    assertThat(midFlightDetail.activeRun().runId()).isEqualTo("run-elevator-1");
                    assertThat(midFlightDetail.activeRun().status()).isEqualTo("RUNNING");
                    clientDroppedLatch.countDown();
                    throw new IOException("Simulated elevator 2s TCP reset");
                }
            }
        };

        chatService.streamMessage(
                USER_A,
                chat.chatId(),
                new SendChatMessageCommand("cm-elevator-1", "解释就绪探针", "portal-general-assistant", List.of(), false),
                null,
                null,
                droppingStream);

        List<ParsedSseFrame> firstFrames = parseSse(firstConnBuffer.toString(StandardCharsets.UTF_8));
        assertThat(firstFrames).hasSize(3);
        assertThat(firstFrames.get(0).event()).isEqualTo("run_started");
        assertThat(firstFrames.get(0).id()).matches("\\d+-\\d+");
        assertThat(extractDeltaText(firstFrames)).isEqualTo("第一段：容器就绪探针");
        String lastSeenId = firstFrames.get(2).id();

        // Wait for background Virtual Thread producer to finish writing remaining tokens + run_finished to WAL & PG
        assertThat(producerFinishedLatch.await(5, TimeUnit.SECONDS)).isTrue();
        waitUntilTurnPersisted(chatService, chat.chatId());

        // 2. Cross-user isolation: User B attempting to resume User A's stream gets 404!
        assertThatThrownBy(() -> chatService.resumeRunStream(
                USER_B, chat.chatId(), "run-elevator-1", lastSeenId, null, new ByteArrayOutputStream()))
                .isInstanceOf(AgentLedgerException.class)
                .extracting(e -> ((AgentLedgerException) e).code())
                .isEqualTo(AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND);

        // 3. User A reconnects with Last-Event-ID -> receives ONLY missed delta chunks 3..5 + run_finished!
        ByteArrayOutputStream resumedBuffer = new ByteArrayOutputStream();
        chatService.resumeRunStream(USER_A, chat.chatId(), "run-elevator-1", lastSeenId, null, resumedBuffer);
        List<ParsedSseFrame> resumedFrames = parseSse(resumedBuffer.toString(StandardCharsets.UTF_8));

        assertThat(resumedFrames).noneMatch(f -> "run_started".equals(f.event()));
        assertThat(extractDeltaText(resumedFrames)).isEqualTo("用于摘除未就绪流量，保障零停机发布。");
        assertThat(resumedFrames.getLast().event()).isEqualTo("run_finished");

        // Concatenated text before drop + after resume equals exact full answer with ZERO duplication and ZERO loss,
        // and the LLM was invoked ONLY ONCE!
        String combined = extractDeltaText(firstFrames) + extractDeltaText(resumedFrames);
        assertThat(combined).isEqualTo(String.join("", tokenChunks));
        assertThat(modelInvocations.get()).isEqualTo(1);
        assertThat(meterRegistry.counter("tianji_sse_resume_total", "tenant", "1", "outcome", "wal_hit").count())
                .isEqualTo(1.0d);

        // 4. Simulate 15-minute Redis WAL TTL expiry -> seamless fallback to PostgreSQL without duplicating deltas!
        walService.evictWalForTest(chat.chatId(), "run-elevator-1");
        ByteArrayOutputStream pgFallbackBuffer = new ByteArrayOutputStream();
        chatService.resumeRunStream(USER_A, chat.chatId(), "run-elevator-1", lastSeenId, null, pgFallbackBuffer);
        List<ParsedSseFrame> fallbackFrames = parseSse(pgFallbackBuffer.toString(StandardCharsets.UTF_8));
        assertThat(fallbackFrames).hasSize(1);
        assertThat(fallbackFrames.getFirst().event()).isEqualTo("run_finished");
        JsonNode finishedJson = mapper.readTree(fallbackFrames.getFirst().data());
        assertThat(finishedJson.at("/message/content").asText()).isEqualTo(String.join("", tokenChunks));
        assertThat(meterRegistry.counter("tianji_sse_resume_total", "tenant", "1", "outcome", "pg_fallback").count())
                .isEqualTo(1.0d);
    }

    @Test
    public void duplicateInFlightClientMessageIdAttachesToExistingWalWithoutInvokingModelTwice() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        TianjiIntegratedRuntimeProperties props = new TianjiIntegratedRuntimeProperties();
        props.getStreamWal().setRedisEnabled(false);
        TianjiChatStreamWalService walService = new TianjiChatStreamWalService(props, null);
        TianjiSiAgentChatRepository chatRepo = new TianjiSiAgentChatRepository(null, mapper);

        AtomicInteger modelInvocations = new AtomicInteger(0);
        CountDownLatch inFlightGate = new CountDownLatch(1);
        CountDownLatch startedLatch = new CountDownLatch(1);

        TianjiSiAgentFlowExecutionService execService = mock(TianjiSiAgentFlowExecutionService.class);
        when(execService.executeInteractive(any(), any(InteractiveSiAgentCommand.class), any()))
                .thenAnswer(inv -> {
                    modelInvocations.incrementAndGet();
                    TianjiAgentStreamObserver obs = inv.getArgument(2);
                    obs.onRunStarted("run-dedup-1", null, "portal-general-assistant", "门户通用智能助手", 1L, 0);
                    obs.onDelta("幂等共享流响应");
                    startedLatch.countDown();
                    assertThat(inFlightGate.await(5, TimeUnit.SECONDS)).isTrue();
                    return new SiAgentInteractiveExecutionResultVO(
                            "run-dedup-1", null, 0, "COMPLETED",
                            "portal-general-assistant", "门户通用智能助手", 1L, "sha",
                            "gemini-3-8-flash", "agent-flow-starter", "幂等共享流响应",
                            List.of(), List.of(), List.of(), null, List.of(), List.of(),
                            new TokenUsageVO(40, 20, 60), 50L, null, List.of());
                });

        TianjiSiAgentChatService chatService = new TianjiSiAgentChatService(chatRepo, execService, props, mapper)
                .withStreamWalService(walService, null);
        ChatSessionDetailVO chat = chatService.createChat(USER_A, new CreateChatCommand("幂等防重测试", "portal-general-assistant", List.of()));
        SendChatMessageCommand sameCmd = new SendChatMessageCommand("cm-same-1", "测试并发同ID", "portal-general-assistant", List.of(), false);

        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        Thread t1 = Thread.ofVirtual().start(() -> {
            try {
                chatService.streamMessage(USER_A, chat.chatId(), sameCmd, out1);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        assertThat(startedLatch.await(5, TimeUnit.SECONDS)).isTrue();

        // Second concurrent request with the SAME clientMessageId while first is still in-flight!
        Thread t2 = Thread.ofVirtual().start(() -> {
            try {
                chatService.streamMessage(USER_A, chat.chatId(), sameCmd, out2);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Thread.sleep(80);
        inFlightGate.countDown();
        t1.join(5_000);
        t2.join(5_000);

        assertThat(modelInvocations.get()).isEqualTo(1);
        assertThat(extractDeltaText(parseSse(out1.toString(StandardCharsets.UTF_8)))).isEqualTo("幂等共享流响应");
        assertThat(extractDeltaText(parseSse(out2.toString(StandardCharsets.UTF_8)))).isEqualTo("幂等共享流响应");
    }

    private static void waitUntilTurnPersisted(TianjiSiAgentChatService service, String chatId) throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            ChatSessionDetailVO detail = service.getChat(USER_A, chatId);
            if (detail.activeRun() == null && detail.messages().size() >= 2) {
                return;
            }
            Thread.sleep(30);
        }
    }

    private static String extractDeltaText(List<ParsedSseFrame> frames) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        StringBuilder sb = new StringBuilder();
        for (ParsedSseFrame frame : frames) {
            if ("delta".equals(frame.event())) {
                sb.append(mapper.readTree(frame.data()).path("content").asText(""));
            }
        }
        return sb.toString();
    }

    private static List<ParsedSseFrame> parseSse(String raw) {
        List<ParsedSseFrame> list = new ArrayList<>();
        for (String block : raw.split("\\r?\\n\\r?\\n")) {
            if (block.isBlank()) {
                continue;
            }
            String id = null;
            String event = "message";
            StringBuilder data = new StringBuilder();
            for (String line : block.split("\\r?\\n")) {
                if (line.startsWith("id:")) {
                    id = line.substring(3).trim();
                } else if (line.startsWith("event:")) {
                    event = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    if (!data.isEmpty()) {
                        data.append('\n');
                    }
                    data.append(line.substring(5).trim());
                }
            }
            if (!data.isEmpty()) {
                list.add(new ParsedSseFrame(id, event, data.toString()));
            }
        }
        return list;
    }

    private record ParsedSseFrame(String id, String event, String data) {
    }
}
