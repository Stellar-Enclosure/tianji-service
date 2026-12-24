package top.egon.cola.platform.tianji.process.application.port;

import jakarta.validation.constraints.NotNull;
import top.egon.cola.platform.tianji.process.domain.execution.AutomationInstanceBindingBO;

import java.util.Optional;

public interface ProcessInstanceBindingQueryPort {
    Optional<AutomationInstanceBindingBO> find(long tenantId, @NotNull String instanceId);
}
