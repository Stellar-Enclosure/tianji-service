package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;



import top.egon.cola.platform.tianji.agent.common.live.TianjiRagPolicyVO;
import top.egon.cola.platform.tianji.agent.common.live.TianjiRagExecutionVO;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import top.egon.cola.component.common.core.exception.CommonException;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.YaoguangHitVO;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.YaoguangKnowledgeHttpClient.YaoguangRetrievalResultVO;

import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class TianjiRagPolicyAndToolsTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    public void publicationPolicyValidatesModesAndLimitsAndPreservesLegacyTrigger() throws Exception {
        assertThat(TianjiRagPolicyVO.read(mapper.readTree("{}")).orchestrationMode()).isEqualTo("AGENTIC");
        assertThat(TianjiRagPolicyVO.read(mapper.readTree("{\"ragPolicy\":{}}")).orchestrationMode()).isEqualTo("WORKFLOW");
        assertThatThrownBy(() -> TianjiRagPolicyVO.read(mapper.readTree("{\"ragPolicy\":{\"maxRounds\":0}}")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TianjiRagPolicyVO.legacy().overrides("unbounded", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void searchFailuresRemainFailuresAndNeverGenerateSuccessfulCitationEvents() {
        var client = mock(YaoguangKnowledgeHttpClient.class);
        when(client.retrieveAuthorized(anyLong(), anyString(), anyList(), anyInt(), anyString(),
                nullable(String.class), anyBoolean(), anyBoolean(), anyBoolean()))
                .thenThrow(new CommonException(503, "RAG_RETRIEVAL_FAILED", "Unavailable"));
        var tool = tool(client, 3);
        String output = tool.call("{\"query\":\"approval\"}");
        assertThat(output).contains("RETRIEVAL_FAILED").doesNotContain("NO_EVIDENCE");
        assertThat(tool.traces().getFirst().status()).isEqualTo("RETRIEVAL_FAILED");
        assertThat(tool.citations()).isEmpty();
        assertThat(tool.report().degraded()).isTrue();
    }

    @Test
    public void duplicateQueriesDoNotSpendAnotherRequestAndRoundsHaveAnEnforcedLimit() {
        var client = mock(YaoguangKnowledgeHttpClient.class);
        when(client.retrieveAuthorized(anyLong(), anyString(), anyList(), anyInt(), anyString(),
                nullable(String.class), anyBoolean(), anyBoolean(), anyBoolean()))
                .thenReturn(new YaoguangRetrievalResultVO(List.of(hit()), "HYBRID", 1, 2, 3));
        var turn = TianjiDelegationExecutionContext.createRoot("agent", 2, 6, 65000, Instant.now().plusSeconds(60), () -> false);
        var policy = new TianjiRagPolicyVO("AGENTIC", "HYBRID", 1, 8, 10, 8, 16000, 60, false, true);
        turn.configureRag(policy);
        var tool = new YaoguangRagToolCallback(client, mapper, 1, List.of("kb"), 8).configure(policy, turn);
        tool.call("{\"query\":\"approval\"}");
        tool.call("{\"query\":\"approval\"}");
        turn.acquireModelCall();
        String capped = tool.call("{\"query\":\"another question\"}");
        assertThat(capped).contains("BUDGET_EXHAUSTED");
        verify(client, times(1)).retrieveAuthorized(anyLong(), anyString(), anyList(), anyInt(),
                anyString(), nullable(String.class), anyBoolean(), anyBoolean(), anyBoolean());
        assertThat(tool.citedBy("No supporting citations")).isEmpty();
        assertThat(tool.citedBy("Approval requires finance [chunk-1]")).hasSize(1);
        assertThat(tool.report().rounds()).isEqualTo(1);
    }

    @Test
    public void parentAndChildShareModelAndRetrievalBudgets() {
        var turn = TianjiDelegationExecutionContext.createRoot("root", 2, 6, 65000, Instant.now().plusSeconds(60), () -> false);
        turn.configureRag(new TianjiRagPolicyVO("AGENTIC", "HYBRID", 3, 1, 1, 8, 1024, 60, false, true));
        assertThat(turn.acquireRagCall()).isTrue();
        assertThat(turn.acquireRagCall()).isFalse();
        turn.acquireModelCall();
        assertThatThrownBy(turn::acquireModelCall).hasMessage("AGENT_MODEL_BUDGET_EXHAUSTED");
        assertThat(turn.reserveEvidence(1000)).isTrue();
        assertThat(turn.reserveEvidence(25)).isFalse();
    }

    @Test
    public void httpFailuresAreDistinctFromValidEmptyResponsesAndDelegatedCredentialIsSent() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var credential = new AtomicReference<String>();
        var body = new AtomicReference<>("{\"hits\":[],\"searchMode\":\"HYBRID\"}");
        var status = new java.util.concurrent.atomic.AtomicInteger(200);
        server.createContext("/api/v1/yuheng/admin/workspace/retrieve", exchange -> {
            credential.set(exchange.getRequestHeaders().getFirst("X-Egon-Rag-User-Authorization"));
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = body.get().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var props = new TianjiIntegratedRuntimeProperties();
            props.setYaoguangBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var client = new YaoguangKnowledgeHttpClient(RestClient.create(), null, props, mapper);
            assertThat(client.retrieveAuthorized(1, "q", List.of("kb"), 8, "HYBRID", "test-credential",
                    true, false, true).hits()).isEmpty();
            assertThat(credential.get()).isEqualTo("Bearer test-credential");
            status.set(403);
            assertThatThrownBy(() -> client.retrieve(1, "q", List.of(), 8, "HYBRID"))
                    .isInstanceOfSatisfying(CommonException.class, ex -> assertThat(ex.getStatus()).isEqualTo("RAG_ACCESS_DENIED"));
            status.set(503);
            assertThatThrownBy(() -> client.retrieve(1, "q", List.of(), 8, "HYBRID"))
                    .isInstanceOfSatisfying(CommonException.class, ex -> assertThat(ex.getStatus()).isEqualTo("RAG_RETRIEVAL_FAILED"));
            status.set(200); body.set("{}");
            assertThatThrownBy(() -> client.retrieve(1, "q", List.of(), 8, "HYBRID"))
                    .isInstanceOfSatisfying(CommonException.class, ex -> assertThat(ex.getStatus()).isEqualTo("RAG_INVALID_RESPONSE"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void sourceRevocationBlocksAnswerDeliveryAndValidationChecksExactSourceIdentity() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var invalid = new java.util.concurrent.atomic.AtomicBoolean();
        server.createContext("/api/v1/yuheng/admin/workspace/evidence/validate", exchange -> {
            var request = mapper.readTree(exchange.getRequestBody().readAllBytes());
            var result = mapper.createObjectNode();
            result.set("validSources", invalid.get() ? mapper.createArrayNode() : request.path("sources"));
            result.put("invalidCount", invalid.get() ? 1 : 0);
            byte[] bytes = mapper.writeValueAsBytes(result);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var props = new TianjiIntegratedRuntimeProperties();
            props.setYaoguangBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var client = new YaoguangKnowledgeHttpClient(RestClient.create(), null, props, mapper);
            assertThat(client.validateEvidence(1, List.of(hit()), "user-proof", true)).containsExactly(hit());
            invalid.set(true);
            assertThatThrownBy(() -> client.validateEvidence(1, List.of(hit()), "user-proof", true))
                    .isInstanceOfSatisfying(CommonException.class, ex -> assertThat(ex.getStatus()).isEqualTo("RAG_EVIDENCE_CHANGED"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void productionClientRequiresUserDelegationInsteadOfFallingBackToServiceScope() {
        var tokenClient = mock(top.egon.cola.platform.tianquan.auth.starter.TianquanClientCredentialsClient.class);
        var client = new YaoguangKnowledgeHttpClient(RestClient.create(), tokenClient, new TianjiIntegratedRuntimeProperties(), mapper);
        assertThatThrownBy(() -> client.retrieveAuthorized(1, "query", List.of(), 8, "HYBRID", null, true, false, true))
                .isInstanceOfSatisfying(CommonException.class, ex -> assertThat(ex.getStatus()).isEqualTo("RAG_USER_AUTHORIZATION_REQUIRED"));
        verifyNoInteractions(tokenClient);
    }

    @Test
    public void ragExecutionSummarySurvivesChatStateCompactionAndReload() {
        var actor = top.egon.cola.platform.tianji.agent.common.TrustedAgentActor.verified(1,
                top.egon.cola.platform.tianji.agent.common.TrustedAgentActor.SubjectType.USER,
                "alice", "https://issuer.example.test");
        var repository = new TianjiSiAgentChatRepository(null, mapper);
        var summary = new TianjiRagExecutionVO("AUTO", "AGENTIC", "HYBRID", 2, 2, "COMPLETED", false);
        var message = new TianjiSiAgentChatRepository.ChatMessageVO("msg", "assistant", "answer",
                null, "run", "agent", "Agent", 1L, "model", null, List.of(), List.of(), List.of(),
                null, List.of(), List.of(), null, "COMPLETED", Instant.now(), summary);
        repository.insert(actor, "chat", new TianjiSiAgentChatRepository.ChatStateRecordVO(
                "RAG", "agent", List.of("kb"), List.of(message)), Instant.now());
        assertThat(repository.findById(actor, "chat").orElseThrow().messages().getFirst().ragExecution()).isEqualTo(summary);
    }

    @Test
    public void finalDeliveryRenumbersSparseCitationsByFirstUseAndRejectsUnknownSources() {
        var a = hit().withCitationIndex(3);
        var b = new YaoguangHitVO("kb", "Finance", "TENANT_PRIVATE", "chunk-2", "doc-2", "Limits",
                "limits.md", "Finance", "Approved limits", .8, .8, .2, "rev-2", "def").withCitationIndex(6);
        var normalized = TianjiSiAgentFlowExecutionService.normalizeRagCitations("Limits [6], then approval [3].", List.of(a, b));
        assertThat(normalized.answer()).isEqualTo("Limits [1], then approval [2].");
        assertThat(normalized.citations()).extracting(YaoguangHitVO::chunkId).containsExactly("chunk-2", "chunk-1");
        assertThat(normalized.citations()).extracting(YaoguangHitVO::citationIndex).containsExactly(1, 2);
        assertThatThrownBy(() -> TianjiSiAgentFlowExecutionService.normalizeRagCitations("Unknown [7]", List.of(a,b)))
                .isInstanceOfSatisfying(CommonException.class, ex -> assertThat(ex.getStatus()).isEqualTo("RAG_CITATION_INVALID"));
        assertThat(TianjiSiAgentFlowExecutionService.normalizeRagCitations("Source chunk-1", List.of(a)).answer())
                .isEqualTo("Source chunk-1");
    }

    @Test
    public void nonRagTurnsKeepTheirExistingModelBehaviorUntilARagPolicyIsConfigured() {
        var turn = TianjiDelegationExecutionContext.createRoot("plain-agent", 2, 6, 65000,
                Instant.now().plusSeconds(60), () -> false);
        for (int call = 0; call < 100; call++) turn.acquireModelCall();
        assertThat(turn.delegatedRagReport("AGENTIC", "HYBRID")).isNull();
        assertThat(turn.ragToolCalls()).isZero();
    }

    @Test
    public void aDegradedEmptyRetrievalIsNotReportedAsSuccessfulEvidenceAbsence() {
        var client = mock(YaoguangKnowledgeHttpClient.class);
        when(client.retrieveAuthorized(anyLong(), anyString(), anyList(), anyInt(), anyString(),
                nullable(String.class), anyBoolean(), anyBoolean(), anyBoolean()))
                .thenReturn(new YaoguangRetrievalResultVO(List.of(), "HYBRID", 1, 2, 3, true, List.of("VECTOR")));
        var tool = tool(client, 3);
        assertThat(tool.call("{\"query\":\"approval\"}")).contains("RETRIEVAL_FAILED", "VECTOR", "\"degraded\":true");
        assertThat(tool.report().stopReason()).isEqualTo("RETRIEVAL_FAILED");
        assertThat(tool.report().degraded()).isTrue();
    }

    private YaoguangRagToolCallback tool(YaoguangKnowledgeHttpClient client, int rounds) {
        var turn = TianjiDelegationExecutionContext.createRoot("agent", 2, 6, 65000, Instant.now().plusSeconds(60), () -> false);
        var policy = new TianjiRagPolicyVO("AGENTIC", "HYBRID", rounds, 8, 10, 8, 16000, 60, false, true);
        turn.configureRag(policy);
        return new YaoguangRagToolCallback(client, mapper, 1, List.of("kb"), 8).configure(policy, turn);
    }

    private YaoguangHitVO hit() {
        return new YaoguangHitVO("kb", "Finance", "TENANT_PRIVATE", "chunk-1", "doc", "Approval",
                "approval.md", "Finance", "Finance approves requests.", .8, .8, .2, "rev-1", "abc");
    }
}
