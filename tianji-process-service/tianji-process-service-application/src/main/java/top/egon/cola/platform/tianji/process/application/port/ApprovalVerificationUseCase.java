package top.egon.cola.platform.tianji.process.application.port;

import top.egon.cola.platform.tianji.contract.orchestration.VerifiedApprovalDTO;
import top.egon.cola.platform.tianji.contract.orchestration.VerifyApprovalQuery;
import top.egon.cola.platform.tianji.process.common.identity.ApprovalVerificationContext;

public interface ApprovalVerificationUseCase {
    VerifiedApprovalDTO verify(ApprovalVerificationContext context, VerifyApprovalQuery query);
}
