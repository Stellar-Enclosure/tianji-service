package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Instant;

@Configuration(value = "tianjiWorkspaceCleanupConfiguration", proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "stellar.tianji.agent.integrated-runtime",
        name = {"enabled", "coding-enabled"}, havingValue = "true")
@RequiredArgsConstructor(onConstructor_ = @Autowired)
@Slf4j
public class TianjiWorkspaceCleanupConfiguration {
    @Qualifier("tianjiAgentObjectStorageService")
    private final TianjiAgentObjectStorageService storage;

    @Scheduled(initialDelayString = "PT2M", fixedDelayString = "PT1H")
    void purgeExpiredWorkspaces() {
        int removed = storage.workspaces().purgeExpired(Instant.now(), 100);
        if (removed > 0) log.info("Released {} expired coding workspaces", removed);
    }
}
