package top.egon.cola.platform.tianji.process.infrastructure.integration.live;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

/**
 * Configuration properties for Tianji Process Server's live Flowable {@code AGENT} node bridge
 * calling {@code tianji-agent-api} via unified Tianquan M2M JWTs.
 */
@Data
@ConfigurationProperties(prefix = "stellar.tianji.process.live-agent-bridge")
public class TianjiLiveAgentNodeBridgeProperties {

    private boolean enabled = false;
    private String agentApiBaseUrl = "http://tianji-agent-api.ziwei-test.svc.cluster.local:8080";
    private String agentAudience = "tianji";
    private List<String> agentScopes = List.of("tianji:agent:read", "tianji:agent:write");
    private Duration pollInterval = Duration.ofSeconds(2);
    private Duration leaseDuration = Duration.ofMinutes(3);
    private int maxBatchSize = 4;
    private boolean enableRagByDefault = true;
}
