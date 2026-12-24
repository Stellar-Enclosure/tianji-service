package top.egon.cola.platform.tianji.process.application.port;

import top.egon.cola.platform.tianji.contract.orchestration.AgentResultReceipt;
import top.egon.cola.platform.tianji.contract.orchestration.AgentTerminalEvent;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AgentTerminalEventV2;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;

public interface AgentResultInboxUseCase {
    AgentResultReceipt receive(ProcessActor authenticatedProducer, AgentTerminalEvent event);
    AgentResultReceipt receiveV2(ProcessActor authenticatedProducer, AgentTerminalEventV2 event);
}
