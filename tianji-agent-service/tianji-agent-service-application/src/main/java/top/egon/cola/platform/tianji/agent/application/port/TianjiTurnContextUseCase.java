package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;

public interface TianjiTurnContextUseCase extends TianjiLiveSharedTypes {
    TurnContextManifestViewVO getOwnedManifest(TrustedAgentActor actor, String runId);
    TurnContextContentVO getOwnedContent(TrustedAgentActor actor, String runId);
}
