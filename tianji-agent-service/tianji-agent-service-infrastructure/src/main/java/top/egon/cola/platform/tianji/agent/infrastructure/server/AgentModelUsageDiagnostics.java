package top.egon.cola.platform.tianji.agent.infrastructure.server;

import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentLedgerService;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentLedgerService.AgentModelUsageCorrelationQuery;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentLedgerService.AgentModelUsagePageDTO;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentLedgerService.AgentModelUsageRunDTO;
import top.egon.cola.platform.tianji.agent.application.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.common.constant.AgentPermissionCodes;
import top.egon.cola.platform.tianji.contract.agent.GetAgentRunQuery;

import java.util.Objects;

final class AgentModelUsageDiagnostics {
    private final AgentLedgerService ledger;
    private final TianjiAgentAccess access;

    AgentModelUsageDiagnostics(AgentLedgerService ledger, TianjiAgentAccess access) {
        this.ledger = Objects.requireNonNull(ledger);
        this.access = Objects.requireNonNull(access);
    }

    AgentModelUsageRunDTO byRun(GetAgentRunQuery query, String afterReservationId) {
        return ledger.getModelUsage(access.require(AgentPermissionCodes.GET_API).actor(), query, afterReservationId);
    }

    AgentModelUsagePageDTO byCorrelation(AgentModelUsageCorrelationQuery query) {
        return ledger.listModelUsageByCorrelation(access.require(AgentPermissionCodes.LIST_API).actor(), query);
    }
}
