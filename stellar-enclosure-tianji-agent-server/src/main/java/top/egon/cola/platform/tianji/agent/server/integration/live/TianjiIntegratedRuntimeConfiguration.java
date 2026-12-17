package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import top.egon.cola.component.agentflow.runtime.AgentFlowFactory;
import top.egon.cola.component.agentflow.runtime.SpringAiModelAdapterFactory;
import top.egon.cola.component.llmclient.adapter.YuhengSpringAiChatModel;
import top.egon.cola.component.llmclient.auth.YuhengServiceTokenInterceptor;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentLedgerService;
import top.egon.cola.platform.tianquan.auth.starter.TianquanClientCredentialsClient;

import java.time.Duration;

/**
 * Wires Tianji Agent Server's live integration with Yuheng LLM Gateway ({@code llm-client-starter}),
 * Google ADK ({@code agent-flow-starter}), Tianshu SI Catalog, and Yaoguang Hybrid RAG.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "stellar.tianji.agent.integrated-runtime", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(TianjiIntegratedRuntimeProperties.class)
public class TianjiIntegratedRuntimeConfiguration {

    @Bean("tianjiYuhengTokenSupplier")
    @ConditionalOnMissingBean(YuhengServiceTokenInterceptor.TokenSupplier.class)
    YuhengServiceTokenInterceptor.TokenSupplier tianjiYuhengTokenSupplier(
            ObjectProvider<TianquanClientCredentialsClient> tokenClients,
            TianjiIntegratedRuntimeProperties properties) {
        return () -> {
            TianquanClientCredentialsClient client = tokenClients.getIfAvailable();
            if (client == null) {
                return null;
            }
            return client.getAccessToken(properties.getYuhengAudience(), properties.getYuhengScopes());
        };
    }

    @Bean("tianjiIntegratedRestClient")
    RestClient tianjiIntegratedRestClient() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(45));
        return RestClient.builder().requestFactory(factory).build();
    }

    @Bean("tianjiSiCatalogHttpClient")
    TianshuSiCatalogHttpClient tianjiSiCatalogHttpClient(
            @Qualifier("tianjiIntegratedRestClient") RestClient restClient,
            ObjectProvider<TianquanClientCredentialsClient> tokenClients,
            TianjiIntegratedRuntimeProperties properties,
            ObjectProvider<ObjectMapper> objectMappers) {
        return new TianshuSiCatalogHttpClient(
                restClient,
                tokenClients.getIfAvailable(),
                properties,
                objectMappers.getIfAvailable(ObjectMapper::new)
        );
    }

    @Bean("tianjiYaoguangKnowledgeHttpClient")
    YaoguangKnowledgeHttpClient tianjiYaoguangKnowledgeHttpClient(
            @Qualifier("tianjiIntegratedRestClient") RestClient restClient,
            ObjectProvider<TianquanClientCredentialsClient> tokenClients,
            TianjiIntegratedRuntimeProperties properties,
            ObjectProvider<ObjectMapper> objectMappers) {
        return new YaoguangKnowledgeHttpClient(
                restClient,
                tokenClients.getIfAvailable(),
                properties,
                objectMappers.getIfAvailable(ObjectMapper::new)
        );
    }

    @Bean("tianjiSiAgentFlowFactory")
    AgentFlowFactory tianjiSiAgentFlowFactory(ObjectProvider<AgentFlowFactory> existingFactories) {
        AgentFlowFactory existing = existingFactories.getIfAvailable();
        if (existing != null) {
            return existing;
        }
        return new AgentFlowFactory(new SpringAiModelAdapterFactory(), null);
    }

    @Bean("tianjiSiAgentFlowExecutionService")
    TianjiSiAgentFlowExecutionService tianjiSiAgentFlowExecutionService(
            @Qualifier("tianjiSiCatalogHttpClient") TianshuSiCatalogHttpClient tianshuClient,
            @Qualifier("tianjiYaoguangKnowledgeHttpClient") YaoguangKnowledgeHttpClient yaoguangClient,
            @Qualifier("yuhengSpringAiChatModel") YuhengSpringAiChatModel yuhengSpringAiChatModel,
            @Qualifier("tianjiSiAgentFlowFactory") AgentFlowFactory agentFlowFactory,
            ObjectProvider<AgentLedgerService> ledgerProvider,
            TianjiIntegratedRuntimeProperties properties,
            ObjectProvider<ObjectMapper> objectMappers) {
        ChatModel chatModel = yuhengSpringAiChatModel;
        return new TianjiSiAgentFlowExecutionService(
                tianshuClient,
                yaoguangClient,
                chatModel,
                agentFlowFactory,
                ledgerProvider.getIfAvailable(),
                properties,
                objectMappers.getIfAvailable(ObjectMapper::new)
        );
    }
}
