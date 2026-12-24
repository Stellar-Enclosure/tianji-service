package top.egon.cola.platform.tianji.agent.application.port;

import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;

import java.util.List;

public interface TianjiMemoryCenterUseCase extends TianjiLiveSharedTypes {
    MemoryCenterOverviewVO getOverview(TrustedAgentActor actor);
    List<MemoryCenterItemVO> listCenterItems(TrustedAgentActor actor, @Nullable String scopeId, @Nullable String state,
                                             @Nullable String keyword, int limit);
    MemoryCenterItemVO editOwnedItem(TrustedAgentActor actor, String scopeId, String memoryId, String newText);
    void forgetOwnedItem(TrustedAgentActor actor, String scopeId, String memoryId);
    UndoRunResultVO undoAutoWrittenForRun(TrustedAgentActor actor, String runId);
    ProfilePreferenceVO updateProfilePreference(TrustedAgentActor actor, boolean profileEnabled);
    List<MemoryAccessLogVO> listOwnedAccessLogs(TrustedAgentActor actor, @Nullable String scopeId, @Nullable String runId,
                                                @Nullable String action, int limit);
}
