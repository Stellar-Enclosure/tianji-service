package top.egon.cola.platform.tianji.agent.application.port;

import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;

import java.util.List;
import java.util.Map;

public interface TianjiAgentExtensionUseCase extends TianjiLiveSharedTypes {
    Map<String, Object> listUserExtensionsAndRequests(TrustedAgentActor actor);
    InstallProposalVO inspectMcpEndpoint(TrustedAgentActor actor, String rawUrl);
    InstallProposalVO inspectGithubSkill(TrustedAgentActor actor, String rawGithubUrl);
    InstallProposalVO confirmSelfInstall(TrustedAgentActor actor, String proposalId, @Nullable String chatId);
    Map<String, Object> updatePersonalAssetLifecycle(TrustedAgentActor actor, long resourceId, String action);
    Map<String, Object> submitTenantShareRequest(TrustedAgentActor actor, long resourceId, String targetScope,
                                                 @Nullable List<String> targetIds, @Nullable String reason);
    Map<String, Object> withdrawTenantShareRequest(TrustedAgentActor actor, long requestId, @Nullable Long expectedVersion);
}
