package top.egon.cola.platform.tianji.agent.server.integration.live;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

/**
 * Configuration properties for Tianji Agent's live integration with Tianshu SI catalog,
 * Yaoguang hybrid RAG, Yuheng LLM gateway, and Agent Flow (Google ADK).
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
    private List<String> tianshuScopes = List.of("config:read");

    private String yaoguangBaseUrl = "http://yaoguang-public.ziwei-test.svc.cluster.local";
    private String yaoguangAudience = "yaoguang";
    private List<String> yaoguangScopes = List.of("knowledge:read");

    private String yuhengAudience = "yuheng";
    private List<String> yuhengScopes = List.of("gateway:read");

    /**
     * Strict model allowlist enforced across all Tianshu SI Agent executions.
     */
    private List<String> allowedModels = List.of("gpt-6-luna");
    private String defaultModel = "gpt-6-luna";

    private int defaultTopK = 5;
    private Duration executionTimeout = Duration.ofSeconds(90);
}
