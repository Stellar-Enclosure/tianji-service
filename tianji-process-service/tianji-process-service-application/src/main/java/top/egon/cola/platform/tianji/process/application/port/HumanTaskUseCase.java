package top.egon.cola.platform.tianji.process.application.port;

import jakarta.validation.Valid;
import top.egon.cola.platform.tianji.contract.orchestration.ClaimHumanTaskCommand;
import top.egon.cola.platform.tianji.contract.orchestration.CompleteHumanTaskCommand;
import top.egon.cola.platform.tianji.contract.orchestration.GetHumanTaskQuery;
import top.egon.cola.platform.tianji.contract.orchestration.HumanTaskActionReceiptDTO;
import top.egon.cola.platform.tianji.contract.orchestration.HumanTaskDTO;
import top.egon.cola.platform.tianji.contract.orchestration.HumanTaskPageDTO;
import top.egon.cola.platform.tianji.contract.orchestration.ListHumanTasksQuery;
import top.egon.cola.platform.tianji.contract.orchestration.TransferHumanTaskCommand;
import top.egon.cola.platform.tianji.contract.orchestration.UnclaimHumanTaskCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.CompleteEngineHumanTaskCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.EngineHumanTaskCompletionDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.EngineHumanTaskDTO;
import top.egon.cola.platform.tianji.process.common.identity.HumanTaskContext;

public interface HumanTaskUseCase {
    EngineHumanTaskDTO observeAction(HumanTaskContext context, String taskId);
    EngineHumanTaskCompletionDTO completeAction(HumanTaskContext context, String taskId, @Valid CompleteEngineHumanTaskCommand command);
    HumanTaskDTO get(HumanTaskContext context, GetHumanTaskQuery query);
    HumanTaskPageDTO query(HumanTaskContext context, ListHumanTasksQuery query);
    HumanTaskActionReceiptDTO claim(HumanTaskContext context, ClaimHumanTaskCommand command);
    HumanTaskActionReceiptDTO unclaim(HumanTaskContext context, UnclaimHumanTaskCommand command);
    HumanTaskActionReceiptDTO transfer(HumanTaskContext context, TransferHumanTaskCommand command);
    HumanTaskActionReceiptDTO complete(HumanTaskContext context, CompleteHumanTaskCommand command);
}
