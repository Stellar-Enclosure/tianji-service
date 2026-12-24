package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;


import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;
import top.egon.cola.component.agentflow.runtime.AgentFlowFactory;
import top.egon.cola.component.agentflow.runtime.SpringAiModelAdapterFactory;
import top.egon.cola.component.llmclient.adapter.YuhengSpringAiChatModel;
import top.egon.cola.component.llmclient.properties.YuhengLlmClientProperties;
import top.egon.cola.platform.tianji.agent.domain.AgentRunLease;
import top.egon.cola.platform.tianji.agent.domain.ClaimedAgentRun;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentLedgerService;
import top.egon.cola.platform.tianji.agent.adapter.api.AgentApiErrors;
import top.egon.cola.platform.tianji.agent.adapter.api.TianjiSiAgentChatController;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.CreateChatCommand;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.SendChatMessageCommand;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.UpdateChatCommand;
import top.egon.cola.platform.tianji.agent.application.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.adapter.security.TianjiAgentPermissions;
import top.egon.cola.platform.tianji.agent.application.security.VerifiedAgentIssuerFilter;
import top.egon.cola.platform.tianji.contract.agent.AgentRunDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentRunStatusEnum;
import top.egon.cola.platform.tianji.contract.agent.StartAgentRunCommand;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionExecutionGuard;
import top.egon.cola.platform.tianquan.shoubing.contract.ServiceIdentityPrincipal;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpAuthenticationToken;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

public class TianjiAgenticFlowAndChatServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer server;
    private int port;
    private final List<String> llmRequests = new CopyOnWriteArrayList<>();
    private final List<String> mcpMethods = new CopyOnWriteArrayList<>();
    private final AtomicInteger versionFetchCount = new AtomicInteger();
    private volatile String activeScenario = "TWO_LEVEL_DELEGATION";

    @BeforeEach
    public void setUpMockCluster() throws Exception {
        TianjiRagTestFixtures.authorizeRequest();
        llmRequests.clear();
        mcpMethods.clear();
        versionFetchCount.set(0);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();

        server.createContext("/api/v1/tianshu/si/resources", this::handleTianshuCatalog);
        server.createContext("/api/v1/yuheng/admin/workspace/retrieve", this::handleYaoguangRag);
        server.createContext("/mcp/stellar-platform-readonly", this::handleYuhengMcp);
        server.createContext("/v1/chat/completions", this::handleLlmCompletions);
        TianjiRagTestFixtures.evidenceAuthority(server, objectMapper);
        server.start();
    }

    @AfterEach
    public void tearDownMockCluster() {
        TianjiRagTestFixtures.clearRequest();
        SecurityContextHolder.clearContext();
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    public void separatesPromptAndSkillAndFiltersOutHighRiskMcpTools() {
        TianshuSiCatalogHttpClient client = buildTianshuClient();
        var bundle = client.resolveAgentBundle(1L, "portal-general-assistant", 1L).orElseThrow();

        assertThat(bundle.agent().subAgentKeys()).containsExactly("platform-guide", "kb-researcher");
        assertThat(bundle.composedSystemInstruction())
                .contains("## System Prompt [portal-assistant-system v1]")
                .contains("## Skill Specification [knowledge-citation v1]")
                .contains("## Skill Specification [agent-delegation v1]");

        var mcp = client.resolveMcpServer(1L, "stellar-platform-readonly").orElseThrow();
        assertThat(mcp.tools()).extracting(TianshuSiCatalogHttpClient.SiMcpToolVO::name)
                .containsExactly("list_workspace_knowledge_bases")
                .doesNotContain("dangerous_delete_resource");
    }

    @Test
    public void executesTwoLevelAgenticFlowWithMcpAndRagAndLinksParentChildLedgerRuns() {
        activeScenario = "TWO_LEVEL_DELEGATION";
        AgentLedgerService ledger = mockLedger();
        TianjiSiAgentFlowExecutionService execService = buildExecutionService(ledger, 2, 6);
        TrustedAgentActor actor = TrustedAgentActor.verified(
                1L, TrustedAgentActor.SubjectType.USER, "alice", "https://tianquan.stellar.internal/tenants/1");

        var result = execService.executeInteractive(
                actor,
                new TianjiSiAgentFlowExecutionService.InteractiveSiAgentCommand(
                        "portal-general-assistant",
                        null,
                        "请排查星垣平台架构中 T1_RECON_9001 故障并给出可用知识库列表",
                        List.of(),
                        List.of(),
                        true,
                        3,
                        "chat:chat-001",
                        null),
                null);

        assertThat(result.status()).isEqualTo("COMPLETED");
        assertThat(result.answer()).contains("T1_RECON_9001").contains("星垣平台架构与运维知识库");
        assertThat(mcpMethods).contains("initialize", "notifications/initialized", "tools/call", "DELETE");

        // Citations from grandchild kb-researcher propagate to root result
        assertThat(result.citations()).hasSize(1);
        assertThat(result.citations().getFirst().chunkId()).isEqualTo("77001");

        // Rich tool trace tree: 1 MCP call + 1 SUB_AGENT(platform-guide) -> 1 SUB_AGENT(kb-researcher) -> 1 RAG
        assertThat(result.richToolCalls()).hasSize(2);
        TianjiAgentToolTraceVO mcpTrace = result.richToolCalls().stream()
                .filter(t -> "MCP".equals(t.kind())).findFirst().orElseThrow();
        assertThat(mcpTrace.status()).isEqualTo("OK");
        assertThat(mcpTrace.depth()).isEqualTo(0);

        TianjiAgentToolTraceVO level1Sub = result.richToolCalls().stream()
                .filter(t -> "SUB_AGENT".equals(t.kind())).findFirst().orElseThrow();
        assertThat(level1Sub.targetKey()).isEqualTo("platform-guide");
        assertThat(level1Sub.depth()).isEqualTo(1);
        assertThat(level1Sub.parentRunId()).isEqualTo(result.runId());
        assertThat(level1Sub.childCalls()).hasSize(1);

        TianjiAgentToolTraceVO level2Sub = level1Sub.childCalls().getFirst();
        assertThat(level2Sub.kind()).isEqualTo("SUB_AGENT");
        assertThat(level2Sub.targetKey()).isEqualTo("kb-researcher");
        assertThat(level2Sub.depth()).isEqualTo(2);
        assertThat(level2Sub.parentRunId()).isEqualTo(level1Sub.runId());
        assertThat(level2Sub.childCalls()).hasSize(1);
        assertThat(level2Sub.childCalls().getFirst().kind()).isEqualTo("RAG");

        // Verify parent-child correlationId chain in AgentLedgerService
        ArgumentCaptor<StartAgentRunCommand> startCaptor = ArgumentCaptor.forClass(StartAgentRunCommand.class);
        verify(ledger, times(3)).start(any(), startCaptor.capture());
        List<StartAgentRunCommand> starts = startCaptor.getAllValues();
        assertThat(starts.get(0).definitionKey()).isEqualTo("portal-general-assistant");
        assertThat(starts.get(1).definitionKey()).isEqualTo("platform-guide");
        assertThat(starts.get(1).correlationId()).isEqualTo(result.runId());
        assertThat(starts.get(2).definitionKey()).isEqualTo("kb-researcher");
        assertThat(starts.get(2).correlationId()).isEqualTo(level1Sub.runId());
    }

    @Test
    public void enforcesMaxDepthAndCycleDetectionGuardrailsWithGracefulParentDegradation() {
        TrustedAgentActor actor = TrustedAgentActor.verified(
                1L, TrustedAgentActor.SubjectType.USER, "alice", "https://tianquan.stellar.internal/tenants/1");

        // 1. Max depth = 1 blocks platform-guide -> kb-researcher (depth 2) and degrades gracefully
        activeScenario = "DEPTH_EXCEEDED";
        TianjiSiAgentFlowExecutionService depthLimitedService = buildExecutionService(null, 1, 6);
        var depthRes = depthLimitedService.executeInteractive(
                actor,
                new TianjiSiAgentFlowExecutionService.InteractiveSiAgentCommand(
                        "portal-general-assistant", null, "测试深度限制", List.of(), List.of(), false, 3, "chat:depth", null),
                null);
        assertThat(depthRes.status()).isEqualTo("COMPLETED");
        assertThat(depthRes.richToolCalls()).hasSize(1);
        TianjiAgentToolTraceVO l1 = depthRes.richToolCalls().getFirst();
        assertThat(l1.childCalls()).hasSize(1);
        assertThat(l1.childCalls().getFirst().status()).isEqualTo("MAX_DELEGATION_DEPTH_EXCEEDED");

        // 2. Cycle A -> B -> A is rejected immediately with DELEGATION_CYCLE_DETECTED
        activeScenario = "CYCLE_DETECTION";
        TianjiSiAgentFlowExecutionService cycleService = buildExecutionService(null, 3, 6);
        var cycleRes = cycleService.executeInteractive(
                actor,
                new TianjiSiAgentFlowExecutionService.InteractiveSiAgentCommand(
                        "cycle-agent-a", null, "测试环路检测", List.of(), List.of(), false, 3, "chat:cycle", null),
                null);
        assertThat(cycleRes.status()).isEqualTo("COMPLETED");
        assertThat(cycleRes.richToolCalls()).hasSize(1);
        assertThat(cycleRes.richToolCalls().getFirst().childCalls()).hasSize(1);
        assertThat(cycleRes.richToolCalls().getFirst().childCalls().getFirst().status())
                .isEqualTo("DELEGATION_CYCLE_DETECTED");
    }

    @Test
    public void managesMultiTurnChatLifecycleIdempotencyHistoryAndSseFrames() throws Exception {
        activeScenario = "MULTI_TURN_CHAT";
        TianjiSiAgentFlowExecutionService execService = buildExecutionService(null, 2, 6);
        TianjiSiAgentChatRepository repo = new TianjiSiAgentChatRepository(null, objectMapper);
        TianjiSiAgentChatService chatService = new TianjiSiAgentChatService(repo, execService, buildProperties(2, 6), objectMapper);
        TrustedAgentActor actor = TrustedAgentActor.verified(
                1L, TrustedAgentActor.SubjectType.USER, "alice", "https://tianquan.stellar.internal/tenants/1");

        var created = chatService.createChat(actor, new CreateChatCommand(null, "portal-general-assistant", List.of("9001")));
        assertThat(created.chatId()).isNotBlank();
        assertThat(created.agentKey()).isEqualTo("portal-general-assistant");

        // Turn 1 SSE stream
        ByteArrayOutputStream sseTurn1 = new ByteArrayOutputStream();
        int llmBeforeTurn1 = llmRequests.size();
        chatService.streamMessage(
                actor,
                created.chatId(),
                new SendChatMessageCommand("client-msg-1", "我的代号是 ALPHA-77，请记住", null, null, null),
                sseTurn1);
        String turn1SseText = sseTurn1.toString(StandardCharsets.UTF_8);
        assertThat(turn1SseText)
                .contains("event: run_started")
                .contains("event: delta")
                .contains("event: run_finished");
        assertThat(llmRequests.size()).isEqualTo(llmBeforeTurn1 + 1);

        // Idempotent replay with same clientMessageId -> zero extra LLM call!
        ByteArrayOutputStream sseReplay = new ByteArrayOutputStream();
        chatService.streamMessage(
                actor,
                created.chatId(),
                new SendChatMessageCommand("client-msg-1", "我的代号是 ALPHA-77，请记住", null, null, null),
                sseReplay);
        assertThat(llmRequests.size()).isEqualTo(llmBeforeTurn1 + 1);
        assertThat(sseReplay.toString(StandardCharsets.UTF_8)).contains("event: run_finished");

        // Turn 2 includes Turn 1 conversation history in LLM request
        ByteArrayOutputStream sseTurn2 = new ByteArrayOutputStream();
        chatService.streamMessage(
                actor,
                created.chatId(),
                new SendChatMessageCommand("client-msg-2", "刚才我的代号是什么？", null, null, null),
                sseTurn2);
        assertThat(llmRequests.getLast()).contains("ALPHA-77");

        var detail = chatService.getChat(actor, created.chatId());
        assertThat(detail.messages()).hasSize(4); // 2 user + 2 assistant

        var renamed = chatService.updateChat(actor, created.chatId(), new UpdateChatCommand("星垣代号测试会话", null));
        assertThat(renamed.title()).isEqualTo("星垣代号测试会话");

        var list = chatService.listChats(actor, 500);
        assertThat(list).hasSize(1);

        chatService.deleteChat(actor, created.chatId());
        assertThat(chatService.listChats(actor, 500)).isEmpty();
    }

    @Test
    public void exposesChatRestAndSseEndpointsWithJakartaValidationAndPermissionGuards() throws Exception {
        activeScenario = "MULTI_TURN_CHAT";
        TianjiSiAgentFlowExecutionService execService = buildExecutionService(null, 2, 6);
        TianjiSiAgentChatRepository repo = new TianjiSiAgentChatRepository(null, objectMapper);
        TianjiSiAgentChatService chatService = new TianjiSiAgentChatService(repo, execService, buildProperties(2, 6), objectMapper);
        PermissionExecutionGuard guard = mock(PermissionExecutionGuard.class);
        Instant now = Instant.now();
        var identity = new ServiceIdentityPrincipal("portal-tester", "1", "portal-tester", "tok-1",
                URI.create("https://api.example/tianji"), 1,
                Set.of(TianjiAgentPermissions.READ_SCOPE, TianjiAgentPermissions.START_SCOPE,
                        TianjiAgentPermissions.CANCEL_SCOPE, TianjiAgentPermissions.SESSION_DELETE_SCOPE),
                "domain", "portal", "test", "cred-1", now.minusSeconds(30), now.plusSeconds(300));
        SecurityContextHolder.getContext().setAuthentication(
                new IdpAuthenticationToken(identity, List.of(), URI.create("https://tianquan.stellar.internal")));

        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                        new TianjiSiAgentChatController(chatService, new TianjiAgentAccess(guard, Clock.systemUTC())))
                .addFilters(new VerifiedAgentIssuerFilter())
                .setControllerAdvice(new AgentApiErrors())
                .build();

        String createResp = mvc.perform(post("/api/tianji/v1/agent-runs/chats")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentKey\":\"portal-general-assistant\",\"kbIds\":[\"9001\"]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.agentKey").value("portal-general-assistant"))
                .andReturn().getResponse().getContentAsString();
        String chatId = objectMapper.readTree(createResp).path("chatId").asText();

        // Jakarta Validation rejects blank message with 400 TIANJI_INVALID_COMMAND
        mvc.perform(post("/api/tianji/v1/agent-runs/chats/" + chatId + "/messages:stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TIANJI_INVALID_COMMAND"));

        // Valid SSE message stream
        String sseBody = mvc.perform(post("/api/tianji/v1/agent-runs/chats/" + chatId + "/messages:stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clientMessageId\":\"mvc-1\",\"message\":\"你好星垣\"}"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(sseBody).contains("event: run_started").contains("event: run_finished");

        mvc.perform(get("/api/tianji/v1/agent-runs/chats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1));

        mvc.perform(get("/api/tianji/v1/agent-runs/chats/" + chatId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.messages.length()").value(2));

        mvc.perform(patch("/api/tianji/v1/agent-runs/chats/" + chatId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"MVC重命名会话\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("MVC重命名会话"));

        mvc.perform(post("/api/tianji/v1/agent-runs/chats/" + chatId + "/runs/run-123:cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cancelled").value(false));

        mvc.perform(delete("/api/tianji/v1/agent-runs/chats/" + chatId))
                .andExpect(status().isNoContent());

        verify(guard).requireExecution(TianjiAgentPermissions.CHAT_CREATE_API);
        verify(guard).requireExecution(TianjiAgentPermissions.CHAT_SEND_MESSAGE_API);
        verify(guard).requireExecution(TianjiAgentPermissions.CHAT_LIST_API);
        verify(guard).requireExecution(TianjiAgentPermissions.CHAT_GET_API);
        verify(guard).requireExecution(TianjiAgentPermissions.CHAT_UPDATE_API);
        verify(guard).requireExecution(TianjiAgentPermissions.CHAT_CANCEL_RUN_API);
        verify(guard).requireExecution(TianjiAgentPermissions.CHAT_DELETE_API);
    }

    private TianshuSiCatalogHttpClient buildTianshuClient() {
        TianjiIntegratedRuntimeProperties props = buildProperties(2, 6);
        return new TianshuSiCatalogHttpClient(RestClient.builder().build(), null, props, objectMapper);
    }

    private TianjiIntegratedRuntimeProperties buildProperties(int maxDepth, int maxDelegations) {
        String baseUrl = "http://127.0.0.1:" + port;
        TianjiIntegratedRuntimeProperties props = new TianjiIntegratedRuntimeProperties();
        props.setEnabled(true);
        props.setTianshuBaseUrl(baseUrl);
        props.setYaoguangBaseUrl(baseUrl);
        props.setMcpBaseUrl(baseUrl);
        props.setAllowedModels(List.of("gemini-3-8-flash"));
        props.setDefaultModel("gemini-3-8-flash");
        props.setMaxDelegationDepth(maxDepth);
        props.setMaxDelegationsPerTurn(maxDelegations);
        return props;
    }

    private TianjiSiAgentFlowExecutionService buildExecutionService(
            AgentLedgerService ledger, int maxDepth, int maxDelegations) {
        String baseUrl = "http://127.0.0.1:" + port;
        TianjiIntegratedRuntimeProperties props = buildProperties(maxDepth, maxDelegations);
        RestClient restClient = RestClient.builder().build();
        TianshuSiCatalogHttpClient tianshuClient = new TianshuSiCatalogHttpClient(restClient, null, props, objectMapper);
        YaoguangKnowledgeHttpClient yaoguangClient = new YaoguangKnowledgeHttpClient(restClient, null, props, objectMapper);

        YuhengLlmClientProperties llmProps = new YuhengLlmClientProperties();
        llmProps.setEnabled(true);
        llmProps.setBaseUrl(baseUrl);
        llmProps.setDefaultModel("gemini-3-8-flash");
        llmProps.setAllowedModels(List.of("gemini-3-8-flash"));
        llmProps.setToolCallReasoningEffort("");
        YuhengSpringAiChatModel chatModel = new YuhengSpringAiChatModel(
                RestClient.builder().baseUrl(baseUrl).build(), objectMapper, llmProps);

        AgentFlowFactory factory = new AgentFlowFactory(new SpringAiModelAdapterFactory(), null);
        return new TianjiSiAgentFlowExecutionService(
                tianshuClient, yaoguangClient, chatModel, factory, ledger, props, objectMapper, null);
    }

    private AgentLedgerService mockLedger() {
        AgentLedgerService ledger = mock(AgentLedgerService.class);
        when(ledger.start(any(), any())).thenAnswer(inv -> {
            StartAgentRunCommand cmd = inv.getArgument(1);
            String runId = "run-" + cmd.definitionKey() + "-" + UUID.randomUUID().toString().substring(0, 6);
            return new AgentRunDTO(
                    runId, cmd.definitionKey(), cmd.definitionVersion(), cmd.sessionId(), AgentRunStatusEnum.QUEUED,
                    null, false, 0, 1L, 0L, null, Instant.now(), null);
        });
        when(ledger.claim(any(), any(), anyLong(), anyString(), any(Duration.class))).thenAnswer(inv -> {
            top.egon.cola.platform.tianji.contract.agent.GetAgentRunQuery q = inv.getArgument(1);
            AgentRunDTO run = new AgentRunDTO(
                    q.runId(), "agent", 1L, null, AgentRunStatusEnum.RUNNING,
                    null, false, 1, 2L, 1L, Instant.now().plusSeconds(60), Instant.now(), null);
            return new ClaimedAgentRun(run, new AgentRunLease(q.runId(), "worker", 1L, Instant.now().plusSeconds(60)));
        });
        return ledger;
    }

    private void handleTianshuCatalog(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String query = exchange.getRequestURI().getQuery() == null ? "" : exchange.getRequestURI().getQuery();
        String body;
        if (path.contains("/versions/")) {
            versionFetchCount.incrementAndGet();
            if (path.endsWith("/101/versions/1")) {
                body = versionResponse(1001, 101, "AGENT", Map.of(
                        "modelKey", "gemini-3-8-flash",
                        "systemInstruction", "你是星垣工作台通用智能助手。",
                        "promptKeys", List.of("portal-assistant-system"),
                        "skillKeys", List.of("knowledge-citation", "agent-delegation"),
                        "mcpServerKeys", List.of("stellar-platform-readonly"),
                        "subAgentKeys", List.of("platform-guide", "kb-researcher"),
                        "capabilities", List.of("RAG")));
            } else if (path.endsWith("/102/versions/1")) {
                body = versionResponse(1002, 102, "AGENT", Map.of(
                        "modelKey", "gemini-3-8-flash",
                        "systemInstruction", "你是星垣平台导览专员。",
                        "subAgentKeys", List.of("kb-researcher")));
            } else if (path.endsWith("/103/versions/1")) {
                body = versionResponse(1003, 103, "AGENT", Map.of(
                        "modelKey", "gemini-3-8-flash",
                        "systemInstruction", "你是瑶光知识库深度检索员。",
                        "capabilities", List.of("RAG")));
            } else if (path.endsWith("/104/versions/1")) {
                body = versionResponse(1004, 104, "AGENT", Map.of(
                        "modelKey", "gemini-3-8-flash",
                        "systemInstruction", "Cycle Agent A",
                        "subAgentKeys", List.of("cycle-agent-b")));
            } else if (path.endsWith("/105/versions/1")) {
                body = versionResponse(1005, 105, "AGENT", Map.of(
                        "modelKey", "gemini-3-8-flash",
                        "systemInstruction", "Cycle Agent B",
                        "subAgentKeys", List.of("cycle-agent-a")));
            } else if (path.endsWith("/401/versions/1")) {
                body = versionResponse(4001, 401, "MCP", Map.of(
                        "schemaVersion", "mcp-server-v2",
                        "sourceType", "COMPOSED_API",
                        "protocolVersion", "2025-11-25",
                        "transport", "STREAMABLE_HTTP",
                        "endpoint", "http://127.0.0.1:" + port + "/mcp/stellar-platform-readonly",
                        "tools", List.of(
                                Map.of(
                                        "toolId", "a".repeat(64),
                                        "name", "list_workspace_knowledge_bases",
                                        "description", "查询工作区可用知识库列表",
                                        "inputSchema", Map.of("type", "object", "properties", Map.of()),
                                        "outputSchema", Map.of("type", "object"),
                                        "requiredPermissions", List.of("yaoguang:kb:read"),
                                        "riskLevel", "LOW",
                                        "idempotent", true,
                                        "enabled", true),
                                Map.of(
                                        "toolId", "b".repeat(64),
                                        "name", "dangerous_delete_resource",
                                        "description", "高危删除操作",
                                        "inputSchema", Map.of("type", "object"),
                                        "outputSchema", Map.of("type", "object"),
                                        "requiredPermissions", List.of("tianshu:si:write"),
                                        "riskLevel", "HIGH",
                                        "idempotent", false,
                                        "enabled", true))));
            } else {
                body = "{\"code\":404}";
            }
        } else if (query.contains("kind=PROMPT")) {
            body = "{\"code\":0,\"records\":[{\"id\":201,\"resourceKey\":\"portal-assistant-system\",\"currentVersionNo\":1,"
                    + "\"specJson\":\"{\\\"promptText\\\":\\\"优先基于知识库与平台只读工具提供准确答复。\\\"}\"}]}";
        } else if (query.contains("kind=SKILL")) {
            body = "{\"code\":0,\"records\":["
                    + "{\"id\":301,\"resourceKey\":\"knowledge-citation\",\"currentVersionNo\":1,"
                    + "\"specJson\":\"{\\\"instruction\\\":\\\"引用瑶光知识库文档标题与 chunkId。\\\"}\"},"
                    + "{\"id\":302,\"resourceKey\":\"agent-delegation\",\"currentVersionNo\":1,"
                    + "\"specJson\":\"{\\\"instruction\\\":\\\"复杂问题按职责委派子 Agent 协同处理。\\\"}\"}]}";
        } else if (query.contains("kind=MCP")) {
            body = "{\"code\":0,\"records\":[{\"id\":401,\"resourceKey\":\"stellar-platform-readonly\","
                    + "\"displayName\":\"星垣平台只读工具\",\"currentVersionNo\":1,\"lifecycleStatus\":\"PUBLISHED\"}]}";
        } else {
            body = "{\"code\":0,\"records\":["
                    + "{\"id\":101,\"resourceKey\":\"portal-general-assistant\",\"displayName\":\"星垣通用助手\",\"description\":\"门户通用问答与编排助手\",\"envCode\":\"test\",\"currentVersionNo\":1,\"contentSha256\":\"" + "1".repeat(64) + "\"},"
                    + "{\"id\":102,\"resourceKey\":\"platform-guide\",\"displayName\":\"星垣平台导览员\",\"description\":\"负责平台模块导览与排障分诊\",\"envCode\":\"test\",\"currentVersionNo\":1,\"contentSha256\":\"" + "2".repeat(64) + "\"},"
                    + "{\"id\":103,\"resourceKey\":\"kb-researcher\",\"displayName\":\"瑶光知识研究员\",\"description\":\"专注瑶光知识库深度检索与证据归纳\",\"envCode\":\"test\",\"currentVersionNo\":1,\"contentSha256\":\"" + "3".repeat(64) + "\"},"
                    + "{\"id\":104,\"resourceKey\":\"cycle-agent-a\",\"displayName\":\"环路A\",\"description\":\"A\",\"envCode\":\"test\",\"currentVersionNo\":1,\"contentSha256\":\"" + "4".repeat(64) + "\"},"
                    + "{\"id\":105,\"resourceKey\":\"cycle-agent-b\",\"displayName\":\"环路B\",\"description\":\"B\",\"envCode\":\"test\",\"currentVersionNo\":1,\"contentSha256\":\"" + "5".repeat(64) + "\"}"
                    + "]}";
        }
        writeJson(exchange, 200, body);
    }

    private String versionResponse(long verId, long resId, String kind, Map<String, Object> spec) throws IOException {
        String specJson = objectMapper.writeValueAsString(spec);
        return objectMapper.writeValueAsString(Map.of(
                "code", 0,
                "data", Map.of(
                        "id", verId,
                        "resourceId", resId,
                        "versionNo", 1,
                        "kind", kind,
                        "envCode", "test",
                        "digestSha256", "a".repeat(64),
                        "specJson", specJson)));
    }

    private void handleYaoguangRag(HttpExchange exchange) throws IOException {
        String body = """
                {"searchMode":"HYBRID","authorizedDocCount":1,"embeddingMs":8,"searchMs":4,
                 "hits":[{"kbId":"9001","kbName":"星垣平台架构与运维知识库","kbScope":"PLATFORM_PUBLIC",
                          "chunkId":"77001","documentId":"88001","documentRevisionId":"88002","sourceHash":"verified-test-source-hash","title":"故障排查手册","fileName":"ops-runbook.md",
                          "headingPath":"对账异常","excerpt":"错误码 T1_RECON_9001 表示跨分片对账偏移，应执行全量校验并触发补偿任务。",
                          "score":0.95}]}
                """;
        writeJson(exchange, 200, body);
    }

    private void handleYuhengMcp(HttpExchange exchange) throws IOException {
        if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
            mcpMethods.add("DELETE");
            exchange.getResponseHeaders().set("Mcp-Session-Id", "00000000-0000-4000-8000-000000000099");
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonNode rpc = objectMapper.readTree(raw);
        String method = rpc.path("method").asText();
        mcpMethods.add(method);
        exchange.getResponseHeaders().set("Mcp-Session-Id", "00000000-0000-4000-8000-000000000099");
        if ("initialize".equals(method)) {
            writeJson(exchange, 200, """
                    {"jsonrpc":"2.0","id":1,"result":{
                      "protocolVersion":"2025-11-25",
                      "capabilities":{"tools":{"listChanged":false}},
                      "serverInfo":{"name":"stellar-platform-readonly","version":"1"}}}
                    """);
            return;
        }
        if ("notifications/initialized".equals(method)) {
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
            return;
        }
        if ("tools/call".equals(method)) {
            writeJson(exchange, 200, """
                    {"jsonrpc":"2.0","id":2,"result":{
                      "isError":false,
                      "structuredContent":{"items":[{"id":"9001","name":"星垣平台架构与运维知识库"}]}}}
                    """);
            return;
        }
        writeJson(exchange, 400, "{\"error\":\"unknown\"}");
    }

    private void handleLlmCompletions(HttpExchange exchange) throws IOException {
        String req = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        llmRequests.add(req);
        JsonNode parsed = objectMapper.readTree(req);
        JsonNode messages = parsed.path("messages");
        String systemPrompt = messages.size() > 0 ? messages.get(0).path("content").asText("") : "";
        boolean hasToolResponse = false;
        List<String> calledToolsInThisAgent = new ArrayList<>();
        for (JsonNode msg : messages) {
            if ("tool".equals(msg.path("role").asText())) {
                hasToolResponse = true;
            }
            if (msg.has("tool_calls") && msg.path("tool_calls").isArray()) {
                for (JsonNode tc : msg.path("tool_calls")) {
                    calledToolsInThisAgent.add(tc.path("function").path("name").asText(""));
                }
            }
        }

        List<String> declaredToolNames = new ArrayList<>();
        if (parsed.has("tools") && parsed.path("tools").isArray()) {
            for (JsonNode t : parsed.path("tools")) {
                declaredToolNames.add(t.path("function").path("name").asText(""));
            }
        }

        String resp;
        if ("TWO_LEVEL_DELEGATION".equals(activeScenario) || "DEPTH_EXCEEDED".equals(activeScenario)) {
            if (systemPrompt.contains("通用智能助手")) {
                // Root agent: first call MCP if available & not yet called, then call platform-guide, then final answer
                String mcpToolName = declaredToolNames.stream().filter(n -> n.contains("list_workspace_knowledge_bases")).findFirst().orElse(null);
                if (mcpToolName != null && !calledToolsInThisAgent.contains(mcpToolName) && "TWO_LEVEL_DELEGATION".equals(activeScenario)) {
                    resp = toolCallResponse(mcpToolName, "{}");
                } else if (!calledToolsInThisAgent.contains("call_agent__platform_guide")) {
                    resp = toolCallResponse("call_agent__platform_guide", "{\"task\":\"排查 T1_RECON_9001 故障\"}");
                } else {
                    resp = textResponse("综合平台只读工具（知识库：星垣平台架构与运维知识库）与子 Agent 结论：错误码 T1_RECON_9001 需执行全量校验并触发补偿任务 (chunkId=77001)。");
                }
            } else if (systemPrompt.contains("平台导览专员")) {
                // Child agent (depth 1): verify tool isolation (must NOT see MCP tool if not configured on platform-guide!)
                assertThat(declaredToolNames).doesNotContain("mcp__stellar_platform_readonly__list_workspace_knowledge_bases");
                if (!hasToolResponse) {
                    resp = toolCallResponse("call_agent__kb_researcher", "{\"task\":\"检索 T1_RECON_9001 处理步骤\"}");
                } else {
                    resp = textResponse("导览员汇总研究员反馈：T1_RECON_9001 表示跨分片对账偏移 (chunkId=77001)。");
                }
            } else {
                // Grandchild agent (depth 2): kb-researcher
                assertThat(declaredToolNames).containsExactly(YaoguangRagToolCallback.TOOL_NAME);
                if (!hasToolResponse) {
                    resp = toolCallResponse(YaoguangRagToolCallback.TOOL_NAME, "{\"query\":\"T1_RECON_9001\",\"topK\":3}");
                } else {
                    resp = textResponse("研究员检索《故障排查手册》(chunkId=77001)：T1_RECON_9001 应执行全量校验并触发补偿任务。");
                }
            }
        } else if ("CYCLE_DETECTION".equals(activeScenario)) {
            if (systemPrompt.contains("Cycle Agent A")) {
                resp = !hasToolResponse
                        ? toolCallResponse("call_agent__cycle_agent_b", "{\"task\":\"ping B\"}")
                        : textResponse("Cycle A degraded cleanly.");
            } else {
                resp = !hasToolResponse
                        ? toolCallResponse("call_agent__cycle_agent_a", "{\"task\":\"loop back to A\"}")
                        : textResponse("Cycle B observed cycle rejection and degraded cleanly.");
            }
        } else {
            // MULTI_TURN_CHAT
            resp = textResponse("已收到并记录您的消息。");
        }
        writeJson(exchange, 200, resp);
    }

    private static String toolCallResponse(String toolName, String argsJson) {
        String escapedArgs = argsJson.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"id\":\"chatcmpl-tc\",\"model\":\"gemini-3-8-flash\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null,"
                + "\"tool_calls\":[{\"id\":\"tc_" + UUID.randomUUID().toString().substring(0, 8) + "\",\"type\":\"function\","
                + "\"function\":{\"name\":\"" + toolName + "\",\"arguments\":\"" + escapedArgs + "\"}}]},"
                + "\"finish_reason\":\"tool_calls\"}],"
                + "\"usage\":{\"prompt_tokens\":60,\"completion_tokens\":20,\"total_tokens\":80}}";
    }

    private static String textResponse(String content) {
        String escaped = content.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"id\":\"chatcmpl-txt\",\"model\":\"gemini-3-8-flash\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"" + escaped + "\"},"
                + "\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":80,\"completion_tokens\":30,\"total_tokens\":110}}";
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
