package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import top.egon.cola.platform.tianji.agent.application.run.AgentRuntimeObservation;

/** The governed runtime remains observation-free unless the existing outbox observation feature is enabled. */
@Configuration(value = "tianjiRuntimeObservationConfiguration", proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "stellar.tianji.agent.integrated-runtime",
        name = {"enabled", "observations-enabled"}, havingValue = "true")
public class TianjiRuntimeObservationConfiguration {

    @Bean("tianjiRuntimeObservation")
    AgentRuntimeObservation tianjiRuntimeObservation(TianjiObservationService service) {
        return new TianjiRuntimeObservationBridge(service);
    }
}
