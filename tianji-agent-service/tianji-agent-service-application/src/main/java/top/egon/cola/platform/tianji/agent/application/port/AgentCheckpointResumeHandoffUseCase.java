package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.agent.application.security.TianjiAgentAccess;

import java.util.concurrent.CompletionStage;

public interface AgentCheckpointResumeHandoffUseCase extends AgentCheckpointResumeTypes {
    CompletionStage<Acknowledgement> submit(TianjiAgentAccess.Authorized owner, ResumeCommand command,
                                            AgentCheckpointResumeHostPort host, ResumeAuthorization authority);
}
