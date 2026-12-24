package top.egon.cola.platform.tianji.process.application.port;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import top.egon.cola.platform.tianji.contract.orchestration.automation.activation.ActivationCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.activation.ActivationPageDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.activation.AutomationActivationDTO;
import top.egon.cola.platform.tianji.process.common.constant.ProcessDraftPatterns;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;

public interface AutomationActivationUseCase {
    AutomationActivationDTO activate(@NotNull ProcessActor actor,
                                     @NotNull @Pattern(regexp = ProcessDraftPatterns.DEFINITION_KEY) String definitionKey,
                                     @NotNull @Valid ActivationCommand command);
    ActivationPageDTO list(@NotNull ProcessActor actor,
                           @NotNull @Pattern(regexp = ProcessDraftPatterns.DEFINITION_KEY) String definitionKey,
                           @Pattern(regexp = ProcessDraftPatterns.COMMAND_ID) String commandId,
                           @Min(1) Integer limit,
                           @Size(min = 1, max = 2048) String cursor);
}
