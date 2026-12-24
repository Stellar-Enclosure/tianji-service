package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import top.egon.cola.component.agentflow.runtime.AgentFlowFactory;
import top.egon.cola.component.agentflow.runtime.SpringAiModelAdapterFactory;
import top.egon.cola.component.llmclient.adapter.YuhengSpringAiChatModel;
import top.egon.cola.component.llmclient.properties.YuhengLlmClientProperties;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.ExecuteSiAgentCommand;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TianjiSiAgentFlowExecutionServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer server;
    private int port;
    private final AtomicInteger chatCalls = new AtomicInteger();
    private final AtomicReference<String> lastChatRequest = new AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicBoolean directAnswer = new java.util.concurrent.atomic.AtomicBoolean();
    private final AtomicInteger retrievalCalls = new AtomicInteger();
    private final AtomicInteger modelBudget = new AtomicInteger();
    private final AtomicInteger retrievalDelayMs = new AtomicInteger();

    @BeforeEach
    public void startMockCluster() throws Exception {
        TianjiRagTestFixtures.authorizeRequest();
        chatCalls.set(0); directAnswer.set(false); retrievalCalls.set(0); modelBudget.set(0); retrievalDelayMs.set(0);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();

        // Tianshu SI catalog mock
        server.createContext("/api/v1/tianshu/si/resources", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getQuery() == null ? "" : exchange.getRequestURI().getQuery();
            String body;
            if (path.endsWith("/101/versions/1")) {
                body = """
                        {"code":0,"data":{"id":1001,"resourceId":101,"versionNo":1,"kind":"AGENT","envCode":"test",
                        "digestSha256":"1111111111111111111111111111111111111111111111111111111111111111",
                        "specJson":"{\\"modelKey\\":\\"gpt-6-luna\\",\\"systemInstruction\\":\\"You are Stellar RAG Assistant.\\",\\"promptKeys\\":[\\"rag-prompt\\"],\\"skillKeys\\":[\\"triage-skill\\"],\\"capabilities\\":[\\"RAG\\"],\\"runtime\\":{\\"maxSteps\\":4,\\"timeoutSeconds\\":30,\\"temperature\\":0.1,\\"maxTokens\\":512}}"}}
                        """;
            } else if (path.endsWith("/102/versions/1")) {
                body = """
                        {"code":0,"data":{"id":1002,"resourceId":102,"versionNo":1,"kind":"AGENT","envCode":"test",
                        "digestSha256":"2222222222222222222222222222222222222222222222222222222222222222",
                        "specJson":"{\\"modelKey\\":\\"gpt-4o\\",\\"systemInstruction\\":\\"Blocked model agent.\\"}"}}
                        """;
            } else if (query.contains("kind=PROMPT")) {
                body = """
                        {"code":0,"records":[{"id":201,"resourceKey":"rag-prompt","currentVersionNo":1,"specJson":"{\\"promptText\\":\\"Always cite chunkId from Yaoguang.\\"}"}]}
                        """;
            } else if (query.contains("kind=SKILL")) {
                body = """
                        {"code":0,"records":[{"id":301,"resourceKey":"triage-skill","currentVersionNo":1,"specJson":"{\\"instruction\\":\\"Provide actionable remediation steps.\\"}"}]}
                        """;
            } else {
                body = """
                        {"code":0,"records":[
                          {"id":101,"resourceKey":"enterprise-knowledge-assistant","displayName":"星垣企业知识助手","description":"知识库检索助手","envCode":"test","currentVersionNo":1,
                           "contentSha256":"1111111111111111111111111111111111111111111111111111111111111111",
                           "specJson":"{\\"modelKey\\":\\"gpt-6-luna\\",\\"capabilities\\":[\\"RAG\\"]}"},
                          {"id":102,"resourceKey":"disallowed-model-agent","displayName":"未授权模型","description":"blocked","envCode":"test","currentVersionNo":1,
                           "contentSha256":"2222222222222222222222222222222222222222222222222222222222222222",
                           "specJson":"{\\"modelKey\\":\\"gpt-4o\\"}"}
                        ]}
                        """;
            }
            if (modelBudget.get() > 0 && path.endsWith("/101/versions/1")) {
                var response = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(body);
                var spec = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(response.path("data").path("specJson").asText());
                var policy = spec.putObject("ragPolicy");
                policy.put("orchestrationMode", "AGENTIC");
                policy.put("maxModelCalls", modelBudget.get());
                ((com.fasterxml.jackson.databind.node.ObjectNode) response.path("data")).put("specJson", objectMapper.writeValueAsString(spec));
                body = objectMapper.writeValueAsString(response);
            }
            writeJson(exchange, 200, body);
        });

        // Yaoguang Workspace RAG mock
        server.createContext("/api/v1/yuheng/admin/workspace/retrieve", exchange -> {
            retrievalCalls.incrementAndGet();
            if (retrievalDelayMs.get() > 0) {
                try { Thread.sleep(retrievalDelayMs.get()); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            String body = """
                    {"searchMode":"HYBRID","authorizedDocCount":1,"embeddingMs":12,"searchMs":5,
                     "hits":[{"kbId":"9001","kbName":"星垣平台知识库","kbScope":"PLATFORM_PUBLIC",
                              "chunkId":"77001","documentId":"88001","documentRevisionId":"88002","sourceHash":"verified-test-source-hash","title":"故障排查手册","fileName":"ops-runbook.md",
                              "headingPath":"对账异常","excerpt":"错误码 T1_RECON_9001 表示跨分片对账偏移，应执行全量校验并触发补偿任务。",
                              "score":0.93}]}
                    """;
            writeJson(exchange, 200, body);
        });

        // Yuheng LLM Gateway mock (simulating gpt-6-luna tool calling loop!)
        server.createContext("/v1/chat/completions", exchange -> {
            String req = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastChatRequest.set(req);
            int turn = chatCalls.incrementAndGet();
            String resp;
            if (turn == 1 && !directAnswer.get()) {
                resp = """
                        {"id":"chatcmpl-1","model":"gpt-6-luna",
                         "choices":[{"index":0,"message":{"role":"assistant","content":null,
                           "tool_calls":[{"id":"call_rag_1","type":"function",
                             "function":{"name":"yaoguang_knowledge_search","arguments":"{\\"query\\":\\"T1_RECON_9001\\",\\"topK\\":3}"}}]},
                           "finish_reason":"tool_calls"}],
                         "usage":{"prompt_tokens":120,"completion_tokens":24,"total_tokens":144}}
                        """;
            } else {
                resp = """
                        {"id":"chatcmpl-2","model":"gpt-6-luna",
                         "choices":[{"index":0,"message":{"role":"assistant",
                           "content":"根据知识库文档《故障排查手册》(chunkId=77001)，错误码 T1_RECON_9001 表示跨分片对账偏移，请执行全量校验并触发补偿任务。"},
                           "finish_reason":"stop"}],
                         "usage":{"prompt_tokens":210,"completion_tokens":45,"total_tokens":255}}
                        """;
            }
            writeJson(exchange, 200, resp);
        });

        TianjiRagTestFixtures.evidenceAuthority(server, objectMapper);
        server.start();
    }

    @AfterEach
    public void stopMockCluster() {
        TianjiRagTestFixtures.clearRequest();
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    public void executesTianshuSiAgentThroughAgentFlowStarterWithYaoguangRagAndGpt6Luna() {
        TianjiSiAgentFlowExecutionService service = buildService();
        TrustedAgentActor actor = TrustedAgentActor.verified(1L, TrustedAgentActor.SubjectType.USER,
                "admin", "https://tianquan.stellar.internal/tenants/1");

        var result = service.execute(actor, new ExecuteSiAgentCommand(
                "enterprise-knowledge-assistant", 1L, "错误码 T1_RECON_9001 如何处理？",
                null, List.of(), true, 3, "biz-1", "corr-1"));

        assertThat(result.status()).isEqualTo("COMPLETED");
        assertThat(result.engine()).isEqualTo("agent-flow-starter");
        assertThat(result.modelName()).isEqualTo("gpt-6-luna");
        assertThat(result.answer()).contains("T1_RECON_9001").contains("77001");
        assertThat(result.toolCalls()).hasSize(1);
        assertThat(result.toolCalls().getFirst().toolName()).isEqualTo(YaoguangRagToolCallback.TOOL_NAME);
        assertThat(result.toolCalls().getFirst().hitCount()).isEqualTo(1);
        assertThat(result.citations()).hasSize(1);
        assertThat(result.citations().getFirst().chunkId()).isEqualTo("77001");
        assertThat(result.usage().totalTokens()).isGreaterThan(0L);
        assertThat(chatCalls.get()).isEqualTo(2);
        assertThat(lastChatRequest.get()).contains("max_completion_tokens").contains("\"reasoning_effort\":\"none\"");
    }

    @Test
    public void workflowRetrievesOnceAndProvidesEvidenceWithoutGivingModelASearchTool() throws Exception {
        directAnswer.set(true);
        var actor = TrustedAgentActor.verified(1L, TrustedAgentActor.SubjectType.USER,
                "admin", "https://tianquan.stellar.internal/tenants/1");
        var result = buildService().execute(actor, new ExecuteSiAgentCommand(
                "enterprise-knowledge-assistant", 1L, "错误码 T1_RECON_9001 如何处理？",
                null, List.of(), true, 3, null, null, "WORKFLOW", "KEYWORD"));
        assertThat(result.ragExecution().effectiveMode()).isEqualTo("WORKFLOW");
        assertThat(result.ragExecution().searchMode()).isEqualTo("KEYWORD");
        assertThat(result.ragExecution().rounds()).isEqualTo(1);
        assertThat(retrievalCalls.get()).isEqualTo(1);
        assertThat(chatCalls.get()).isEqualTo(1);
        var request = objectMapper.readTree(lastChatRequest.get());
        assertThat(request.path("tools").toString()).doesNotContain("yaoguang_knowledge_search");
        assertThat(lastChatRequest.get()).contains("retrieved_evidence", "77001");
    }

    @Test
    public void autoReusesInitialEvidenceAndOnlyUsesAgentFlowForFocusedSupplementarySearch() {
        var actor = TrustedAgentActor.verified(1L, TrustedAgentActor.SubjectType.USER,
                "admin", "https://tianquan.stellar.internal/tenants/1");
        var result = buildService().execute(actor, new ExecuteSiAgentCommand(
                "enterprise-knowledge-assistant", 1L, "Explain the error and approvals",
                null, List.of(), true, 3, null, null, "AUTO", "HYBRID"));
        assertThat(result.ragExecution().requestedMode()).isEqualTo("AUTO");
        assertThat(result.ragExecution().effectiveMode()).isEqualTo("AGENTIC");
        assertThat(result.ragExecution().rounds()).isEqualTo(2);
        assertThat(retrievalCalls.get()).isEqualTo(2);
        assertThat(result.citations()).hasSize(1);
        assertThat(result.engine()).isEqualTo("agent-flow-starter");
    }

    @Test
    public void modelBudgetExhaustionReturnsOnlyAlreadyValidatedEvidenceWithoutAnotherModelCall() {
        modelBudget.set(1);
        var actor = TrustedAgentActor.verified(1L, TrustedAgentActor.SubjectType.USER,
                "admin", "https://tianquan.stellar.internal/tenants/1");
        var result = buildService().execute(actor, new ExecuteSiAgentCommand(
                "enterprise-knowledge-assistant", 1L, "错误码 T1_RECON_9001 如何处理？",
                null, List.of(), true, 3, null, null, "AGENTIC", "HYBRID"));
        assertThat(result.ragExecution().stopReason()).isEqualTo("BUDGET_EXHAUSTED");
        assertThat(result.usage().totalTokens()).isGreaterThan(0L);
        assertThat(result.answer()).contains("模型调用预算", "T1_RECON_9001");
        assertThat(result.citations()).hasSize(1);
        assertThat(chatCalls.get()).isEqualTo(1);
    }

    @Test
    public void workflowPrefetchHonorsTheSharedDeadlineBeforeStartingAnyModelCall() {
        retrievalDelayMs.set(2000);
        var actor = TrustedAgentActor.verified(1L, TrustedAgentActor.SubjectType.USER,
                "admin", "https://tianquan.stellar.internal/tenants/1");
        long start = System.nanoTime();
        assertThatThrownBy(() -> buildService(java.time.Duration.ofMillis(400)).execute(actor, new ExecuteSiAgentCommand(
                "enterprise-knowledge-assistant", 1L, "错误码 T1_RECON_9001 如何处理？",
                null, List.of(), true, 3, null, null, "WORKFLOW", "HYBRID")))
                .isInstanceOf(RuntimeException.class);
        assertThat(java.time.Duration.ofNanos(System.nanoTime() - start)).isLessThan(java.time.Duration.ofMillis(1500));
        assertThat(chatCalls.get()).isZero();
    }

    @Test
    public void rejectsNonGpt6LunaModelConfiguredInTianshuSiAgent() {
        TianjiSiAgentFlowExecutionService service = buildService();
        TrustedAgentActor actor = TrustedAgentActor.verified(1L, TrustedAgentActor.SubjectType.USER,
                "admin", "https://tianquan.stellar.internal/tenants/1");

        assertThatThrownBy(() -> service.execute(actor, new ExecuteSiAgentCommand(
                "disallowed-model-agent", 1L, "hello", null, List.of(), false, 3, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("gpt-6-luna");
    }

    private TianjiSiAgentFlowExecutionService buildService() {
        return buildService(java.time.Duration.ofSeconds(120));
    }

    private TianjiSiAgentFlowExecutionService buildService(java.time.Duration timeout) {
        String baseUrl = "http://127.0.0.1:" + port;
        TianjiIntegratedRuntimeProperties props = new TianjiIntegratedRuntimeProperties();
        props.setEnabled(true);
        props.setExecutionTimeout(timeout);
        props.setTianshuBaseUrl(baseUrl);
        props.setYaoguangBaseUrl(baseUrl);
        props.setAllowedModels(List.of("gpt-6-luna"));
        props.setDefaultModel("gpt-6-luna");

        RestClient restClient = RestClient.builder().build();
        TianshuSiCatalogHttpClient tianshuClient = new TianshuSiCatalogHttpClient(restClient, null, props, objectMapper);
        YaoguangKnowledgeHttpClient yaoguangClient = new YaoguangKnowledgeHttpClient(restClient, null, props, objectMapper);

        YuhengLlmClientProperties llmProps = new YuhengLlmClientProperties();
        llmProps.setEnabled(true);
        llmProps.setBaseUrl(baseUrl);
        llmProps.setDefaultModel("gpt-6-luna");
        llmProps.setAllowedModels(List.of("gpt-6-luna"));
        YuhengSpringAiChatModel chatModel = new YuhengSpringAiChatModel(
                RestClient.builder().baseUrl(baseUrl).build(), objectMapper, llmProps);

        AgentFlowFactory factory = new AgentFlowFactory(new SpringAiModelAdapterFactory(), null);
        return new TianjiSiAgentFlowExecutionService(
                tianshuClient, yaoguangClient, chatModel, factory, null, props, objectMapper);
    }

    @Test
    public void integratedRuntimeConfigurationWiresWithoutCircularReference() {
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withUserConfiguration(
                        top.egon.cola.component.llmclient.autoconfigure.YuhengLlmClientAutoConfiguration.class,
                        TianjiIntegratedRuntimeConfiguration.class)
                .withPropertyValues(
                        "egon.cola.component.llm-client.enabled=true",
                        "egon.cola.component.llm-client.base-url=http://yuheng-model-service:8080",
                        "egon.cola.component.llm-client.default-model=gpt-6-luna",
                        "egon.cola.component.llm-client.allowed-models=gpt-6-luna",
                        "stellar.tianji.agent.integrated-runtime.enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(TianjiSiAgentFlowExecutionService.class);
                    assertThat(ctx).hasBean("tianjiSiAgentFlowFactory");
                    assertThat(ctx).hasBean("yuhengSpringAiChatModel");
                });
    }

    private static void writeJson(com.sun.net.httpserver.HttpExchange exchange, int status, String json)
            throws java.io.IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
