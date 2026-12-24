package top.egon.cola.platform.tianji.process.application.port;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import top.egon.cola.platform.tianji.contract.orchestration.automation.ProcessEventCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.ProcessEventReceiptDTO;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;

import java.util.function.Predicate;

public interface ProcessEventUseCase {
    ProcessEventReceiptDTO receive(@NotNull ProcessActor producer, @NotNull @Valid ProcessEventCommand submitted);
    ProcessEventReceiptDTO observe(@NotNull ProcessActor actor, @NotNull String receiptId, @NotNull Predicate<String> instanceObserver);
}
