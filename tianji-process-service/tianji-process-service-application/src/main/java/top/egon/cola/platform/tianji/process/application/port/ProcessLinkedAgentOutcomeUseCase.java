package top.egon.cola.platform.tianji.process.application.port;

import top.egon.cola.platform.tianji.contract.orchestration.GetProcessAgentOutcomesQuery;
import top.egon.cola.platform.tianji.contract.orchestration.ProcessAgentOutcomePageDTO;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;

public interface ProcessLinkedAgentOutcomeUseCase {
    ProcessAgentOutcomePageDTO list(ProcessActor actor, GetProcessAgentOutcomesQuery query);
}
