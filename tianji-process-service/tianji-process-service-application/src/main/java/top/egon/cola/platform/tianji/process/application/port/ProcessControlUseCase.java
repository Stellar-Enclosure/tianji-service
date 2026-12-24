package top.egon.cola.platform.tianji.process.application.port;

import top.egon.cola.platform.tianji.contract.orchestration.CancelProcessCommand;
import top.egon.cola.platform.tianji.contract.orchestration.CancelProcessResult;
import top.egon.cola.platform.tianji.contract.orchestration.GetProcessInstanceQuery;
import top.egon.cola.platform.tianji.contract.orchestration.ProcessControlSnapshotDTO;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;

public interface ProcessControlUseCase {
    ProcessControlSnapshotDTO control(ProcessActor actor, GetProcessInstanceQuery query);
    CancelProcessResult cancel(ProcessActor actor, CancelProcessCommand command);
}
