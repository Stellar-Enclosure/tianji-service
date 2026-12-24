package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.agent.application.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.contract.agent.AgentRunDTO;

public interface AgentExecutionGrantUseCase {
    AgentRunDTO ensure(TianjiAgentAccess.Authorized authorized, AgentRunDTO run);
}
