package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;

import java.util.List;

public interface TianjiLiveFlowExecutionUseCase extends TianjiLiveSharedTypes {
    List<SiAgentSummaryVO> listPublishedAgents(long tenantId);
    List<YaoguangKnowledgeBaseVO> listKnowledgeBases(long tenantId);
    List<YaoguangKnowledgeBaseVO> listKnowledgeBases(TrustedAgentActor actor);
    SiAgentExecutionResultVO execute(TrustedAgentActor actor, ExecuteSiAgentCommand command);
}
