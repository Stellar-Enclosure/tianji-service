package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.agent.domain.memory.MemoryOperationContext;
import top.egon.cola.platform.tianji.contract.memory.CancelMemoryPreferenceIntentCommand;
import top.egon.cola.platform.tianji.contract.memory.GetMemoryPreferenceIntentQuery;
import top.egon.cola.platform.tianji.contract.memory.MemoryPreferenceIntentCancellationDTO;
import top.egon.cola.platform.tianji.contract.memory.MemoryPreferenceIntentStatusDTO;

public interface MemoryPreferenceIntentUseCase {
    MemoryPreferenceIntentStatusDTO status(MemoryOperationContext context, GetMemoryPreferenceIntentQuery query);
    MemoryPreferenceIntentCancellationDTO cancel(MemoryOperationContext context, CancelMemoryPreferenceIntentCommand command);
}
