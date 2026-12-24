package top.egon.cola.platform.tianji.process.domain.execution;

import top.egon.cola.platform.tianji.contract.orchestration.CaseInstanceDTO;
import top.egon.cola.platform.tianji.contract.orchestration.CaseInstanceQuery;
import top.egon.cola.platform.tianji.process.common.identity.CaseContext;

/** The Case query contract shared by query-only and full execution modes. */
public interface CaseQueryService {
    CaseInstanceDTO get(CaseContext context, CaseInstanceQuery query);
}
