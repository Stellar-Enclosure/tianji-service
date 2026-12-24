package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.contract.agent.AgentSessionDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentSessionListDTO;
import top.egon.cola.platform.tianji.contract.agent.CreateAgentSessionCommand;
import top.egon.cola.platform.tianji.contract.agent.DeleteAgentSessionCommand;
import top.egon.cola.platform.tianji.contract.agent.GetAgentSessionQuery;

public interface AgentSessionUseCase {
    AgentSessionDTO create(TrustedAgentActor actor, CreateAgentSessionCommand command);
    AgentSessionDTO get(TrustedAgentActor actor, GetAgentSessionQuery query);
    AgentSessionListDTO list(TrustedAgentActor actor);
    void delete(TrustedAgentActor actor, DeleteAgentSessionCommand command);
}
