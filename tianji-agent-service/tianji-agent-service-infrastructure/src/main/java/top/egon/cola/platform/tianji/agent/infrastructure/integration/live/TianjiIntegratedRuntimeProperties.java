package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Configuration properties for Tianji Agent's live integration with Tianshu SI catalog,
 * Yaoguang hybrid RAG & document parser, Yuheng LLM/audio/grounding gateway, Kata microVM sandbox,
 * Ceph RGW S3 attachments/artifacts, and Agent Flow (Google ADK).
 */
@Data
@ConfigurationProperties(prefix = "stellar.tianji.agent.integrated-runtime")
public class TianjiIntegratedRuntimeProperties {

    private boolean enabled = false;

    private String tianshuBaseUrl = "http://tianshu-admin-http.ziwei-test.svc.cluster.local:18080";
    private String tianshuBizCode = "xingyuan";
    private String tianshuNamespaceCode = "default";
    private String tianshuEnvCode = "test";
    private String tianshuAudience = "tianshu";
    private List<String> tianshuScopes = List.of(
            "config:read", "tianshu:si:act-on-behalf", "tianshu:si:self-install");

    private String yaoguangBaseUrl = "http://yaoguang-public.ziwei-test.svc.cluster.local";
    private String yaoguangAudience = "yaoguang";
    private List<String> yaoguangScopes = List.of("knowledge:read");

    private String yuhengModelBaseUrl = "http://yuheng-model-service.ziwei-test.svc.cluster.local:8080";
    private String yuhengAudience = "yuheng";
    private List<String> yuhengScopes = List.of("yuheng:llm:invoke", "yuheng:llm:read", "gateway:read");

    private String mcpBaseUrl = "http://yuheng-mcp-service.ziwei-test.svc.cluster.local:18084";
    private Duration mcpTimeout = Duration.ofSeconds(15);

    /**
     * Kata Containers microVM sandbox runner service in {@code agent-sandbox-test}.
     */
    private boolean sandboxEnabled = true;
    private boolean codingEnabled;
    private boolean observationsEnabled;
    private URI observationEndpoint = URI.create(
            "http://tianxuan-service.ziwei-test.svc.cluster.local:8080/api/v1/tianxuan/agent-observations/events");
    private String sandboxBaseUrl = "http://agent-sandbox-runner.agent-sandbox-test.svc.cluster.local:18090";
    private Duration sandboxTimeout = Duration.ofSeconds(40);

    /**
     * Ceph RGW S3 object storage for multimodal attachments ({@code agent-attachments/}) and
     * sandbox-generated artifacts ({@code agent-artifacts/}); defaults to {@code INLINE} in tests.
     */
    private String storageMode = "INLINE";
    private URI s3Endpoint;
    private String s3Region = "us-east-1";
    private String s3Bucket = "business-files";
    private String s3AccessKeyId = "";
    private String s3SecretAccessKey = "";
    private boolean s3AutoCreateBucket = false;
    private int maxAttachmentBytes = 20 * 1024 * 1024;
    private int maxExtractedDocumentChars = 32_000;

    /**
     * External GitHub Skill & remote HTTPS MCP inspection endpoints (overrideable in unit tests).
     */
    private String githubApiBaseUrl = "https://api.github.com";
    private String githubRawBaseUrl = "https://raw.githubusercontent.com";
    private boolean allowPrivateNetworkInspectionForTests = false;

    /**
     * Strict model allowlist enforced across all Tianshu SI Agent executions.
     */
    private List<String> allowedModels = List.of("gpt-6-luna");
    private String defaultModel = "gpt-6-luna";

    private int defaultTopK = 5;
    private Duration executionTimeout = Duration.ofSeconds(120);

    /**
     * Agentic Flow sub-agent delegation and interactive multi-turn chat guardrails.
     */
    private int maxDelegationDepth = 2;
    private int maxDelegationsPerTurn = 6;
    private long maxTotalTokensPerTurn = 65_536L;
    private int maxHistoryTurns = 10;
    private String defaultChatAgentKey = "portal-general-assistant";

    /**
     * Context engineering, per-tenant AES-GCM encrypted turn content capture, and model window budgets.
     */
    private String contextEncryptionKeyFile = "";
    private Duration contextContentTtl = Duration.ofDays(7);
    private boolean contextRetentionCleanupEnabled = true;
    private Map<String, Integer> modelWindowTokens = new LinkedHashMap<>(Map.of(
            "gemini-3-8-flash", 128_000,
            "gpt-6-luna", 128_000
    ));

    /**
     * Phase 3 governed dual-scope long-term memory embedding & retention defaults.
     */
    private String memoryEmbeddingModel = "bge-m3";
    private int memoryEmbeddingDimensions = 1024;
    private Duration memoryDefaultTtl = Duration.ofDays(180);

    /**
     * Decoupled Redis Stream WAL + Last-Event-ID resumable SSE configuration.
     */
    private StreamWalProperties streamWal = new StreamWalProperties();

    /**
     * Runtime defense-in-depth security guard & circuit-breaker settings.
     */
    private SecurityGuardProperties security = new SecurityGuardProperties();

    @Data
    public static class SecurityGuardProperties {
        private boolean enabled = true;
        private boolean inputInjectionGuardEnabled = true;
        private boolean blockOnHighRiskInjection = true;
        private boolean semanticIntentGuardEnabled = true;
        private String semanticMode = "ADAPTIVE";
        private boolean semanticBlockOnHighRisk = true;
        private boolean semanticDowngradeMediumToReadOnly = true;
        private boolean intentToolPruningEnabled = true;
        private int semanticTimeoutMs = 2500;
        private boolean indirectInjectionGuardEnabled = true;
        private boolean blockIndirectInjectionOutput = false;
        private boolean toolArgumentGuardEnabled = true;
        private boolean blockSecretExfiltrationInTools = true;
        private boolean outputSecretRedactionEnabled = true;
        private boolean outputPiiRedactionEnabled = false;
        private boolean killSwitchEnabled = false;
        private List<String> killSwitchAgents = List.of();
        private List<String> blockedTools = List.of();
        private List<String> customBlockedPatterns = List.of();
        private int compactionMaxConsecutiveFailures = 3;
        private Duration compactionBreakerCooldown = Duration.ofMinutes(10);
        private int toolMaxRepeatedCalls = 3;
        private int toolMaxConsecutiveFailures = 5;
    }

    @Data
    public static class StreamWalProperties {
        private boolean redisEnabled = false;
        private boolean cluster = true;
        private boolean ssl = true;
        private String host = "redis-test-leader.data-test.svc.cluster.local";
        private int port = 6379;
        private String username = "";
        private String password = "";
        private String trustCertPath = "/etc/stellar/trust/ca.crt";
        private int poolSize = 8;
        private int minIdleSize = 2;
        private Duration ttl = Duration.ofMinutes(15);
        private int maxEntries = 2_000;
        private long deltaBatchWindowMs = 40L;
        private int deltaBatchChars = 32;
        private int heartbeatIntervalSeconds = 10;
    }
}
