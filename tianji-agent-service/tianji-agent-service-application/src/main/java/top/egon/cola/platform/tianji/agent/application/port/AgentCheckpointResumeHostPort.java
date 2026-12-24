package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;

import java.util.Optional;
import java.util.concurrent.CompletionStage;

public interface AgentCheckpointResumeHostPort extends AgentCheckpointResumeTypes, AutoCloseable {
    boolean usesAuthorization(ResumeAuthorization candidate);
    Optional<ResumeRequest> previewAuthorization(TrustedAgentActor actor, ResumeCommand command);
    CompletionStage<Acknowledgement> dispatch(TrustedAgentActor actor, ResumeCommand command);
}
