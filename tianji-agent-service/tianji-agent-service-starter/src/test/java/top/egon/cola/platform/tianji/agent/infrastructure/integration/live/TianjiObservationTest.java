package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TianjiObservationTest {
    private final ObjectMapper json = new ObjectMapper();
    private final List<JsonNode> events = new ArrayList<>();
    private final TrustedAgentActor actor = new TrustedAgentActor(12L, TrustedAgentActor.SubjectType.USER, "user-1");

    private TianjiObservedRun root() {
        return new TianjiObservationService(json, events::add)
                .begin(actor, "CHAT", "alice", "session", "hello password=do-not-store", null);
    }

    @Test
    public void classifiesWrappedTerminalFailuresAndProtectsEmbeddedCredentials() {
        assertThat(TianjiSiAgentFlowExecutionService.terminalFailure(
                new RuntimeException(new java.util.concurrent.TimeoutException()), false)).isEqualTo("TIMED_OUT");
        assertThat(TianjiSiAgentFlowExecutionService.terminalFailure(
                new IllegalStateException("failed"), true)).isEqualTo("CANCELLED");
        var raw = "print(\\\"password\\\":\\\"do-not-store\\\")\n"
                + "Cookie: a=demo; session=do-not-store\n"
                + "DATABASE_URL=postgresql://user:do-not-store@example.invalid/db\n"
                + "用户名 demo 密码：do-not-store\n";
        assertThat(TianjiObservationContent.mask(raw)).doesNotContain("do-not-store");
    }

    @Test
    public void registersDurableDeliveryChannelAndRejectsOtherDestinations() {
        var handler = new TianjiObservationDeliveryHandler(
                org.mockito.Mockito.mock(top.egon.cola.platform.tianquan.auth.starter.TianquanClientCredentialsClient.class),
                java.net.URI.create("https://example.invalid/api/v1/tianxuan/agent-observations/events"));
        var registry = new top.egon.cola.component.outbox.delivery.DeliveryHandlerRegistry(List.of(handler));
        assertThat(registry.required(TianjiOutboxObservationWriter.CHANNEL)).isSameAs(handler);
        handler.validateDestination(TianjiOutboxObservationWriter.DESTINATION);
        assertThatThrownBy(() -> handler.validateDestination("untrusted")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void retainsOrderAndParentageWhenACommandFailsBeforeTheNextSucceeds() {
        var run = root();
        run.context(3, "test-model", Map.of("agent", "alice"));
        var model = run.model(new Prompt("prepare the file"));
        model.result(new ChatResponse(List.of(new Generation(new AssistantMessage("saved")))));
        model.finish("SUCCEEDED", null);
        run.tool(tool("run_command", "{\"exitCode\":1,\"stderr\":\"bad file\"}")).call("{\"command\":\"first\"}");
        run.tool(tool("run_tests", "{\"exitCode\":0,\"stdout\":\"2 passed\"}")).call("{}");
        var child = run.child("child", "delegated");
        child.finish("COMPLETED", "working", null);
        run.finish("COMPLETED", "done", null);
        run.finish("FAILED", null, "DUPLICATE");
        assertThat(events).hasSize(11);
        assertThat(events.getFirst().path("tenantId").asText()).isEqualTo("12");
        assertThat(events.getFirst().path("content").path("userInput").asText()).contains("hello").doesNotContain("do-not-store");
        assertThat(events.get(5).path("status").asText()).isEqualTo("FAILED");
        assertThat(events.get(5).at("/content/result/stderr").asText()).isEqualTo("bad file");
        assertThat(events.get(7).path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(events.get(8).path("parentRunId").asText()).isEqualTo(run.id().toString());
        assertThat(events.get(9).path("rootRunId").asText()).isEqualTo(run.id().toString());
        assertThat(events.getLast().at("/content/answer").asText()).isEqualTo("done");
        assertThat(events.getLast().path("sequence").asInt()).isEqualTo(9);
        assertThat(events.stream().map(e -> e.path("eventId").asText()).distinct()).hasSize(events.size());
    }

    @Test
    public void redactsNestedCredentialsAndBoundsTheActualEncodedJson() throws Exception {
        var content = new TianjiObservationContent(json);
        var safe = content.bound(Map.of("nested", Map.of("apiKey", "forbidden", "Authorization", "Bearer hidden"),
                "raw", "Bearer fake.value.opaque\nlogin token=forbidden\npassword: 'fake secret'\n"
                        + "https://test.local?q=a&X-Amz-Signature=forbidden\n-----BEGIN PRIVATE KEY-----\nforbidden\n-----END PRIVATE KEY-----",
                "access", "{\"refresh_token\":\"forbidden\"}"));
        assertThat(safe.toString()).doesNotContain("forbidden", "hidden", "fake secret","fake.value.opaque");
        var big = content.bound(Map.of("rows", java.util.Collections.nCopies(400, "一\n".repeat(10000))));
        assertThat(json.writeValueAsString(big).getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(48*1024);
        assertThat(big.path("truncated").asBoolean()).isTrue();
    }

    @Test
    public void cannotPerformSideEffectIfTheLocalIntentWasNotRecorded() {
        var service = new TianjiObservationService(json, e -> {
            if ("SANDBOX".equals(e.path("kind").asText())) throw new IllegalStateException("no durable record");
        });
        var run = service.begin(actor, "CHAT", "alice", "session", "calculate", null);
        var calls = new AtomicInteger();
        ToolCallback callback = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return definition("code_exec"); }
            public String call(String s) { calls.incrementAndGet(); return "ok"; }
        };
        assertThatThrownBy(() -> run.tool(callback).call("{}")).isInstanceOf(IllegalStateException.class);
        assertThat(calls).hasValue(0);
    }

    @Test
    public void sandboxPolicyIsPinnedAndDoesNotEnableChildOrExplicitlyDisabledAgents() throws Exception {
        var props = new TianjiIntegratedRuntimeProperties();
        props.setCodingEnabled(true);
        var implicit = TianjiSandboxPolicyVO.read(json.readTree("{}"));
        assertThat(implicit.workspace(props, "portal-general-assistant", "chat-1", 0)).isTrue();
        assertThat(implicit.workspace(props, "portal-general-assistant", null, 0)).isFalse();
        assertThat(implicit.workspace(props, "other", "chat-1", 0)).isFalse();
        var disabled = TianjiSandboxPolicyVO.read(json.readTree("{\"sandbox\":{\"mode\":\"DISABLED\"}}"));
        assertThat(disabled.scripts(props)).isFalse();
        assertThat(disabled.workspace(props, "portal-general-assistant", "chat-1", 0)).isFalse();
        var workspace = TianjiSandboxPolicyVO.read(json.readTree("{\"sandbox\":{\"mode\":\"WORKSPACE\"}}"));
        assertThat(workspace.workspace(props, "other", "chat-1", 1)).isFalse();
        assertThat(workspace.workspace(props, "other", "chat-1", 0)).isTrue();
        assertThatThrownBy(() -> TianjiSandboxPolicyVO.read(json.readTree("{\"sandbox\":{\"mode\":\"WRONG\"}}")))
                .isInstanceOf(IllegalArgumentException.class);
        props.setSandboxEnabled(false);
        assertThat(workspace.workspace(props, "other", "chat-1", 0)).isFalse();
    }

    private static ToolDefinition definition(String name) {
        return ToolDefinition.builder().name(name).description("test").inputSchema("{\"type\":\"object\"}").build();
    }
    private static ToolCallback tool(String name, String result) {
        return new ToolCallback() {
            public ToolDefinition getToolDefinition() { return definition(name); }
            public String call(String s) { return result; }
        };
    }
}
