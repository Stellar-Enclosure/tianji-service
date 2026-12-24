package top.egon.cola.platform.tianji.agent.application.port;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;

import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;

public interface TianjiLiveChatUseCase extends TianjiLiveSharedTypes {
    ChatSessionDetailVO createChat(TrustedAgentActor actor, @Nullable CreateChatCommand command);
    List<ChatSessionSummaryVO> listChats(TrustedAgentActor actor, int limit);
    ChatSessionDetailVO getChat(TrustedAgentActor actor, String chatId);
    WorkspaceInventoryVO workspace(TrustedAgentActor actor, String chatId, @Nullable String path);
    ChatSessionDetailVO updateChat(TrustedAgentActor actor, String chatId, UpdateChatCommand command);
    void deleteChat(TrustedAgentActor actor, String chatId);
    void streamMessage(TrustedAgentActor actor, String chatId, SendChatMessageCommand command, OutputStream outputStream) throws IOException;
    void streamMessage(TrustedAgentActor actor, String chatId, SendChatMessageCommand command, @Nullable String lastEventId,
                       @Nullable HttpServletResponse response, OutputStream outputStream) throws IOException;
    void resumeRunStream(TrustedAgentActor actor, String chatId, String runId, @Nullable String lastEventId,
                         @Nullable HttpServletResponse response, OutputStream outputStream) throws IOException;
    Map<String, Object> cancelRun(TrustedAgentActor actor, String chatId, String runId);
    AttachmentViewVO uploadAttachment(TrustedAgentActor actor, String chatId, String originalFileName,
                                      @Nullable String declaredMimeType, byte[] bytes);
    DownloadedAssetVO downloadAttachment(TrustedAgentActor actor, String chatId, String attachmentId);
    void deleteAttachment(TrustedAgentActor actor, String chatId, String attachmentId);
    DownloadedAssetVO downloadArtifact(TrustedAgentActor actor, String chatId, String artifactId);
}
