package top.egon.cola.platform.tianji.process.application.port;

import jakarta.validation.Valid;
import top.egon.cola.platform.tianji.contract.orchestration.AcquireWorkerTaskCommand;
import top.egon.cola.platform.tianji.contract.orchestration.AcquireWorkerTaskResult;
import top.egon.cola.platform.tianji.contract.orchestration.CompleteWorkerTaskCommand;
import top.egon.cola.platform.tianji.contract.orchestration.FailWorkerTaskCommand;
import top.egon.cola.platform.tianji.contract.orchestration.WorkerReceiptDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.worker.AutomationWorkerAcquireCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.worker.AutomationWorkerAcquireDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.worker.AutomationWorkerCompletionCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.worker.AutomationWorkerFailureCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.worker.AutomationWorkerReportDTO;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;

public interface WorkerTaskUseCase {
    AcquireWorkerTaskResult acquire(ProcessActor actor, AcquireWorkerTaskCommand command);
    WorkerReceiptDTO complete(ProcessActor actor, CompleteWorkerTaskCommand command);
    WorkerReceiptDTO fail(ProcessActor actor, FailWorkerTaskCommand command);
    AutomationWorkerAcquireDTO acquireAutomation(ProcessActor actor, @Valid AutomationWorkerAcquireCommand command);
    AutomationWorkerReportDTO completeAutomation(ProcessActor actor, @Valid AutomationWorkerCompletionCommand command);
    AutomationWorkerReportDTO failAutomation(ProcessActor actor, @Valid AutomationWorkerFailureCommand command);
}
