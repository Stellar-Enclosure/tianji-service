package top.egon.cola.platform.tianji.process.application.port;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import top.egon.cola.platform.tianji.contract.orchestration.GetProcessStartReceiptQuery;
import top.egon.cola.platform.tianji.contract.orchestration.ListProcessInstancesByCorrelationQuery;
import top.egon.cola.platform.tianji.contract.orchestration.ProcessInstanceCorrelationPageDTO;
import top.egon.cola.platform.tianji.contract.orchestration.ProcessStartReceiptDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AutomationInstanceDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AutomationStartCommand;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;

import java.time.Instant;
import java.util.Map;

public interface ProcessExecutionUseCase {
    AutomationInstanceDTO startAutomation(@NotNull ProcessActor actor, @NotNull @Valid AutomationStartCommand command);
    AutomationInstanceDTO observeAutomation(@NotNull ProcessActor actor, @NotNull String instanceId, @NotNull AutomationObservationPermitVO permit);
    Snapshot start(ProcessActor actor, StartCommand command);
    Snapshot get(ProcessActor actor, String instanceId);
    ProcessInstanceCorrelationPageDTO listByCorrelation(ProcessActor actor, ListProcessInstancesByCorrelationQuery query);
    ProcessStartReceiptDTO getStartReceipt(ProcessActor actor, GetProcessStartReceiptQuery query);

    public record AutomationObservationPermitVO(boolean ownerRead, boolean observe, boolean dataRead,
                                                boolean diagnosticRead, boolean cancel, boolean dataReadOwnerOnly) {
        public AutomationObservationPermitVO(boolean ownerRead, boolean observe, boolean dataRead,
                                             boolean diagnosticRead, boolean cancel) {
            this(ownerRead, observe, dataRead, diagnosticRead, cancel, false);
        }
    }

    public enum State { ACTIVE, SUSPENDED, COMPLETED, CANCELLED }

    public record StartCommand(String releaseKey, String definitionKey, String businessKey, String commandId,
                               String correlationId, Map<String, Object> variables) {
        public StartCommand {
            if (releaseKey == null || !releaseKey.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")) throw invalid();
            variables = checkedStartVariables(definitionKey, businessKey, commandId, correlationId, variables);
        }
    }

    public record Snapshot(String instanceId, String releaseKey, String definitionKey, String businessKey,
                           String correlationId, State state, Instant submittedAt, Instant finishedAt) { }

    static Map<String, Object> checkedStartVariables(String definitionKey, String businessKey, String commandId,
                                                     String correlationId, Map<String, Object> variables) {
        if (definitionKey == null || !definitionKey.matches("[A-Za-z_][A-Za-z0-9_.-]{0,127}")
                || !validStartId(businessKey, 255) || commandId == null || !commandId.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")
                || correlationId == null || !correlationId.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")
                || variables == null) throw invalid();
        try { return Map.copyOf(variables); }
        catch (RuntimeException failure) { throw invalid(); }
    }

    private static boolean validStartId(String value, int max) {
        if (value == null || value.isBlank() || value.length() > max || !value.equals(value.trim())) return false;
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (character < 32 || character == 127 || Character.isLowSurrogate(character)
                    || Character.isHighSurrogate(character)
                    && (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(++i)))) return false;
        }
        return true;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Process request is invalid");
    }
}
