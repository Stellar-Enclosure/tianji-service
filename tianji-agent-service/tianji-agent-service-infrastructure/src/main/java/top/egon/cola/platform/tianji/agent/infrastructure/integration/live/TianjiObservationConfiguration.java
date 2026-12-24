package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.validation.Validator;
import top.egon.cola.component.common.core.validation.ValidationUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.support.TransactionTemplate;
import top.egon.cola.component.outbox.api.TransactionalOutbox;
import top.egon.cola.component.outbox.autoconfigure.OutboxInfrastructure;
import top.egon.cola.platform.tianquan.auth.starter.TianquanClientCredentialsClient;

import java.net.URI;

@Configuration(value = "tianjiObservationConfiguration", proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "stellar.tianji.agent.integrated-runtime",
        name = {"enabled", "observations-enabled"}, havingValue = "true")
public class TianjiObservationConfiguration {
    // DTP looks up ValidationUtils by type. Outbox looks up its canonical name. Register the
    // same Common facade before either starter evaluates its fallback in the deployed profile.
    @Bean("egonColaValidationUtils")
    @ConditionalOnMissingBean(ValidationUtils.class)
    @ConditionalOnProperty(prefix = "egon.cola.component.dtp", name = "enabled", havingValue = "true")
    ValidationUtils sharedValidationUtils(Validator validator) {
        return new ValidationUtils(validator);
    }

    @Bean({"tianjiObservationObjectMapper", "jacksonObjectMapper"})
    @ConditionalOnMissingBean(ObjectMapper.class)
    ObjectMapper tianjiObservationObjectMapper() {
        return new ObjectMapper().findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS);
    }

    @Bean("tianjiObservationDeliveryHandler")
    TianjiObservationDeliveryHandler tianjiObservationDeliveryHandler(
            TianquanClientCredentialsClient identity, TianjiIntegratedRuntimeProperties properties) {
        URI endpoint = properties.getObservationEndpoint();
        if (endpoint == null || endpoint.getHost() == null || endpoint.getUserInfo() != null
                || endpoint.getQuery() != null || endpoint.getFragment() != null
                || !"/api/v1/tianxuan/agent-observations/events".equals(endpoint.getPath())
                || !("https".equals(endpoint.getScheme()) || ("http".equals(endpoint.getScheme())
                && (endpoint.getHost().equals("tianxuan-service.ziwei-test.svc.cluster.local")
                || endpoint.getHost().equals("127.0.0.1") || endpoint.getHost().equals("localhost"))))) {
            throw new IllegalStateException("TIANJI_AGENT_OBSERVATION_ENDPOINT_INVALID");
        }
        return new TianjiObservationDeliveryHandler(identity, endpoint);
    }

    @Bean("tianjiObservationService")
    TianjiObservationService tianjiObservationService(TransactionalOutbox outbox, OutboxInfrastructure infrastructure,
                                                       ObjectMapper mapper) {
        var writer = new TianjiOutboxObservationWriter(outbox, new TransactionTemplate(infrastructure.transactionManager()));
        return new TianjiObservationService(mapper, writer);
    }
}
