package top.egon.cola.platform.tianji.process.infrastructure.integration.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.flowable.engine.ProcessEngine;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import top.egon.cola.platform.tianji.process.infrastructure.execution.AutomationInstanceGuardCommandInterceptor;
import top.egon.cola.platform.tianji.process.infrastructure.execution.ProcessInstanceBindingStore;
import top.egon.cola.platform.tianji.process.infrastructure.execution.ProcessNodeExecutionStore;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationReleaseStore;
import top.egon.cola.platform.tianquan.auth.starter.TianquanClientCredentialsClient;

import java.time.Duration;

/**
 * Enables the live Flowable {@code AGENT} node bridge when explicitly configured.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "stellar.tianji.process.live-agent-bridge", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(TianjiLiveAgentNodeBridgeProperties.class)
public class TianjiLiveAgentNodeBridgeConfiguration {

    @Bean(name = "tianjiLiveAgentNodeBridge", destroyMethod = "close")
    TianjiLiveAgentNodeBridge tianjiLiveAgentNodeBridge(
            ProcessEngine processEngine,
            @Qualifier("automationInstanceGuardCommandInterceptor") AutomationInstanceGuardCommandInterceptor guard,
            @Qualifier("processInstanceBindingStore") ProcessInstanceBindingStore bindings,
            @Qualifier("automationReleaseStore") AutomationReleaseStore releases,
            @Qualifier("processNodeExecutionStore") ProcessNodeExecutionStore nodes,
            ObjectProvider<TianquanClientCredentialsClient> tokenClients,
            TianjiLiveAgentNodeBridgeProperties properties,
            ObjectProvider<ObjectMapper> objectMappers) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(110));
        RestClient restClient = RestClient.builder().requestFactory(factory).build();
        return new TianjiLiveAgentNodeBridge(
                processEngine,
                guard,
                bindings,
                releases,
                nodes,
                restClient,
                tokenClients.getIfAvailable(),
                properties,
                objectMappers.getIfAvailable(ObjectMapper::new)
        );
    }
}
