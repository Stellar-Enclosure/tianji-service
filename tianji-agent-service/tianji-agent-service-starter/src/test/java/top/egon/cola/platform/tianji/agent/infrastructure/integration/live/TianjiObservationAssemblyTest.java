package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.boot.jackson2.autoconfigure.Jackson2AutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import top.egon.cola.component.common.core.validation.ValidationUtils;
import top.egon.cola.component.dtp.config.DynamicThreadPoolAutoConfig;
import top.egon.cola.component.dtp.domain.IDynamicThreadPoolService;
import top.egon.cola.component.dtp.registry.IRegistry;
import top.egon.cola.component.llmclient.adapter.YuhengSpringAiChatModel;
import top.egon.cola.component.outbox.api.TransactionalOutbox;
import top.egon.cola.component.outbox.autoconfigure.OutboxStateMachineAutoConfiguration;
import top.egon.cola.component.outbox.autoconfigure.OutboxStateMachineProperties;
import top.egon.cola.component.outbox.autoconfigure.OutboxJdbcAutoConfiguration;
import top.egon.cola.component.outbox.autoconfigure.TransactionalOutboxAutoConfiguration;
import top.egon.cola.component.outbox.autoconfigure.TransactionalOutboxProperties;
import top.egon.cola.component.outbox.delivery.DeliveryHandlerRegistry;
import top.egon.cola.component.outbox.store.OutboxStore;
import top.egon.cola.component.outbox.transaction.OutboxAfterCommitBuffer;
import top.egon.cola.platform.tianji.agent.application.run.AgentRuntimeObservation;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.memory.MemoryIndexDeliveryHandler;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.memory.OutboxMemoryIndexPublication;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.memory.TianjiMemoryConfiguration;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.process.AgentResultDeliveryHandler;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.process.OutboxAgentTerminalEventPublisher;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.process.TianjiAgentResultDeliveryConfiguration;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.process.TianjiAgentTerminalOutboxConfiguration;
import top.egon.cola.platform.tianji.client.HttpAgentResultClient;
import top.egon.cola.platform.tianquan.auth.starter.TianquanClientCredentialsClient;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Local Spring assembly with the actual application profile properties, Boot Jackson 2 and
 * the component Outbox registry. Only IO boundaries are fixtures; no remote environment is read.
 */
public class TianjiObservationAssemblyTest {
    private static final String ENDPOINT = "http://127.0.0.1:18099/api/v1/tianxuan/agent-observations/events";
    private static final Map<String, Object> ENABLED_ENV = Map.of(
            "TIANJI_AGENT_OUTBOX_ENABLED", "true", "TIANJI_OBSERVATIONS_ENABLED", "true",
            "TIANJI_CODING_ENABLED", "true", "TIANJI_OBSERVATION_ENDPOINT", ENDPOINT,
            "STELLAR_TIANJI_AGENT_INTEGRATED_RUNTIME_ENABLED", "true");

    @Test
    public void disabledFeaturesKeepTheLegacyJacksonQualifierAndDoNotRegisterObservationBeans() {
        runner("test", Map.of())
                .withBean("jacksonObjectMapper", ObjectMapper.class, ObjectMapper::new)
                .run(context -> {
            assertThat(context).hasNotFailed()
                    .hasSingleBean(ObjectMapper.class)
                    .doesNotHaveBean(TianjiObservationService.class)
                    .doesNotHaveBean(TianjiObservationDeliveryHandler.class)
                    .doesNotHaveBean(TianjiWorkspaceCleanupConfiguration.class)
                    .doesNotHaveBean(AgentRuntimeObservation.class)
                    .doesNotHaveBean(TransactionalOutbox.class);
            assertMapperIdentity(context.getBean(Bindings.QualifierConsumer.class), context.getBean(ObjectMapper.class));
            assertThat(context.getEnvironment().getProperty("stellar.tianji.agent.integrated-runtime.observations-enabled"))
                    .isEqualTo("false");
        });
    }

    @Test
    public void testAndK8sProfilesBindEnvironmentFallbacksAndAssembleTheWholeIntegratedAgent() {
        assertEnabled(runner("test,k8s", ENABLED_ENV));
    }

    @Test
    public void enabledDtpAndOutboxResolveOneValidationFacadeInTheDeployedProfile() {
        runner("k8s", ENABLED_ENV)
                .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class, DynamicThreadPoolAutoConfig.class))
                .withPropertyValues("egon.cola.component.dtp.enabled=true",
                        "egon.cola.component.dtp.registry.type=fixture",
                        "egon.cola.component.transactional-outbox.polling.enabled=true",
                        "egon.cola.component.transactional-outbox.cleanup.enabled=true")
                .withBean("redisRegistry", IRegistry.class, () -> mock(IRegistry.class))
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(ValidationUtils.class)
                            .hasSingleBean(IDynamicThreadPoolService.class).hasSingleBean(TransactionalOutbox.class)
                            .hasBean("threadPoolDataReportJob").hasBean("egonColaValidationUtils");
                });
    }

    @Test
    public void aProvidedJacksonMapperIsReusedWithoutCreatingASecondMapper() {
        ObjectMapper existing = new ObjectMapper().findAndRegisterModules();
        runner("test,k8s", ENABLED_ENV)
                .withBean("jacksonObjectMapper", ObjectMapper.class, () -> existing)
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(ObjectMapper.class)
                            .hasSingleBean(TianjiObservationService.class).hasSingleBean(TransactionalOutbox.class);
                    assertThat(context.getBean(ObjectMapper.class)).isSameAs(existing);
                    assertMapperIdentity(context.getBean(Bindings.QualifierConsumer.class), existing);
                });
    }

    @Test
    public void existingResultAndMemoryHandlersAndObserverShareOneRealOutboxRegistry() {
        var owner = TrustedAgentActor.verified(73L, TrustedAgentActor.SubjectType.SERVICE,
                "fixture-agent", "https://issuer.example.test/73");
        var client = mock(HttpAgentResultClient.class);
        when(client.timeout()).thenReturn(Duration.ofSeconds(5));
        var result = new AgentResultDeliveryHandler(() -> { throw new AssertionError("No ledger IO during assembly"); },
                List.of(new AgentResultDeliveryHandler.Route("fixture-process", "fixture-source", owner,
                        client)), Clock.systemUTC());
        var memory = new MemoryIndexDeliveryHandler(() -> { throw new AssertionError("No memory IO during assembly"); },
                Clock.systemUTC());
        runner("test,k8s", ENABLED_ENV)
                .withBean("fixtureResultDeliveryHandler", AgentResultDeliveryHandler.class, () -> result)
                .withBean("fixtureMemoryDeliveryHandler", MemoryIndexDeliveryHandler.class, () -> memory)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var registry = context.getBean(DeliveryHandlerRegistry.class);
                    var observation = context.getBean(TianjiObservationDeliveryHandler.class);
                    assertThat(registry.channels()).contains(TianjiOutboxObservationWriter.CHANNEL,
                            OutboxAgentTerminalEventPublisher.CHANNEL, OutboxMemoryIndexPublication.CHANNEL);
                    assertThat(registry.required(OutboxAgentTerminalEventPublisher.CHANNEL)).isSameAs(result);
                    assertThat(registry.required(OutboxMemoryIndexPublication.CHANNEL)).isSameAs(memory);
                    assertThat(registry.required(TianjiOutboxObservationWriter.CHANNEL)).isSameAs(observation);
                    result.validateDestination("fixture-process");
                    memory.validateDestination(OutboxMemoryIndexPublication.DESTINATION);
                    observation.validateDestination(TianjiOutboxObservationWriter.DESTINATION);
                    assertThatThrownBy(() -> result.validateDestination(TianjiOutboxObservationWriter.DESTINATION))
                            .isInstanceOf(IllegalArgumentException.class);
                    assertThatThrownBy(() -> memory.validateDestination(TianjiOutboxObservationWriter.DESTINATION))
                            .isInstanceOf(IllegalArgumentException.class);
                });
    }

    @Test
    public void observationEnabledWithoutOutboxFailsBeforeServingAgentRequests() {
        runner("test,k8s", Map.of("TIANJI_OBSERVATIONS_ENABLED", "true",
                        "STELLAR_TIANJI_AGENT_INTEGRATED_RUNTIME_ENABLED", "true",
                        "TIANJI_OBSERVATION_ENDPOINT", ENDPOINT))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining("TransactionalOutbox");
                });
    }

    private static void assertEnabled(ApplicationContextRunner runner) {
        runner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(ObjectMapper.class)
                    .hasSingleBean(TransactionalOutbox.class)
                    .hasSingleBean(TianjiObservationService.class)
                    .hasSingleBean(TianjiObservationDeliveryHandler.class)
                    .hasSingleBean(TianjiSiAgentFlowExecutionService.class)
                    .hasSingleBean(TianjiSiAgentChatService.class)
                    .hasSingleBean(TianjiWorkspaceCleanupConfiguration.class)
                    .hasSingleBean(AgentRuntimeObservation.class);
            assertMapperIdentity(context.getBean(Bindings.QualifierConsumer.class), context.getBean(ObjectMapper.class));
            var properties = context.getBean(TianjiIntegratedRuntimeProperties.class);
            assertThat(properties.isEnabled()).isTrue();
            assertThat(properties.isCodingEnabled()).isTrue();
            assertThat(properties.isObservationsEnabled()).isTrue();
            assertThat(properties.getObservationEndpoint().toString()).isEqualTo(ENDPOINT);
            assertThat(context.getEnvironment().getActiveProfiles()).containsExactly("test", "k8s");
            assertThat(context.getEnvironment().getProperty("spring.http.converters.preferred-json-mapper")).isEqualTo("jackson2");
            var lifecycle = context.getBean(OutboxStateMachineProperties.class);
            assertThat(lifecycle.getExecutionTimeout()).isEqualTo(Duration.ofSeconds(3));
            assertThat(lifecycle.getClaimEvaluationTimeout()).isEqualTo(Duration.ofSeconds(5));
            var outbox = context.getBean(TransactionalOutboxProperties.class);
            assertThat(lifecycle.getClaimEvaluationTimeout()).isLessThan(outbox.getDelivery().getLeaseDuration());
            assertThat(outbox.getStorage().isValidateSchema()).isTrue();
            assertThat(outbox.getStorage().getJdbc().getSchema()).isEqualTo("tianji_agent");
            assertThat(outbox.getDispatch().getMode()).isEqualTo(TransactionalOutboxProperties.DispatchMode.LEGACY);
            assertThat(context.getBean(DeliveryHandlerRegistry.class).required(TianjiOutboxObservationWriter.CHANNEL))
                    .isSameAs(context.getBean(TianjiObservationDeliveryHandler.class));
            verifyNoInteractions(context.getBean(TianquanClientCredentialsClient.class),
                    context.getBean("yuhengSpringAiChatModel", YuhengSpringAiChatModel.class));
        });
    }

    private static void assertMapperIdentity(Bindings.QualifierConsumer legacy, ObjectMapper mapper) {
        assertThat(legacy.mapper()).isSameAs(mapper);
    }

    private static ApplicationContextRunner runner(String profiles, Map<String, Object> environment) {
        var source = mock(DataSource.class);
        return new ApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().getPropertySources().replace(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, environment)))
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(Jackson2AutoConfiguration.class,
                        TransactionalOutboxAutoConfiguration.class, OutboxJdbcAutoConfiguration.class,
                        OutboxStateMachineAutoConfiguration.class))
                .withUserConfiguration(Bindings.class, TianjiObservationConfiguration.class,
                        TianjiIntegratedRuntimeConfiguration.class, TianjiRuntimeObservationConfiguration.class,
                        TianjiWorkspaceCleanupConfiguration.class, TianjiMemoryConfiguration.class,
                        TianjiAgentTerminalOutboxConfiguration.class, TianjiAgentResultDeliveryConfiguration.class)
                .withBean("dataSource", DataSource.class, () -> source)
                .withBean("transactionManager", PlatformTransactionManager.class, () -> new DataSourceTransactionManager(source))
                .withBean("outboxStore", OutboxStore.class, () -> mock(OutboxStore.class))
                .withBean(OutboxAfterCommitBuffer.class, () -> mock(OutboxAfterCommitBuffer.class))
                .withBean(TianquanClientCredentialsClient.class, () -> mock(TianquanClientCredentialsClient.class))
                .withBean("yuhengSpringAiChatModel", YuhengSpringAiChatModel.class, () -> mock(YuhengSpringAiChatModel.class))
                .withPropertyValues("spring.config.location=classpath:/", "spring.profiles.active=" + profiles,
                        "egon.cola.component.transactional-outbox.polling.enabled=false",
                        "egon.cola.component.transactional-outbox.cleanup.enabled=false",
                        "egon.cola.component.transactional-outbox.annotation.enabled=false",
                        "stellar.tianji.agent.integrated-runtime.storage-mode=INLINE",
                        "stellar.tianji.agent.integrated-runtime.tianshu-base-url=http://127.0.0.1:18099",
                        "stellar.tianji.agent.integrated-runtime.yaoguang-base-url=http://127.0.0.1:18099",
                        "stellar.tianji.agent.integrated-runtime.yuheng-model-base-url=http://127.0.0.1:18099",
                        "stellar.tianji.agent.integrated-runtime.mcp-base-url=http://127.0.0.1:18099",
                        "stellar.tianji.agent.integrated-runtime.sandbox-base-url=http://127.0.0.1:18099");
    }

    public static class Bindings {
        @Bean
        QualifierConsumer legacyConsumer(@Qualifier("jacksonObjectMapper") ObjectMapper mapper) {
            return new QualifierConsumer(mapper);
        }
        record QualifierConsumer(ObjectMapper mapper) { }
    }
}
