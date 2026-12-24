package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.domain.AgentRunAuthorization;
import top.egon.cola.platform.tianji.contract.agent.AgentRunDTO;
import top.egon.cola.platform.tianji.contract.agent.GetAgentRunQuery;

public interface AgentRunExecutorPort {
    boolean usesAuthorization(AgentRunAuthorization candidate);
    boolean usesLedger(AgentLedgerPort candidate);
    AgentRunDTO executeQueued(TrustedAgentActor actor, GetAgentRunQuery query);
}
