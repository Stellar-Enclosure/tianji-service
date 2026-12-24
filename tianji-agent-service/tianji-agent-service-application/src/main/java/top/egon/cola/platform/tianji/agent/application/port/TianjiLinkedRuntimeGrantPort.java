package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.agent.application.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.application.security.TianjiLinkedDispatchProperties;
import top.egon.cola.platform.tianji.agent.application.security.TianjiLinkedServiceAdmission;
import top.egon.cola.platform.tianji.contract.agent.AgentRunDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.LinkedAgentRuntimeCommand;
import top.egon.cola.platform.tianquan.shoubing.contract.ServiceIdentityPrincipal;

public interface TianjiLinkedRuntimeGrantPort extends TianjiLinkedServiceAdmission {
    void ensureRuntime(TianjiAgentAccess.Authorized authorized, ServiceIdentityPrincipal principal,
                       TianjiLinkedDispatchProperties.Binding binding, LinkedAgentRuntimeCommand command, AgentRunDTO run);
}
