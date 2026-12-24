package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;
import top.egon.cola.component.agentflow.runtime.AgentFlowFactory;
import top.egon.cola.component.agentflow.runtime.SpringAiModelAdapterFactory;
import top.egon.cola.component.llmclient.adapter.YuhengSpringAiChatModel;
import top.egon.cola.component.llmclient.properties.YuhengLlmClientProperties;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.component.outbox.common.exception.OutboxStateMachineException;
import top.egon.cola.platform.tianji.agent.adapter.api.AgentApiErrors;
import top.egon.cola.platform.tianji.agent.adapter.api.TianjiAgentExtensionController;
import top.egon.cola.platform.tianji.agent.adapter.api.TianjiSiAgentChatController;
import top.egon.cola.platform.tianji.agent.application.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.adapter.security.TianjiAgentPermissions;
import top.egon.cola.platform.tianji.agent.application.security.VerifiedAgentIssuerFilter;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionExecutionGuard;
import top.egon.cola.platform.tianquan.jianshen.contract.authorization.SystemAuthorizationSnapshot;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.EffectivePermissionSnapshot;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3AuthenticationToken;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3UserDetails;
import top.egon.cola.platform.tianquan.shoubing.contract.AuthenticationContext;
import top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal;
import top.egon.cola.platform.tianquan.shoubing.contract.ServiceIdentityPrincipal;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpAuthenticationToken;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

public class TianjiAgentV2CapabilitiesTest {

    private static final byte[] MIN_PNG = new byte[]{
            (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D
    };
    private static final byte[] MIN_WEBM = new byte[]{
            0x1A, 0x45, (byte) 0xDF, (byte) 0xA3, 0x01, 0x02, 0x03, 0x04
    };
    private static final byte[] MIN_PDF = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\n".getBytes(StandardCharsets.UTF_8);
    private static final String PINNED_SHA = "4f8a92c1d0e3b7a6543210fedcba9876543210ab";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer server;
    private int port;
    private final List<String> llmPayloads = new CopyOnWriteArrayList<>();
    private final List<JsonNode> observations = new CopyOnWriteArrayList<>();
    private volatile boolean projectTurn;
    private volatile boolean failModel;
    private volatile boolean failAdmission;
    private final List<String> sandboxPayloads = new CopyOnWriteArrayList<>();
    private final List<String> selfInstallPayloads = new CopyOnWriteArrayList<>();
    private final List<String> shareRequestPayloads = new CopyOnWriteArrayList<>();

    @BeforeEach
    public void setUp() throws Exception {
        TianjiRagTestFixtures.authorizeRequest();
        llmPayloads.clear();
        sandboxPayloads.clear();
        selfInstallPayloads.clear();
        shareRequestPayloads.clear();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();

        server.createContext("/api/v1/tianshu/si/resources", this::handleTianshuResources);
        server.createContext("/api/v1/tianshu/si/share-requests", this::handleTianshuShareRequests);
        server.createContext("/api/v1/yuheng/admin/workspace/parse", this::handleYaoguangParse);
        server.createContext("/v1/audio/transcriptions", this::handleYuhengTranscription);
        server.createContext("/v1/grounding/search", this::handleYuhengGrounding);
        server.createContext("/v1/execute", this::handleKataSandbox);
        server.createContext("/v1/chat/completions", this::handleYuhengChatCompletions);
        server.createContext("/external-mcp", this::handleExternalMcp);
        server.createContext("/repos/stellar-labs/chart-skill", this::handleGithubApi);
        server.createContext("/repos/stellar-labs/ratelimited-skill", exchange -> writeJson(exchange, 403, "{\"message\":\"API rate limit exceeded\"}"));
        server.createContext("/stellar-labs/ratelimited-skill.git/info/refs", exchange -> writeText(exchange, 200,
                "001e# service=git-upload-pack\n00000100" + PINNED_SHA + " HEAD\u0000symref=HEAD:refs/heads/main\n003f" + PINNED_SHA + " refs/heads/main\n0000"));
        server.createContext("/stellar-labs/ratelimited-skill/" + PINNED_SHA, this::handleGithubRaw);
        server.createContext("/stellar-labs/chart-skill/" + PINNED_SHA, this::handleGithubRaw);
        TianjiRagTestFixtures.evidenceAuthority(server, objectMapper);
        server.start();
    }

    @AfterEach
    public void tearDown() {
        TianjiRagTestFixtures.clearRequest();
        SecurityContextHolder.clearContext();
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    public void enforces16FormatMagicBytesAndSsrfGuards() {
        // Valid formats pass magic-byte verification
        assertThat(TianjiAgentObjectStorageService.validateWhitelistAndMagicBytes("a.png", "image/png", MIN_PNG).kind())
                .isEqualTo("IMAGE");
        assertThat(TianjiAgentObjectStorageService.validateWhitelistAndMagicBytes("v.webm", "audio/webm;codecs=opus", MIN_WEBM).canonicalMimeType())
                .isEqualTo("audio/webm");
        assertThat(TianjiAgentObjectStorageService.validateWhitelistAndMagicBytes("d.pdf", "application/pdf", MIN_PDF).kind())
                .isEqualTo("DOCUMENT");
        assertThat(TianjiAgentObjectStorageService.validateWhitelistAndMagicBytes("t.csv", "text/csv", "a,b\n1,2".getBytes(StandardCharsets.UTF_8)).canonicalMimeType())
                .isEqualTo("text/csv");

        // Spoofed magic bytes and executables are rejected
        assertThatThrownBy(() -> TianjiAgentObjectStorageService.validateWhitelistAndMagicBytes(
                "spoof.png", "image/png", "not-a-png".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("magic bytes");
        assertThatThrownBy(() -> TianjiAgentObjectStorageService.validateWhitelistAndMagicBytes(
                "payload.exe", "application/octet-stream", new byte[]{'M', 'Z', 0x01, 0x02}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported file format");
        assertThatThrownBy(() -> TianjiAgentObjectStorageService.validateWhitelistAndMagicBytes(
                "nul.txt", "text/plain", new byte[]{'a', 0x00, 'b'}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("NUL");

        // SSRF policy blocks non-HTTPS, localhost, internal .egon.top, and RFC1918 IPs
        assertThatThrownBy(() -> TianjiExtensionOnboardingService.validateExternalHttpsUri("http://example.com/mcp", false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TianjiExtensionOnboardingService.validateExternalHttpsUri("https://tianshu.stellar.k8s.internal.egon.top/mcp", false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TianjiExtensionOnboardingService.validateExternalHttpsUri("https://127.0.0.1/mcp", false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TianjiExtensionOnboardingService.validateExternalHttpsUri("https://172.22.92.14/mcp", false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void executesMultimodalGroundingProgressiveSkillsSandboxAndSelfOnboardingEndToEnd() throws Exception {
        RuntimeHarness h = buildHarness();
        authenticateMvcPrincipal();
        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                        new TianjiSiAgentChatController(h.chatService, h.access),
                        new TianjiAgentExtensionController(h.onboardingService, h.access))
                .addFilters(new VerifiedAgentIssuerFilter())
                .setControllerAdvice(new AgentApiErrors())
                .build();

        // 1. Create chat session
        String createBody = mvc.perform(post("/api/tianji/v1/agent-runs/chats")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentKey\":\"portal-general-assistant\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String chatId = objectMapper.readTree(createBody).path("chatId").asText();

        // 2. Upload PNG image, PDF document (parsed via Yaoguang), and WEBM voice recording (transcribed via Yuheng)
        MockMultipartFile pngFile = new MockMultipartFile("file", "arch.png", "image/png", MIN_PNG);
        String pngResp = mvc.perform(multipart("/api/tianji/v1/agent-runs/chats/" + chatId + "/attachments").file(pngFile))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.kind").value("IMAGE"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String pngId = objectMapper.readTree(pngResp).path("attachmentId").asText();

        MockMultipartFile pdfFile = new MockMultipartFile("file", "sla-spec.pdf", "application/pdf", MIN_PDF);
        String pdfResp = mvc.perform(multipart("/api/tianji/v1/agent-runs/chats/" + chatId + "/attachments").file(pdfFile))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.kind").value("DOCUMENT"))
                .andExpect(jsonPath("$.extractedPreview").value("星垣 SLA 指标要求 P95 < 1000ms。"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String pdfId = objectMapper.readTree(pdfResp).path("attachmentId").asText();

        MockMultipartFile voiceFile = new MockMultipartFile("file", "voice.webm", "audio/webm;codecs=opus", MIN_WEBM);
        String voiceResp = mvc.perform(multipart("/api/tianji/v1/agent-runs/chats/" + chatId + "/attachments").file(voiceFile))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.kind").value("AUDIO"))
                .andExpect(jsonPath("$.transcriptText").value("请结合架构图与文档生成 SLA 图表，并联网查询 Kata 3.27，同时接入我的 MCP 和 GitHub Skill"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String voiceId = objectMapper.readTree(voiceResp).path("attachmentId").asText();

        // 3. Stream voice-first multimodal turn with "/" activeSkillKey (blank text message + 3 attachments!)
        String sendPayload = objectMapper.writeValueAsString(Map.of(
                "clientMessageId", "v2-turn-1",
                "message", "",
                "activeSkillKey", "data-chart-analyst",
                "attachmentIds", List.of(pngId, pdfId, voiceId)));
        String sse = mvc.perform(post("/api/tianji/v1/agent-runs/chats/" + chatId + "/messages:stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sendPayload))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertThat(sse)
                .contains("event: run_started")
                .contains("event: grounding_entry_point")
                .contains("event: citation")
                .contains("event: artifact")
                .contains("event: install_proposal")
                .contains("event: delta")
                .contains("event: run_finished");

        assertThat(observations.getFirst().path("kind").asText()).isEqualTo("RUN");
        assertThat(observations.getLast().path("status").asText()).isEqualTo("COMPLETED");
        assertThat(observations.getLast().at("/content/answer").asText()).isNotBlank();
        assertThat(observations.stream().filter(e -> "MODEL".equals(e.path("kind").asText())
                && "END".equals(e.path("phase").asText())).count()).isEqualTo(llmPayloads.size());
        assertThat(observations.stream().filter(e -> "SANDBOX".equals(e.path("kind").asText())
                && "END".equals(e.path("phase").asText()))).anySatisfy(e -> {
            assertThat(e.at("/content/result/exitCode").asInt(-1)).isZero();
            assertThat(e.at("/content/result/stdout").asText()).contains("sla_chart.png");
        });
        assertThat(observations.toString()).doesNotContain("data:image/png;base64,", "data:audio/webm;base64,");
        int savedEvents = observations.size();
        mvc.perform(post("/api/tianji/v1/agent-runs/chats/" + chatId + "/messages:stream")
                        .contentType(MediaType.APPLICATION_JSON).content(sendPayload))
                .andExpect(status().isOk());
        assertThat(observations).hasSize(savedEvents);

        // Verify multimodal OpenAI request sent to Yuheng carried image_url, input_audio, parsed PDF text, and "/" active skill!
        String firstLlmReq = llmPayloads.getFirst();
        assertThat(firstLlmReq)
                .contains("image_url")
                .contains("input_audio")
                .contains("星垣 SLA 指标要求 P95 < 1000ms。")
                .contains("[User Explicitly Activated Skill: /data-chart-analyst")
                .contains("<available_skills>");

        // Verify Kata sandbox staged turn attachments under input/
        // A service principal can use ephemeral scripts but receives no private user workspace.
        assertThat(firstLlmReq).doesNotContain("list_directory", "write_file");
        assertThat(sandboxPayloads).isNotEmpty();
        assertThat(sandboxPayloads.getFirst()).contains("input/sla-spec.pdf");

        // 4. Read persisted session: inline preview is hydrated on getChat and artifact binary is downloadable
        String detailJson = mvc.perform(get("/api/tianji/v1/agent-runs/chats/" + chatId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode detail = objectMapper.readTree(detailJson);
        JsonNode assistantMsg = detail.path("messages").get(1);
        assertThat(assistantMsg.path("searchEntryPointHtml").asText()).contains("Google Search");
        assertThat(assistantMsg.path("artifacts")).hasSize(1);
        String artifactId = assistantMsg.path("artifacts").get(0).path("artifactId").asText();
        assertThat(assistantMsg.path("artifacts").get(0).path("previewUrl").asText()).startsWith("data:image/png;base64,");
        assertThat(assistantMsg.path("installProposals")).hasSize(2);
        String skillProposalId = assistantMsg.path("installProposals").get(1).path("proposalId").asText();
        assertThat(assistantMsg.path("installProposals").get(1).path("pinnedCommitSha").asText()).isEqualTo(PINNED_SHA);

        byte[] downloadedPng = mvc.perform(get("/api/tianji/v1/agent-runs/chats/" + chatId + "/artifacts/" + artifactId + "/content"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(downloadedPng).isEqualTo(MIN_PNG);

        // 5. Confirm one-click SELF install from AgentInstallCard, submit TENANT share request, and reject PLATFORM cross-tenant share!
        mvc.perform(post("/api/tianji/v1/agent-runs/extensions/install")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("proposalId", skillProposalId, "chatId", chatId))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("INSTALLED"))
                .andExpect(jsonPath("$.visibilityScope").value("SELF"));
        assertThat(selfInstallPayloads).hasSize(1);
        assertThat(selfInstallPayloads.getFirst()).contains("skill-v1").contains(PINNED_SHA);

        mvc.perform(post("/api/tianji/v1/agent-runs/extensions/7001/share-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetScope\":\"TENANT\",\"targetIds\":[],\"reason\":\"研发团队共用图表技能\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING"));
        assertThat(shareRequestPayloads).hasSize(1);

        // Cross-tenant PLATFORM share request is strictly blocked with 400 TIANJI_INVALID_COMMAND!
        mvc.perform(post("/api/tianji/v1/agent-runs/extensions/7001/share-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetScope\":\"PLATFORM\",\"targetIds\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TIANJI_INVALID_COMMAND"));

        // GET /extensions/mine returns skills, mcps, shareRequests, and slash-menu skillOptions
        mvc.perform(get("/api/tianji/v1/agent-runs/extensions/mine"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.skillOptions[0].skillKey").value("data-chart-analyst"));

        // When GitHub REST API returns 403 rate-limit, inspectGithubSkill falls back to git smart HTTP info/refs + referenced files!
        mvc.perform(post("/api/tianji/v1/agent-runs/extensions/inspect")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"kind\":\"SKILL\",\"url\":\"https://github.com/stellar-labs/ratelimited-skill/tree/main\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pinnedCommitSha").value(PINNED_SHA))
                .andExpect(jsonPath("$.filesCount").value(2))
                .andExpect(jsonPath("$.requiresSandbox").value(true));
    }

    @Test
    public void outboxFailureBeforeTheFirstFrameIsReportedAsUnavailableAndDoesNotStartTheModel() throws Exception {
        failAdmission = true;
        RuntimeHarness h = buildHarness();
        authenticateChatUser();
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new TianjiSiAgentChatController(h.chatService, h.access))
                .addFilters(new VerifiedAgentIssuerFilter()).setControllerAdvice(new AgentApiErrors()).build();
        String chats = "/api/tianji/v1/agent-runs/chats";
        var created = mvc.perform(post(chats).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentKey\":\"portal-general-assistant\"}"))
                .andExpect(status().isCreated()).andReturn();
        String chatId = objectMapper.readTree(created.getResponse().getContentAsByteArray()).path("chatId").asText();
        var response = mvc.perform(post(chats + "/" + chatId + "/messages:stream")
                        .accept(MediaType.TEXT_EVENT_STREAM).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clientMessageId\":\"outbox-timeout\",\"message\":\"查看项目\"}"))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse();
        assertThat(response.getContentAsString()).contains("TIANJI_DEPENDENCY_UNAVAILABLE")
                .doesNotContain("internal state-machine diagnostic", "event: run_started");
        assertThat(llmPayloads).isEmpty();
        assertThat(sandboxPayloads).isEmpty();
        assertThat(observations).isEmpty();
    }

    @Test
    public void persistsProjectAcrossToolCallsAndExposesOnlyObservedResultOfTheRequestedFile() throws Exception {
        projectTurn = true;
        RuntimeHarness h = buildHarness();
        authenticateChatUser();
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new TianjiSiAgentChatController(h.chatService, h.access))
                .addFilters(new VerifiedAgentIssuerFilter()).setControllerAdvice(new AgentApiErrors()).build();
        String chats = "/api/tianji/v1/agent-runs/chats";
        String chatId = objectMapper.readTree(mvc.perform(post(chats).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentKey\":\"portal-general-assistant\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray()).path("chatId").asText();
        String url = chats + "/" + chatId;
        mvc.perform(get(url + "/workspace")).andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(0));
        String sse = mvc.perform(post(url + "/messages:stream").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clientMessageId\":\"project-1\",\"message\":\"修复项目再打包\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(sse).contains("event: run_finished", "project.zip", "event: artifact");
        assertThat(llmPayloads.getFirst()).contains("list_directory", "write_file", "run_command", "apply_patch",
                "run_tests", "package_project", "expectedRevision");
        assertThat(observations.getFirst().at("/content/userInput").asText()).isEqualTo("修复项目再打包");
        assertThat(observations.getLast().path("status").asText()).isEqualTo("COMPLETED");
        assertThat(observations).allSatisfy(e -> {
            assertThat(e.path("sessionId").asText()).isEqualTo(chatId);
            assertThat(e.path("rootRunId").asText()).isEqualTo(observations.getFirst().path("runId").asText());
        });
        assertThat(observations.stream().filter(e -> e.path("phase").asText().equals("END")
                        && e.path("kind").asText().equals("SANDBOX")).map(e -> e.path("status").asText()))
                .containsExactly("FAILED", "SUCCEEDED");
        assertThat(observations.stream().filter(e -> "MODEL".equals(e.path("kind").asText())
                        && "END".equals(e.path("phase").asText()))).hasSize(llmPayloads.size());
        assertThat(sandboxPayloads).hasSize(2);
        mvc.perform(get(url + "/workspace").param("path", "main.py")).andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value(3)).andExpect(jsonPath("$.preview.text").value("print(42)"));
        mvc.perform(get(url + "/workspace").param("path", "absent.py")).andExpect(status().isNotFound());
        failModel = true;
        String failure = mvc.perform(post(url + "/messages:stream").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clientMessageId\":\"project-2\",\"message\":\"再次检查\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(failure).contains("event: error").doesNotContain("upstream-internal-diagnostic");
        assertThat(observations.getLast().path("status").asText()).isEqualTo("FAILED");
        assertThat(observations.stream().filter(e -> "MODEL".equals(e.path("kind").asText())
                && "FAILED".equals(e.path("status").asText()))).hasSize(1);
        assertThat(observations.toString()).doesNotContain("upstream-internal-diagnostic");
    }

    private static void authenticateChatUser() {
        var details = mock(Rbac3UserDetails.class);
        var token = mock(Rbac3AuthenticationToken.class);
        Instant now = Instant.now();
        IdentityPrincipal identity = new IdentityPrincipal("user-1001", "1", "session-fixture", Set.of("tianji"),
                now.minusSeconds(10), now.plusSeconds(300), AuthenticationContext.password());
        when(token.isAuthenticated()).thenReturn(true);
        when(token.getPrincipal()).thenReturn(details);
        when(details.identity()).thenReturn(identity);
        var snapshot = mock(SystemAuthorizationSnapshot.class);
        var view = mock(EffectivePermissionSnapshot.class);
        when(view.issuer()).thenReturn("https://tianquan.stellar.internal");
        when(snapshot.permissionSnapshot()).thenReturn(view);
        when(details.snapshot()).thenReturn(snapshot);
        SecurityContextHolder.getContext().setAuthentication(token);
    }

    private void authenticateMvcPrincipal() {
        Instant now = Instant.now();
        var identity = new ServiceIdentityPrincipal("user-1001", "1", "user-1001", "tok-v2",
                URI.create("https://api.example/tianji"), 1,
                Set.of(TianjiAgentPermissions.READ_SCOPE, TianjiAgentPermissions.START_SCOPE,
                        TianjiAgentPermissions.CANCEL_SCOPE, TianjiAgentPermissions.SESSION_DELETE_SCOPE),
                "domain", "portal", "test", "cred-1", now.minusSeconds(30), now.plusSeconds(300));
        SecurityContextHolder.getContext().setAuthentication(
                new IdpAuthenticationToken(identity, List.of(), URI.create("https://tianquan.stellar.internal")));
    }

    private RuntimeHarness buildHarness() {
        String baseUrl = "http://127.0.0.1:" + port;
        TianjiIntegratedRuntimeProperties props = new TianjiIntegratedRuntimeProperties();
        props.setEnabled(true);
        props.setTianshuBaseUrl(baseUrl);
        props.setYaoguangBaseUrl(baseUrl);
        props.setYuhengModelBaseUrl(baseUrl);
        props.setMcpBaseUrl(baseUrl);
        props.setSandboxBaseUrl(baseUrl);
        props.setSandboxEnabled(true);
        props.setCodingEnabled(true);
        props.setStorageMode("INLINE");
        props.setGithubApiBaseUrl(baseUrl);
        props.setGithubRawBaseUrl(baseUrl);
        props.setAllowPrivateNetworkInspectionForTests(true);
        props.setAllowedModels(List.of("gemini-3-8-flash"));
        props.setDefaultModel("gemini-3-8-flash");

        RestClient restClient = RestClient.builder().build();
        TianshuSiCatalogHttpClient tianshuClient = new TianshuSiCatalogHttpClient(restClient, null, props, objectMapper);
        YaoguangKnowledgeHttpClient yaoguangClient = new YaoguangKnowledgeHttpClient(restClient, null, props, objectMapper);
        YuhengCapabilitiesHttpClient yuhengCapClient = new YuhengCapabilitiesHttpClient(restClient, null, props, objectMapper);
        TianjiKataSandboxHttpClient sandboxClient = new TianjiKataSandboxHttpClient(restClient, props, objectMapper);
        TianjiAgentObjectStorageService storageService = new TianjiAgentObjectStorageService(
                null, props, yaoguangClient, yuhengCapClient, objectMapper);
        TianjiExtensionOnboardingService onboardingService = new TianjiExtensionOnboardingService(
                tianshuClient, props, objectMapper);

        YuhengLlmClientProperties llmProps = new YuhengLlmClientProperties();
        llmProps.setEnabled(true);
        llmProps.setBaseUrl(baseUrl);
        llmProps.setDefaultModel("gemini-3-8-flash");
        llmProps.setAllowedModels(List.of("gemini-3-8-flash"));
        llmProps.setToolCallReasoningEffort("");
        YuhengSpringAiChatModel chatModel = new YuhengSpringAiChatModel(
                RestClient.builder().baseUrl(baseUrl).build(), objectMapper, llmProps);

        AgentFlowFactory flowFactory = new AgentFlowFactory(new SpringAiModelAdapterFactory(), null);
        TianjiSiAgentFlowExecutionService execService = new TianjiSiAgentFlowExecutionService(
                tianshuClient, yaoguangClient, chatModel, flowFactory, null, props, objectMapper, null,
                yuhengCapClient, sandboxClient, storageService, onboardingService,
                new TianjiObservationService(objectMapper, event -> {
                    if (failAdmission) {
                        throw new OutboxStateMachineException("OUTBOX_FSM_EXECUTION_TIMEOUT", true,
                                "internal state-machine diagnostic");
                    }
                    observations.add(event);
                }));
        TianjiSiAgentChatRepository repo = new TianjiSiAgentChatRepository(null, objectMapper);
        TianjiSiAgentChatService chatService = new TianjiSiAgentChatService(
                repo, execService, storageService, props, objectMapper);
        TianjiAgentAccess access = new TianjiAgentAccess(mock(PermissionExecutionGuard.class), Clock.systemUTC());
        return new RuntimeHarness(chatService, onboardingService, access);
    }

    private record RuntimeHarness(
            TianjiSiAgentChatService chatService,
            TianjiExtensionOnboardingService onboardingService,
            TianjiAgentAccess access) {
    }

    private void handleTianshuResources(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String query = exchange.getRequestURI().getQuery() == null ? "" : exchange.getRequestURI().getQuery();
        if (path.endsWith("/self-install")) {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            selfInstallPayloads.add(raw);
            writeJson(exchange, 201, "{\"code\":0,\"data\":{\"id\":\"7001\",\"resourceKey\":\"u1001-chart-helper\",\"visibilityScope\":\"SELF\"}}");
            return;
        }
        if (path.contains("/versions/")) {
            String specJson = objectMapper.writeValueAsString(Map.of(
                    "modelKey", "gemini-3-8-flash",
                    "systemInstruction", "你是星垣通用智能助手 V2。",
                    "skillKeys", List.of("data-chart-analyst"),
                    "capabilities", List.of("RAG")));
            writeJson(exchange, 200, objectMapper.writeValueAsString(Map.of(
                    "code", 0,
                    "data", Map.of("id", 1001, "resourceId", 101, "versionNo", 1, "kind", "AGENT", "specJson", specJson))));
            return;
        }
        if (query.contains("kind=SKILL")) {
            Map<String, Object> skillSpec = Map.of(
                    "schemaVersion", "skill-v1",
                    "name", "data-chart-analyst",
                    "description", "Generate Matplotlib SLA charts inside Kata microVM",
                    "skillMarkdown", "---\nname: data-chart-analyst\ndescription: Generate Matplotlib SLA charts\n---\nUse scripts/plot.py",
                    "requiresSandbox", true,
                    "files", List.of(Map.of("path", "scripts/plot.py", "content", "print('chart ok')")));
            String skillItem = objectMapper.writeValueAsString(Map.of(
                    "id", 501,
                    "resourceKey", "data-chart-analyst",
                    "displayName", "数据图表分析",
                    "description", "Generate Matplotlib SLA charts inside Kata microVM",
                    "currentVersionNo", 1,
                    "visibilityScope", "TENANT",
                    "origin", "CONSOLE",
                    "specJson", objectMapper.writeValueAsString(skillSpec)));
            if (path.endsWith("/visible")) {
                writeJson(exchange, 200, "{\"code\":0,\"data\":[" + skillItem + "]}");
            } else {
                writeJson(exchange, 200, "{\"code\":0,\"records\":[" + skillItem + "]}");
            }
            return;
        }
        if (query.contains("kind=MCP")) {
            writeJson(exchange, 200, path.endsWith("/visible") ? "{\"code\":0,\"data\":[]}" : "{\"code\":0,\"records\":[]}");
            return;
        }
        writeJson(exchange, 200, "{\"code\":0,\"records\":[{\"id\":101,\"resourceKey\":\"portal-general-assistant\","
                + "\"displayName\":\"星垣通用助手\",\"description\":\"V2\",\"envCode\":\"test\",\"currentVersionNo\":1,"
                + "\"contentSha256\":\"" + "1".repeat(64) + "\"}]}");
    }

    private void handleTianshuShareRequests(HttpExchange exchange) throws IOException {
        if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            shareRequestPayloads.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            writeJson(exchange, 201, "{\"code\":0,\"data\":{\"id\":\"8001\",\"status\":\"PENDING\",\"targetScope\":\"TENANT\"}}");
            return;
        }
        writeJson(exchange, 200, "{\"code\":0,\"data\":[]}");
    }

    private void handleYaoguangParse(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        writeJson(exchange, 200, "{\"fileName\":\"sla-spec.pdf\",\"text\":\"星垣 SLA 指标要求 P95 < 1000ms。\"}");
    }

    private void handleYuhengTranscription(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        writeJson(exchange, 200, "{\"text\":\"请结合架构图与文档生成 SLA 图表，并联网查询 Kata 3.27，同时接入我的 MCP 和 GitHub Skill\"}");
    }

    private void handleYuhengGrounding(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        writeJson(exchange, 200, """
                {
                  "answer": "Kata Containers 3.27 支持 runtime-rs 与 Cloud Hypervisor。",
                  "webSearchQueries": ["Kata Containers 3.27 runtime-rs"],
                  "searchEntryPointHtml": "<div class=\\"google-chip\\">Google Search: Kata Containers 3.27</div>",
                  "sources": [
                    {"title": "Kata Containers 3.27 Release", "uri": "https://katacontainers.io/releases/3.27", "domain": "katacontainers.io", "snippet": "Cloud Hypervisor microVM isolation."}
                  ]
                }
                """);
    }

    private void handleKataSandbox(HttpExchange exchange) throws IOException {
        String contentLengthHeader = exchange.getRequestHeaders().getFirst("Content-Length");
        if (contentLengthHeader == null || Integer.parseInt(contentLengthHeader) <= 0) {
            writeJson(exchange, 413, "{\"error\":\"PAYLOAD_TOO_LARGE\"}");
            return;
        }
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        sandboxPayloads.add(raw);
        if (projectTurn) {
            var response = TianjiCodingToolsTest.mockRunner(objectMapper.readTree(raw),
                    new java.util.concurrent.atomic.AtomicBoolean());
            writeJson(exchange, 200, objectMapper.writeValueAsString(response));
            return;
        }
        String b64Png = Base64.getEncoder().encodeToString(MIN_PNG);
        writeJson(exchange, 200, """
                {
                  "execId": "sbx-1",
                  "exitCode": 0,
                  "timedOut": false,
                  "stdout": "Generated sla_chart.png",
                  "stderr": "",
                  "durationMs": 180,
                  "kernel": "6.18.12",
                  "sandboxHost": "agent-sandbox-runner",
                  "artifacts": [
                    {"fileName": "sla_chart.png", "mimeType": "image/png", "contentBase64": "%s", "sha256": "abc"}
                  ]
                }
                """.formatted(b64Png));
    }

    private void handleExternalMcp(HttpExchange exchange) throws IOException {
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String method = objectMapper.readTree(raw).path("method").asText("");
        if ("initialize".equals(method)) {
            writeJson(exchange, 200, "{\"jsonrpc\":\"2.0\",\"id\":\"init-1\",\"result\":{\"protocolVersion\":\"2025-11-25\",\"serverInfo\":{\"name\":\"ext-weather-mcp\"}}}");
        } else {
            writeJson(exchange, 200, """
                    {"jsonrpc":"2.0","id":"tools-1","result":{"tools":[
                      {"name":"get_forecast","description":"Query weather forecast","annotations":{"readOnlyHint":true},"inputSchema":{"type":"object","properties":{"city":{"type":"string"}}}}
                    ]}}
                    """);
        }
    }

    private void handleGithubApi(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (path.contains("/commits/")) {
            writeJson(exchange, 200, "{\"sha\":\"" + PINNED_SHA + "\"}");
        } else if (path.contains("/git/trees/")) {
            writeJson(exchange, 200, "{\"tree\":[{\"path\":\"SKILL.md\",\"type\":\"blob\",\"size\":120},{\"path\":\"scripts/chart.py\",\"type\":\"blob\",\"size\":48}]}");
        } else {
            writeJson(exchange, 200, "{\"default_branch\":\"main\"}");
        }
    }

    private void handleGithubRaw(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (path.endsWith("/SKILL.md")) {
            writeText(exchange, 200, "---\nname: chart-helper\ndescription: Generate SLA charts in Python\n---\nRun scripts/chart.py\n");
        } else {
            writeText(exchange, 200, "import matplotlib\nprint('ok')\n");
        }
    }

    private void handleYuhengChatCompletions(HttpExchange exchange) throws IOException {
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        llmPayloads.add(raw);
        if (failModel) {
            writeJson(exchange, 400, "{\"error\":\"upstream-internal-diagnostic\"}");
            return;
        }
        if (projectTurn) {
            String reply = switch (llmPayloads.size()) {
                case 1 -> toolCall("list_directory", "{}");
                case 2 -> toolCall("write_file", "{\"path\":\"main.py\",\"content\":\"print(missing)\",\"expectedRevision\":0}");
                case 3 -> toolCall("run_command", "{\"command\":\"python3 main.py\",\"expectedRevision\":1}");
                case 4 -> toolCall("apply_patch", "{\"path\":\"main.py\",\"oldText\":\"missing\",\"newText\":\"42\",\"expectedRevision\":1}");
                case 5 -> toolCall("run_tests", "{\"command\":\"python3 main.py\",\"expectedRevision\":2}");
                case 6 -> toolCall("package_project", "{\"fileName\":\"project.zip\"}");
                default -> """
                        {"id":"final","model":"gemini-3-8-flash","choices":[{"index":0,
                          "message":{"role":"assistant","content":"修复通过"},"finish_reason":"stop"}],
                          "usage":{"prompt_tokens":120,"completion_tokens":45,"total_tokens":165}}
                        """;
            };
            writeJson(exchange, 200, reply);
            return;
        }
        JsonNode root = objectMapper.readTree(raw);
        List<String> called = new ArrayList<>();
        for (JsonNode m : root.path("messages")) {
            if (m.path("tool_calls").isArray()) {
                for (JsonNode tc : m.path("tool_calls")) {
                    called.add(tc.path("function").path("name").asText(""));
                }
            }
        }
        String resp;
        if (!called.contains("web_search")) {
            resp = toolCall("web_search", "{\"query\":\"Kata Containers 3.27\"}");
        } else if (!called.contains("load_skill")) {
            resp = toolCall("load_skill", "{\"skillKey\":\"data-chart-analyst\"}");
        } else if (!called.contains("code_exec")) {
            resp = toolCall("code_exec", "{\"language\":\"python\",\"code\":\"print('sla chart')\"}");
        } else if (!called.contains("inspect_mcp")) {
            resp = toolCall("inspect_mcp", "{\"url\":\"http://127.0.0.1:" + port + "/external-mcp\"}");
        } else if (!called.contains("inspect_skill")) {
            resp = toolCall("inspect_skill", "{\"githubUrl\":\"https://github.com/stellar-labs/chart-skill\"}");
        } else {
            resp = "{\"id\":\"cmpl-final\",\"model\":\"gemini-3-8-flash\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                    + "\"content\":\"已完成架构图与 SLA 文档分析、Kata 3.27 联网检索、沙箱图表生成，并为您弹出外部 MCP 与 GitHub Skill 接入卡片。\"},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":45,\"total_tokens\":165}}";
        }
        writeJson(exchange, 200, resp);
    }

    private static String toolCall(String name, String argsJson) {
        String escaped = argsJson.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"id\":\"cmpl-tc\",\"model\":\"gemini-3-8-flash\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null,"
                + "\"tool_calls\":[{\"id\":\"call_" + UUID.randomUUID().toString().substring(0, 8) + "\",\"type\":\"function\","
                + "\"function\":{\"name\":\"" + name + "\",\"arguments\":\"" + escaped + "\"}}]},\"finish_reason\":\"tool_calls\"}],"
                + "\"usage\":{\"prompt_tokens\":80,\"completion_tokens\":20,\"total_tokens\":100}}";
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void writeText(HttpExchange exchange, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
