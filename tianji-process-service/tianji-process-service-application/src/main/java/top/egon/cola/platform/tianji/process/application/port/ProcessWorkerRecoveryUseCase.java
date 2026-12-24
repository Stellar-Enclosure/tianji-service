package top.egon.cola.platform.tianji.process.application.port;

import top.egon.cola.platform.tianji.contract.orchestration.GetProcessInstanceQuery;
import top.egon.cola.platform.tianji.contract.orchestration.ProcessWorkerFailuresDTO;
import top.egon.cola.platform.tianji.contract.orchestration.RecoverProcessWorkerCommand;
import top.egon.cola.platform.tianji.contract.orchestration.RecoverProcessWorkerResult;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;

public interface ProcessWorkerRecoveryUseCase {
    ProcessWorkerFailuresDTO workerFailures(ProcessActor actor, GetProcessInstanceQuery query);
    RecoverProcessWorkerResult recoverWorker(ProcessActor actor, RecoverProcessWorkerCommand command);
}
