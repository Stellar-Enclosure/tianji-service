package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;


import top.egon.cola.platform.tianji.agent.common.live.TianjiContextPolicyVO;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiTurnContextAssembler.HistoryTurnVO;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class TianjiCompactionCircuitBreakerTest {

    @Test
    public void autoCompactCircuitBreakerTripsAtThreeConsecutiveFailuresAndEmitsObservationEvent() {
        TianshuSiCatalogHttpClient tianshu = mock(TianshuSiCatalogHttpClient.class);
        when(tianshu.resolvePromptSnippet(anyLong(), anyString())).thenReturn(Optional.empty());
        TianjiSiAgentChatRepository repo = mock(TianjiSiAgentChatRepository.class);

        AtomicInteger modelCalls = new AtomicInteger();
        ChatModel failingModel = mock(ChatModel.class);
        when(failingModel.call(any(Prompt.class))).thenAnswer(inv -> {
            modelCalls.incrementAndGet();
            throw new RuntimeException("upstream timeout");
        });

        TianjiIntegratedRuntimeProperties props = new TianjiIntegratedRuntimeProperties();
        props.getSecurity().setCompactionMaxConsecutiveFailures(3);
        props.getSecurity().setCompactionBreakerCooldown(Duration.ofMinutes(10));

        TianjiConversationCompactionService service = new TianjiConversationCompactionService(
                tianshu,
                failingModel,
                new TianjiTurnContextAssembler(new ObjectMapper()),
                repo,
                props,
                TianjiContextObservabilityMetrics.noop());

        List<ObjectNode> emitted = new ArrayList<>();
        TianjiObservationService obsService = new TianjiObservationService(new ObjectMapper(), emitted::add);
        TrustedAgentActor actor = new TrustedAgentActor(
                1L, TrustedAgentActor.SubjectType.USER, "1001", "a".repeat(64));
        TianjiObservedRun run = obsService.begin(actor, "CHAT", "assistant", "chat-1", "hi", "msg-1");

        TianjiContextPolicyVO policy = TianjiContextPolicyVO.defaults();
        var fallback = service.buildSyncFallback(actor, "chat-1", "assistant", policy, run);
        List<HistoryTurnVO> turns = List.of(new HistoryTurnVO("turn-1", "u", "a", List.of(), List.of(), 10, "turn-1"));

        // 3 consecutive failures trip the circuit breaker
        assertThat(fallback.compactSynchronously(null, turns)).isNull();
        assertThat(fallback.compactSynchronously(null, turns)).isNull();
        assertThat(fallback.compactSynchronously(null, turns)).isNull();
        assertThat(modelCalls.get()).isEqualTo(3);
        assertThat(service.consecutiveCompactionFailures(actor, "chat-1")).isEqualTo(3);

        // 4th and 5th calls are short-circuited without hitting ChatModel
        assertThat(fallback.compactSynchronously(null, turns)).isNull();
        assertThat(fallback.compactSynchronously(null, turns)).isNull();
        assertThat(modelCalls.get()).isEqualTo(3);
        assertThat(service.totalAvoidedCompactionCalls()).isEqualTo(2);

        List<ObjectNode> cbEvents = emitted.stream()
                .filter(e -> "CIRCUIT_BREAKER".equals(e.path("kind").asText()))
                .toList();
        assertThat(cbEvents).hasSize(3); // 1 on trip + 2 on short-circuit
        assertThat(cbEvents.getFirst().path("errorCode").asText()).isEqualTo("COMPACTION_CIRCUIT_OPEN");
        service.destroy();
    }
}
