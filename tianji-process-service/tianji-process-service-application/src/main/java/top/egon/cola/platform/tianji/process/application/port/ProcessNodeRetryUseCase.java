package top.egon.cola.platform.tianji.process.application.port;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import top.egon.cola.platform.tianji.contract.orchestration.automation.NodeRetryCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.NodeRetryResultDTO;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;
import top.egon.cola.platform.tianji.process.domain.execution.AutomationInstanceBindingBO;
import top.egon.cola.platform.tianji.process.domain.execution.ProcessNodeExecutionBO;

import java.time.Instant;
import java.util.function.Supplier;

public interface ProcessNodeRetryUseCase {
    NodeRetryResultDTO retry(@NotNull ProcessActor actor, String instanceId, @NotNull @Valid NodeRetryCommand command,
                             @NotNull Supplier<Instant> refreshAuthorization);
    boolean canOfferRetry(ProcessActor actor, AutomationInstanceBindingBO binding, ProcessNodeExecutionBO row, Instant now);

    @FunctionalInterface
    interface NodeRetryAuthorization {
        Instant authorize(ProcessActor actor);
    }
}
