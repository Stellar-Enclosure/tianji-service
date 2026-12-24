package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;
import top.egon.cola.component.agentflow.runtime.AgentFlowFactory;
import top.egon.cola.component.agentflow.runtime.SpringAiModelAdapterFactory;
import top.egon.cola.component.llmclient.adapter.YuhengSpringAiChatModel;
import top.egon.cola.component.llmclient.adapter.YuhengSpringAiEmbeddingModel;
import top.egon.cola.component.llmclient.auth.YuhengServiceTokenInterceptor;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentLedgerService;
import top.egon.cola.platform.tianquan.auth.starter.TianquanClientCredentialsClient;

import javax.sql.DataSource;
import java.time.Duration;

/**
 * Wires Tianji Agent Server's live integration with Yuheng LLM Gateway ({@code llm-client-starter}),
 * Google ADK ({@code agent-flow-starter}), Tianshu SI Catalog, and Yaoguang Hybrid RAG.
 */
@Configuration(value = "tianjiIntegratedRuntimeConfiguration", proxyBeanMethods = false)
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

    @Bean("tianjiYuhengCapabilitiesHttpClient")
    YuhengCapabilitiesHttpClient tianjiYuhengCapabilitiesHttpClient(
            @Qualifier("tianjiIntegratedRestClient") RestClient restClient,
            ObjectProvider<TianquanClientCredentialsClient> tokenClients,
            TianjiIntegratedRuntimeProperties properties,
            ObjectProvider<ObjectMapper> objectMappers) {
        return new YuhengCapabilitiesHttpClient(
                restClient,
                tokenClients.getIfAvailable(),
                properties,
                objectMappers.getIfAvailable(ObjectMapper::new)
        );
    }

    @Bean("tianjiKataSandboxHttpClient")
    TianjiKataSandboxHttpClient tianjiKataSandboxHttpClient(
            @Qualifier("tianjiIntegratedRestClient") RestClient restClient,
            TianjiIntegratedRuntimeProperties properties,
            ObjectProvider<ObjectMapper> objectMappers) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        // The Runner can queue for 15 seconds ahead of a bounded 60-second execution.
        factory.setReadTimeout(Duration.ofSeconds(80));
        return new TianjiKataSandboxHttpClient(
                restClient.mutate().requestFactory(factory).build(),
                properties,
                objectMappers.getIfAvailable(ObjectMapper::new)
        );
    }

    @Bean("tianjiAgentObjectStorageService")
    TianjiAgentObjectStorageService tianjiAgentObjectStorageService(
            @Qualifier("dataSource") ObjectProvider<DataSource> primaryDataSource,
            ObjectProvider<DataSource> fallbackDataSources,
            TianjiIntegratedRuntimeProperties properties,
            @Qualifier("tianjiYaoguangKnowledgeHttpClient") YaoguangKnowledgeHttpClient yaoguangClient,
            @Qualifier("tianjiYuhengCapabilitiesHttpClient") YuhengCapabilitiesHttpClient yuhengCapabilitiesClient,
            ObjectProvider<ObjectMapper> objectMappers) {
        DataSource dataSource = primaryDataSource.getIfAvailable(fallbackDataSources::getIfUnique);
        JdbcTemplate jdbcTemplate = dataSource != null ? new JdbcTemplate(dataSource) : null;
        return new TianjiAgentObjectStorageService(
                jdbcTemplate,
                properties,
                yaoguangClient,
                yuhengCapabilitiesClient,
                objectMappers.getIfAvailable(ObjectMapper::new)
        );
    }

    @Bean("tianjiExtensionOnboardingService")
    TianjiExtensionOnboardingService tianjiExtensionOnboardingService(
            @Qualifier("tianjiSiCatalogHttpClient") TianshuSiCatalogHttpClient tianshuClient,
            TianjiIntegratedRuntimeProperties properties,
            ObjectProvider<ObjectMapper> objectMappers) {
        return new TianjiExtensionOnboardingService(
                tianshuClient,
                properties,
                objectMappers.getIfAvailable(ObjectMapper::new)
        );
    }

    @Bean("tianjiSiAgentFlowFactory")
    AgentFlowFactory tianjiSiAgentFlowFactory() {
        return new AgentFlowFactory(new SpringAiModelAdapterFactory(), null);
    }

    @Bean("tianjiContextObservabilityMetrics")
    TianjiContextObservabilityMetrics tianjiContextObservabilityMetrics(
            ObjectProvider<MeterRegistry> meterRegistries,
            ObjectProvider<Tracer> tracers) {
        return new TianjiContextObservabilityMetrics(
                meterRegistries.getIfAvailable(),
                tracers.getIfAvailable());
    }

    @Bean("tianjiTurnContextAssembler")
    TianjiTurnContextAssembler tianjiTurnContextAssembler(ObjectProvider<ObjectMapper> objectMappers) {
        return new TianjiTurnContextAssembler(objectMappers.getIfAvailable(ObjectMapper::new));
    }

    @Bean("tianjiContextContentCryptoService")
    TianjiContextContentCryptoService tianjiContextContentCryptoService(
            TianjiIntegratedRuntimeProperties properties,
            ObjectProvider<ObjectMapper> objectMappers) {
        return new TianjiContextContentCryptoService(
                properties,
                objectMappers.getIfAvailable(ObjectMapper::new));
    }

    @Bean("tianjiTurnContextManifestRepository")
    TianjiTurnContextManifestRepository tianjiTurnContextManifestRepository(
            @Qualifier("dataSource") ObjectProvider<DataSource> primaryDataSource,
            ObjectProvider<DataSource> fallbackDataSources,
            ObjectProvider<ObjectMapper> objectMappers) {
        DataSource dataSource = primaryDataSource.getIfAvailable(fallbackDataSources::getIfUnique);
        JdbcTemplate jdbcTemplate = dataSource != null ? new JdbcTemplate(dataSource) : null;
        return new TianjiTurnContextManifestRepository(jdbcTemplate, objectMappers.getIfAvailable(ObjectMapper::new));
    }

    @Bean("tianjiTurnContextService")
    TianjiTurnContextService tianjiTurnContextService(
            @Qualifier("tianjiTurnContextManifestRepository") TianjiTurnContextManifestRepository manifestRepository,
            @Qualifier("tianjiAgentObjectStorageService") TianjiAgentObjectStorageService storageService,
            @Qualifier("tianjiContextContentCryptoService") TianjiContextContentCryptoService cryptoService,
            @Qualifier("tianjiContextObservabilityMetrics") TianjiContextObservabilityMetrics contextMetrics,
            TianjiIntegratedRuntimeProperties properties) {
        return new TianjiTurnContextService(
                manifestRepository,
                storageService,
                cryptoService,
                contextMetrics,
                properties.isContextRetentionCleanupEnabled());
    }

    @Bean("tianjiSiAgentChatRepository")
    TianjiSiAgentChatRepository tianjiSiAgentChatRepository(
            @Qualifier("dataSource") ObjectProvider<DataSource> primaryDataSource,
            ObjectProvider<DataSource> fallbackDataSources,
            ObjectProvider<ObjectMapper> objectMappers) {
        DataSource dataSource = primaryDataSource.getIfAvailable(fallbackDataSources::getIfUnique);
        JdbcTemplate jdbcTemplate = dataSource != null ? new JdbcTemplate(dataSource) : null;
        return new TianjiSiAgentChatRepository(jdbcTemplate, objectMappers.getIfAvailable(ObjectMapper::new));
    }

    @Bean("tianjiConversationCompactionService")
    TianjiConversationCompactionService tianjiConversationCompactionService(
            @Qualifier("tianjiSiCatalogHttpClient") TianshuSiCatalogHttpClient tianshuClient,
            @Qualifier("yuhengSpringAiChatModel") YuhengSpringAiChatModel yuhengSpringAiChatModel,
            @Qualifier("tianjiTurnContextAssembler") TianjiTurnContextAssembler contextAssembler,
            @Qualifier("tianjiSiAgentChatRepository") TianjiSiAgentChatRepository chatRepository,
            TianjiIntegratedRuntimeProperties properties,
            @Qualifier("tianjiContextObservabilityMetrics") TianjiContextObservabilityMetrics contextMetrics) {
        return new TianjiConversationCompactionService(
                tianshuClient,
                yuhengSpringAiChatModel,
                contextAssembler,
                chatRepository,
                properties,
                contextMetrics);
    }

    @Bean("tianjiLiveMemoryRepository")
    TianjiLiveMemoryRepository tianjiLiveMemoryRepository(
            @Qualifier("dataSource") ObjectProvider<DataSource> primaryDataSource,
            ObjectProvider<DataSource> fallbackDataSources,
            ObjectProvider<ObjectMapper> objectMappers) {
        DataSource dataSource = primaryDataSource.getIfAvailable(fallbackDataSources::getIfUnique);
        return new TianjiLiveMemoryRepository(dataSource, objectMappers.getIfAvailable(ObjectMapper::new));
    }

    @Bean("tianjiLiveMemoryService")
    TianjiLiveMemoryService tianjiLiveMemoryService(
            @Qualifier("tianjiLiveMemoryRepository") TianjiLiveMemoryRepository memoryRepository,
            @Qualifier("tianjiSiCatalogHttpClient") TianshuSiCatalogHttpClient tianshuClient,
            @Qualifier("yuhengSpringAiChatModel") YuhengSpringAiChatModel yuhengSpringAiChatModel,
            ObjectProvider<YuhengSpringAiEmbeddingModel> embeddingModels,
            TianjiIntegratedRuntimeProperties properties,
            @Qualifier("tianjiContextObservabilityMetrics") TianjiContextObservabilityMetrics contextMetrics,
            ObjectProvider<ObjectMapper> objectMappers) {
        return new TianjiLiveMemoryService(
                memoryRepository,
                tianshuClient,
                yuhengSpringAiChatModel,
                embeddingModels.getIfAvailable(),
                properties,
                contextMetrics,
                objectMappers.getIfAvailable(ObjectMapper::new));
    }

    @Bean("tianjiObservabilityAdminService")
    TianjiObservabilityAdminService tianjiObservabilityAdminService(
            @Qualifier("dataSource") ObjectProvider<DataSource> primaryDataSource,
            ObjectProvider<DataSource> fallbackDataSources,
            @Qualifier("tianjiTurnContextManifestRepository") TianjiTurnContextManifestRepository manifestRepository,
            @Qualifier("tianjiLiveMemoryRepository") TianjiLiveMemoryRepository memoryRepository,
            @Qualifier("tianjiLiveMemoryService") TianjiLiveMemoryService memoryService,
            @Qualifier("tianjiAgentObjectStorageService") TianjiAgentObjectStorageService storageService,
            @Qualifier("tianjiContextContentCryptoService") TianjiContextContentCryptoService cryptoService,
            @Qualifier("tianjiContextObservabilityMetrics") TianjiContextObservabilityMetrics contextMetrics) {
        DataSource dataSource = primaryDataSource.getIfAvailable(fallbackDataSources::getIfUnique);
        JdbcTemplate jdbcTemplate = dataSource != null ? new JdbcTemplate(dataSource) : null;
        return new TianjiObservabilityAdminService(
                jdbcTemplate,
                manifestRepository,
                memoryRepository,
                memoryService,
                storageService,
                cryptoService,
                contextMetrics);
    }

    @Bean("tianjiDynamicSecurityPolicyService")
    TianjiDynamicSecurityPolicyService tianjiDynamicSecurityPolicyService(
            TianjiIntegratedRuntimeProperties properties,
            ObjectProvider<ObjectMapper> objectMappers,
            @Qualifier("tianjiChatStreamWalService") TianjiChatStreamWalService streamWalService) {
        return new TianjiDynamicSecurityPolicyService(
                properties.getSecurity(),
                objectMappers.getIfAvailable(ObjectMapper::new),
                streamWalService.sharedRedissonClient());
    }

    @Bean("tianjiSiAgentFlowExecutionService")
    TianjiSiAgentFlowExecutionService tianjiSiAgentFlowExecutionService(
            @Qualifier("tianjiSiCatalogHttpClient") TianshuSiCatalogHttpClient tianshuClient,
            @Qualifier("tianjiYaoguangKnowledgeHttpClient") YaoguangKnowledgeHttpClient yaoguangClient,
            @Qualifier("yuhengSpringAiChatModel") YuhengSpringAiChatModel yuhengSpringAiChatModel,
            @Qualifier("tianjiSiAgentFlowFactory") AgentFlowFactory agentFlowFactory,
            ObjectProvider<AgentLedgerService> ledgerProvider,
            TianjiIntegratedRuntimeProperties properties,
            ObjectProvider<ObjectMapper> objectMappers,
            ObjectProvider<TianquanClientCredentialsClient> tokenClients,
            @Qualifier("tianjiYuhengCapabilitiesHttpClient") YuhengCapabilitiesHttpClient yuhengCapabilitiesClient,
            @Qualifier("tianjiKataSandboxHttpClient") TianjiKataSandboxHttpClient sandboxClient,
            @Qualifier("tianjiAgentObjectStorageService") TianjiAgentObjectStorageService storageService,
            @Qualifier("tianjiExtensionOnboardingService") TianjiExtensionOnboardingService onboardingService,
            ObjectProvider<TianjiObservationService> observations,
            @Qualifier("tianjiTurnContextAssembler") TianjiTurnContextAssembler contextAssembler,
            @Qualifier("tianjiTurnContextService") TianjiTurnContextService turnContextService,
            @Qualifier("tianjiContextObservabilityMetrics") TianjiContextObservabilityMetrics contextMetrics,
            @Qualifier("tianjiConversationCompactionService") TianjiConversationCompactionService compactionService,
            @Qualifier("tianjiLiveMemoryService") TianjiLiveMemoryService liveMemoryService,
            @Qualifier("tianjiDynamicSecurityPolicyService") TianjiDynamicSecurityPolicyService dynamicSecurityPolicyService) {
        ChatModel chatModel = yuhengSpringAiChatModel;
        return new TianjiSiAgentFlowExecutionService(
                tianshuClient,
                yaoguangClient,
                chatModel,
                agentFlowFactory,
                ledgerProvider.getIfAvailable(),
                properties,
                objectMappers.getIfAvailable(ObjectMapper::new),
                tokenClients.getIfAvailable(),
                yuhengCapabilitiesClient,
                sandboxClient,
                storageService,
                onboardingService,
                observations.getIfAvailable(),
                contextAssembler,
                turnContextService,
                contextMetrics
        ).withCompactionService(compactionService)
         .withLiveMemoryService(liveMemoryService)
         .withDynamicSecurityPolicyService(dynamicSecurityPolicyService);
    }

    @Bean("tianjiChatStreamWalService")
    TianjiChatStreamWalService tianjiChatStreamWalService(
            TianjiIntegratedRuntimeProperties properties,
            @Qualifier("tianjiContextObservabilityMetrics") TianjiContextObservabilityMetrics contextMetrics) {
        return new TianjiChatStreamWalService(properties, contextMetrics);
    }

    @Bean("tianjiSiAgentChatService")
    TianjiSiAgentChatService tianjiSiAgentChatService(
            @Qualifier("tianjiSiAgentChatRepository") TianjiSiAgentChatRepository chatRepository,
            @Qualifier("tianjiSiAgentFlowExecutionService") TianjiSiAgentFlowExecutionService executionService,
            @Qualifier("tianjiAgentObjectStorageService") TianjiAgentObjectStorageService storageService,
            TianjiIntegratedRuntimeProperties properties,
            ObjectProvider<ObjectMapper> objectMappers,
            @Qualifier("tianjiConversationCompactionService") TianjiConversationCompactionService compactionService,
            @Qualifier("tianjiChatStreamWalService") TianjiChatStreamWalService streamWalService,
            @Qualifier("tianjiContextObservabilityMetrics") TianjiContextObservabilityMetrics contextMetrics) {
        return new TianjiSiAgentChatService(
                chatRepository,
                executionService,
                storageService,
                properties,
                objectMappers.getIfAvailable(ObjectMapper::new)
        ).withCompactionService(compactionService)
         .withStreamWalService(streamWalService, contextMetrics);
    }
}
