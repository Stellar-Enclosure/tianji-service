package top.egon.cola.platform.tianji.process.application.port;

import top.egon.cola.platform.tianji.contract.orchestration.ActOnPlanItemCommand;
import top.egon.cola.platform.tianji.contract.orchestration.CaseInstanceDTO;
import top.egon.cola.platform.tianji.contract.orchestration.CaseOperationResult;
import top.egon.cola.platform.tianji.contract.orchestration.StartCaseCommand;
import top.egon.cola.platform.tianji.process.common.identity.CaseContext;
import top.egon.cola.platform.tianji.process.domain.execution.CaseQueryService;

public interface CaseExecutionUseCase extends CaseQueryService {
    CaseInstanceDTO start(CaseContext context, StartCaseCommand command);
    CaseOperationResult actOnPlanItem(CaseContext context, ActOnPlanItemCommand command);
}
