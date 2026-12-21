package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Size;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.domain.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.domain.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiAgentObjectStorageService.ArtifactViewVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiAgentObjectStorageService.AttachmentViewVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiAgentObjectStorageService.DownloadedAssetVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiAgentObjectStorageService.LoadedAttachmentVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiAgentToolTraceVO.TianjiAgentStreamObserver;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiExtensionOnboardingService.InstallProposalVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentChatRepository.ChatMessageVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentChatRepository.ChatSessionDetailVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentChatRepository.ChatSessionSummaryVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentChatRepository.ChatStateRecordVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentFlowExecutionService.ChatHistoryMessageVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentFlowExecutionService.InteractiveSiAgentCommand;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentFlowExecutionService.SiAgentInteractiveExecutionResultVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.YaoguangKnowledgeHttpClient.YaoguangHitVO;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Multi-turn SI Agent chat orchestration service supporting session CRUD, {@code clientMessageId}
 * idempotent replay, cooperative active-run cancellation, and real-time UTF-8 SSE event streaming.
 */
@Slf4j
public class TianjiSiAgentChatService {

    private static final String DEFAULT_TITLE = "新对话";
    private static final int MAX_STORED_MESSAGES = 100;

    private final TianjiSiAgentChatRepository repository;
    private final TianjiSiAgentFlowExecutionService executionService;
    @Nullable
    private final TianjiAgentObjectStorageService storageService;
    private final TianjiIntegratedRuntimeProperties properties;
    private final ObjectMapper objectMapper;
    @Nullable
    private volatile TianjiConversationCompactionService compactionService;
    private final Map<String, ActiveStreamHandleVO> activeRuns = new ConcurrentHashMap<>();

    public TianjiSiAgentChatService(
            TianjiSiAgentChatRepository repository,
            TianjiSiAgentFlowExecutionService executionService,
            TianjiIntegratedRuntimeProperties properties,
            ObjectMapper objectMapper) {
        this(repository, executionService, null, properties, objectMapper);
    }

    public TianjiSiAgentChatService(
            TianjiSiAgentChatRepository repository,
            TianjiSiAgentFlowExecutionService executionService,
            @Nullable TianjiAgentObjectStorageService storageService,
            TianjiIntegratedRuntimeProperties properties,
            ObjectMapper objectMapper) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.executionService = Objects.requireNonNull(executionService, "executionService");
        this.storageService = storageService;
        this.properties = Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper")
                .copy()
                .findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    public TianjiSiAgentChatService withCompactionService(
            @Nullable TianjiConversationCompactionService compactionService) {
        this.compactionService = compactionService;
        return this;
    }

    public ChatSessionDetailVO createChat(TrustedAgentActor actor, @Nullable CreateChatCommand command) {
        Objects.requireNonNull(actor, "actor");
        String title = command != null && command.title() != null && !command.title().isBlank()
                ? truncate(command.title().trim(), 80)
                : DEFAULT_TITLE;
        String agentKey = command != null && command.agentKey() != null && !command.agentKey().isBlank()
                ? command.agentKey().trim()
                : properties.getDefaultChatAgentKey();
        List<String> kbIds = sanitizeKbIds(command == null ? null : command.kbIds());
        String chatId = "chat-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        Instant now = Instant.now();
        ChatStateRecordVO initial = new ChatStateRecordVO(title, agentKey, kbIds, List.of());
        return repository.insert(actor, chatId, initial, now);
    }

    public List<ChatSessionSummaryVO> listChats(TrustedAgentActor actor, int limit) {
        return repository.listByOwner(actor, limit);
    }

    public ChatSessionDetailVO getChat(TrustedAgentActor actor, String chatId) {
        ChatSessionDetailVO stored = repository.findById(actor, chatId)
                .orElseThrow(() -> new AgentLedgerException(
                        AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                        "Chat session not found: " + chatId));
        if (storageService == null || stored.messages().isEmpty()) {
            return stored;
        }
        List<ChatMessageVO> hydrated = stored.messages().stream()
                .map(msg -> {
                    if (msg.attachments().isEmpty() && msg.artifacts().isEmpty()) {
                        return msg;
                    }
                    List<AttachmentViewVO> atts = msg.attachments().stream()
                            .map(a -> storageService.hydrateAttachmentPreview(actor, a))
                            .toList();
                    List<ArtifactViewVO> arts = msg.artifacts().stream()
                            .map(a -> storageService.hydrateArtifactPreview(actor, a))
                            .toList();
                    return new ChatMessageVO(
                            msg.messageId(), msg.role(), msg.content(), msg.clientMessageId(), msg.runId(),
                            msg.agentKey(), msg.agentDisplayName(), msg.agentVersion(), msg.modelName(),
                            msg.activeSkillKey(), atts, msg.toolCalls(), msg.citations(), msg.searchEntryPointHtml(),
                            msg.installProposals(), arts, msg.usage(), msg.status(), msg.createdAt(), msg.ragExecution());
                })
                .toList();
        return new ChatSessionDetailVO(
                stored.chatId(), stored.title(), stored.agentKey(), stored.kbIds(),
                hydrated, stored.revision(), stored.createdAt(), stored.updatedAt(), stored.rollingSummary());
    }

    public TianjiWorkspaceService.WorkspaceInventoryVO workspace(
            TrustedAgentActor actor, String chatId, @Nullable String path) {
        var chat = repository.findById(actor, chatId).orElseThrow(() ->
                new AgentLedgerException(AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND, "Chat session not found"));
        if (!properties.isSandboxEnabled() || !properties.isCodingEnabled()) {
            throw new AgentLedgerException(AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND, "Workspace unavailable");
        }
        return requireStorageService().workspaces().inspect(actor, chat.chatId(), path);
    }

    public AttachmentViewVO uploadAttachment(
            TrustedAgentActor actor,
            String chatId,
            String originalFileName,
            @Nullable String declaredMimeType,
            byte[] bytes) {
        ChatSessionDetailVO session = getChat(actor, chatId);
        return requireStorageService().uploadAttachment(actor, session.chatId(), originalFileName, declaredMimeType, bytes);
    }

    public DownloadedAssetVO downloadAttachment(TrustedAgentActor actor, String chatId, String attachmentId) {
        ChatSessionDetailVO session = getChat(actor, chatId);
        return requireStorageService().downloadAsset(actor, session.chatId(), attachmentId, "ATTACHMENT");
    }

    public void deleteAttachment(TrustedAgentActor actor, String chatId, String attachmentId) {
        ChatSessionDetailVO session = getChat(actor, chatId);
        requireStorageService().deleteAttachment(actor, session.chatId(), attachmentId);
    }

    public DownloadedAssetVO downloadArtifact(TrustedAgentActor actor, String chatId, String artifactId) {
        ChatSessionDetailVO session = getChat(actor, chatId);
        return requireStorageService().downloadAsset(actor, session.chatId(), artifactId, "ARTIFACT");
    }

    private TianjiAgentObjectStorageService requireStorageService() {
        if (storageService == null) {
            throw new IllegalStateException("Object storage service is not configured");
        }
        return storageService;
    }

    public ChatSessionDetailVO updateChat(TrustedAgentActor actor, String chatId, UpdateChatCommand command) {
        Objects.requireNonNull(command, "command");
        ChatSessionDetailVO current = getChat(actor, chatId);
        String nextTitle = command.title() != null && !command.title().isBlank()
                ? truncate(command.title().trim(), 80)
                : current.title();
        List<String> nextKbIds = command.kbIds() != null ? sanitizeKbIds(command.kbIds()) : current.kbIds();
        ChatStateRecordVO nextState = new ChatStateRecordVO(
                nextTitle,
                current.agentKey(),
                nextKbIds,
                current.messages(),
                current.rollingSummary());
        return repository.updateState(actor, current.chatId(), nextState, Instant.now());
    }

    public void deleteChat(TrustedAgentActor actor, String chatId) {
        boolean deleted = repository.delete(actor, chatId);
        if (!deleted) {
            throw new AgentLedgerException(
                    AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                    "Chat session not found: " + chatId);
        }
        activeRuns.values().stream().filter(h -> h.actor.equals(actor) && h.chatId.equals(chatId.trim()))
                .forEach(h -> h.cancelled.set(true));
        if (storageService != null) storageService.workspaces().delete(actor, chatId);
    }

    public Map<String, Object> cancelRun(TrustedAgentActor actor, String chatId, String runId) {
        Objects.requireNonNull(actor, "actor");
        getChat(actor, chatId);
        ActiveStreamHandleVO handle = runId == null ? null : activeRuns.get(runId.trim());
        boolean cancelled = false;
        if (handle != null && handle.actor.equals(actor) && handle.chatId.equals(chatId.trim())) {
            handle.cancelled.set(true);
            cancelled = true;
        }
        return Map.of(
                "chatId", chatId,
                "runId", runId == null ? "" : runId,
                "cancelled", cancelled,
                "timestamp", Instant.now().toString());
    }

    public void streamMessage(
            TrustedAgentActor actor,
            String chatId,
            SendChatMessageCommand command,
            OutputStream outputStream) throws IOException {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(outputStream, "outputStream");
        if (!command.isMessageOrAttachmentPresent()) {
            throw new IllegalArgumentException("message or attachmentIds is required");
        }
        ChatSessionDetailVO session = getChat(actor, chatId);
        String clientMessageId = command.clientMessageId() != null && !command.clientMessageId().isBlank()
                ? command.clientMessageId().trim()
                : "msg-" + UUID.randomUUID();

        // Idempotent replay check: if clientMessageId already has an assistant reply, replay stored turn.
        ChatMessageVO existingReply = findIdempotentAssistantReply(session.messages(), clientMessageId);
        if (existingReply != null) {
            replayExistingTurn(session.chatId(), existingReply, outputStream);
            return;
        }

        String effectiveAgentKey = command.agentKey() != null && !command.agentKey().isBlank()
                ? command.agentKey().trim()
                : session.agentKey();
        var observation = executionService.beginChat(actor, effectiveAgentKey, session.chatId(),
                command.message() == null ? "" : command.message(), clientMessageId);
        try {
            processTurn(actor, session, command, outputStream, clientMessageId, effectiveAgentKey, observation);
        } catch (RuntimeException | IOException failure) {
            if (observation != null) observation.finish(TianjiSiAgentFlowExecutionService.terminalFailure(failure, false),
                    null, "CHAT_ACCEPTANCE_FAILED");
            throw failure;
        }
    }

    private void processTurn(TrustedAgentActor actor, ChatSessionDetailVO session,
                             SendChatMessageCommand command, OutputStream outputStream,
                             String clientMessageId, String effectiveAgentKey,
                             @Nullable TianjiObservedRun observation) throws IOException {
        List<String> effectiveKbIds = command.kbIds() != null ? sanitizeKbIds(command.kbIds()) : session.kbIds();
        String activeSkillKey = command.activeSkillKey() != null && !command.activeSkillKey().isBlank()
                ? command.activeSkillKey().trim()
                : null;

        List<LoadedAttachmentVO> loadedAttachments = (storageService != null && command.attachmentIds() != null
                && !command.attachmentIds().isEmpty())
                ? storageService.loadAttachmentsForTurn(actor, session.chatId(), command.attachmentIds())
                : List.of();
        List<AttachmentViewVO> attachmentViews = loadedAttachments.stream().map(LoadedAttachmentVO::view).toList();

        List<ChatHistoryMessageVO> history = session.messages().stream()
                .map(m -> new ChatHistoryMessageVO(m.role(), m.content()))
                .toList();

        Instant userTimestamp = Instant.now();
        String userMessageId = "u-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String rawText = command.message() == null ? "" : command.message().trim();
        String synthesizedTranscript = loadedAttachments.stream()
                .map(a -> a.meta().transcriptText())
                .filter(t -> t != null && !t.isBlank())
                .findFirst()
                .orElse(null);
        String trimmedUserText = !rawText.isEmpty()
                ? rawText
                : (synthesizedTranscript != null ? synthesizedTranscript : "请分析并回答我上传的附件内容。");
        if (observation != null && rawText.isEmpty()) {
            observation.point("CONTEXT", "resolved_user_message", Map.of("userInput", trimmedUserText,
                    "inputSource", synthesizedTranscript == null ? "ATTACHMENT" : "TRANSCRIPT"));
        }
        ChatMessageVO userMessage = new ChatMessageVO(
                userMessageId,
                "user",
                trimmedUserText,
                clientMessageId,
                null,
                effectiveAgentKey,
                null,
                null,
                null,
                activeSkillKey,
                attachmentViews,
                List.of(),
                List.of(),
                null,
                List.of(),
                List.of(),
                null,
                "COMPLETED",
                userTimestamp);

        String derivedTitle = DEFAULT_TITLE.equals(session.title()) && session.messages().isEmpty()
                ? deriveTitle(trimmedUserText)
                : session.title();

        AtomicBoolean cancelledFlag = new AtomicBoolean(false);
        AtomicReference<String> rootRunIdRef = new AtomicReference<>();
        Object writeLock = new Object();

        TianjiAgentStreamObserver observer = new TianjiAgentStreamObserver() {
            @Override public TianjiObservedRun observation() { return observation; }

            @Override
            public void onRunStarted(
                    String runId,
                    @Nullable String parentRunId,
                    String agentKey,
                    String agentDisplayName,
                    long agentVersion,
                    int depth) {
                if (depth == 0) {
                    rootRunIdRef.set(runId);
                    activeRuns.put(runId, new ActiveStreamHandleVO(actor, session.chatId(), cancelledFlag));
                }
                Map<String, Object> event = new LinkedHashMap<>();
                event.put("chatId", session.chatId());
                event.put("runId", runId);
                event.put("parentRunId", parentRunId);
                event.put("agentKey", agentKey);
                event.put("agentDisplayName", agentDisplayName);
                event.put("agentVersion", agentVersion);
                event.put("depth", depth);
                event.put("timestamp", Instant.now().toString());
                writeSseQuietly(outputStream, writeLock, "run_started", event);
            }

            @Override
            public void onToolCallStarted(TianjiAgentToolTraceVO started) {
                writeSseQuietly(outputStream, writeLock, "tool_call_started", started);
            }

            @Override
            public void onToolCallFinished(TianjiAgentToolTraceVO finished) {
                writeSseQuietly(outputStream, writeLock, "tool_call_finished", finished);
            }

            @Override
            public void onCitation(YaoguangHitVO citation) {
                writeSseQuietly(outputStream, writeLock, "citation", citation);
            }

            @Override
            public void onGroundingEntryPoint(String searchEntryPointHtml) {
                if (searchEntryPointHtml != null && !searchEntryPointHtml.isBlank()) {
                    writeSseQuietly(outputStream, writeLock, "grounding_entry_point", Map.of("html", searchEntryPointHtml));
                }
            }

            @Override
            public void onArtifact(ArtifactViewVO artifact) {
                writeSseQuietly(outputStream, writeLock, "artifact", artifact);
            }

            @Override
            public void onInstallProposal(InstallProposalVO proposal) {
                writeSseQuietly(outputStream, writeLock, "install_proposal", proposal);
            }

            @Override
            public void onDelta(String textDelta) {
                writeSseQuietly(outputStream, writeLock, "delta", Map.of("content", textDelta));
            }

            @Override
            public boolean isCancelled() {
                return cancelledFlag.get();
            }
        };

        try {
            SiAgentInteractiveExecutionResultVO result = executionService.executeInteractive(
                    actor,
                    new InteractiveSiAgentCommand(
                            effectiveAgentKey,
                            null,
                            trimmedUserText,
                            history,
                            effectiveKbIds,
                            command.enableRag(),
                            properties.getDefaultTopK(),
                            "chat:" + session.chatId(),
                            null,
                            null,
                            session.chatId(),
                            activeSkillKey,
                            loadedAttachments,
                            command.orchestrationMode(),
                            command.searchMode(),
                            session.messages(),
                            userMessageId,
                            TianjiConversationCompactionService.toSlot(session.rollingSummary())),
                    observer);

            String finalStatus = cancelledFlag.get() ? "CANCELLED" : result.status();
            ChatMessageVO assistantMessage = new ChatMessageVO(
                    "a-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                    "assistant",
                    result.answer(),
                    clientMessageId,
                    result.runId(),
                    result.agentKey(),
                    result.agentDisplayName(),
                    result.agentVersion(),
                    result.modelName(),
                    activeSkillKey,
                    List.of(),
                    result.richToolCalls(),
                    result.citations(),
                    result.searchEntryPointHtml(),
                    result.installProposals(),
                    result.artifacts(),
                    result.usage(),
                    finalStatus,
                    Instant.now(), result.ragExecution());

            // Re-read latest rollingSummary in case sync fallback compaction persisted an updated summary during executeInteractive
            var latestRollingSummary = repository.findById(actor, session.chatId())
                    .map(ChatSessionDetailVO::rollingSummary)
                    .orElse(session.rollingSummary());
            List<ChatMessageVO> updatedMessages = appendBoundedMessages(session.messages(), userMessage, assistantMessage);
            ChatStateRecordVO nextState = new ChatStateRecordVO(
                    derivedTitle,
                    effectiveAgentKey,
                    effectiveKbIds,
                    updatedMessages,
                    latestRollingSummary);
            ChatSessionDetailVO saved = repository.updateState(actor, session.chatId(), nextState, Instant.now());
            if ("COMPLETED".equals(finalStatus) && compactionService != null) {
                compactionService.schedulePostTurnCompactionIfNeeded(actor, saved.chatId(), effectiveAgentKey);
            }

            if (observation != null) observation.finish(finalStatus, result.answer(), null);
            Map<String, Object> finishedPayload = new LinkedHashMap<>();
            finishedPayload.put("chatId", saved.chatId());
            finishedPayload.put("title", saved.title());
            finishedPayload.put("runId", result.runId());
            finishedPayload.put("status", finalStatus);
            finishedPayload.put("userMessage", userMessage);
            finishedPayload.put("message", assistantMessage);
            finishedPayload.put("durationMs", result.durationMs());
            finishedPayload.put("ragExecution", result.ragExecution());
            finishedPayload.put("autoWrittenMemories", result.autoWrittenMemories());
            writeSseFrame(outputStream, writeLock, "run_finished", finishedPayload);
        } catch (RuntimeException ex) {
            if (observation != null) observation.finish(TianjiSiAgentFlowExecutionService.terminalFailure(ex, cancelledFlag.get()),
                    null, "CHAT_EXECUTION_FAILED");
            log.warn("Chat turn execution failed chatId={} agentKey={} errorType={}",
                    session.chatId(), effectiveAgentKey, ex.getClass().getSimpleName());
            Map<String, Object> errPayload = new LinkedHashMap<>();
            errPayload.put("chatId", session.chatId());
            errPayload.put("runId", rootRunIdRef.get());
            String errorCode = "CHAT_EXECUTION_FAILED";
            if (ex instanceof top.egon.cola.component.common.core.exception.CommonException common
                    && common.getStatus().startsWith("RAG_")) {
                errorCode = common.getStatus();
            } else if (ex instanceof AgentLedgerException ledgerEx
                    && ledgerEx.code() == AgentErrorCodeEnum.TIANJI_BUDGET_EXCEEDED) {
                errorCode = AgentErrorCodeEnum.TIANJI_BUDGET_EXCEEDED.name();
            }
            errPayload.put("code", errorCode);
            errPayload.put("message", safeClientErrorMessage(ex));
            writeSseFrame(outputStream, writeLock, "error", errPayload);
        } finally {
            String trackedRunId = rootRunIdRef.get();
            if (trackedRunId != null) {
                activeRuns.remove(trackedRunId);
            }
        }
    }

    @Nullable
    private static ChatMessageVO findIdempotentAssistantReply(List<ChatMessageVO> messages, String clientMessageId) {
        for (ChatMessageVO msg : messages) {
            if ("assistant".equalsIgnoreCase(msg.role()) && clientMessageId.equals(msg.clientMessageId())) {
                return msg;
            }
        }
        return null;
    }

    private void replayExistingTurn(String chatId, ChatMessageVO assistantMsg, OutputStream out) throws IOException {
        Object lock = new Object();
        Map<String, Object> started = new LinkedHashMap<>();
        started.put("chatId", chatId);
        started.put("runId", assistantMsg.runId());
        started.put("agentKey", assistantMsg.agentKey());
        started.put("agentDisplayName", assistantMsg.agentDisplayName());
        started.put("agentVersion", assistantMsg.agentVersion());
        started.put("depth", 0);
        started.put("idempotentReplay", true);
        started.put("timestamp", Instant.now().toString());
        writeSseFrame(out, lock, "run_started", started);
        for (YaoguangHitVO citation : assistantMsg.citations()) {
            writeSseFrame(out, lock, "citation", citation);
        }
        if (assistantMsg.searchEntryPointHtml() != null && !assistantMsg.searchEntryPointHtml().isBlank()) {
            writeSseFrame(out, lock, "grounding_entry_point", Map.of("html", assistantMsg.searchEntryPointHtml()));
        }
        for (ArtifactViewVO artifact : assistantMsg.artifacts()) {
            writeSseFrame(out, lock, "artifact", artifact);
        }
        for (InstallProposalVO proposal : assistantMsg.installProposals()) {
            writeSseFrame(out, lock, "install_proposal", proposal);
        }
        if (assistantMsg.content() != null && !assistantMsg.content().isEmpty()) {
            writeSseFrame(out, lock, "delta", Map.of("content", assistantMsg.content()));
        }
        Map<String, Object> finished = new LinkedHashMap<>();
        finished.put("chatId", chatId);
        finished.put("runId", assistantMsg.runId());
        finished.put("status", assistantMsg.status());
        finished.put("idempotentReplay", true);
        finished.put("message", assistantMsg);
        finished.put("ragExecution", assistantMsg.ragExecution());
        writeSseFrame(out, lock, "run_finished", finished);
    }

    private static List<ChatMessageVO> appendBoundedMessages(
            List<ChatMessageVO> existing,
            ChatMessageVO userMessage,
            ChatMessageVO assistantMessage) {
        List<ChatMessageVO> combined = new ArrayList<>(existing.size() + 2);
        combined.addAll(existing);
        combined.add(userMessage);
        combined.add(assistantMessage);
        if (combined.size() <= MAX_STORED_MESSAGES) {
            return List.copyOf(combined);
        }
        return List.copyOf(combined.subList(combined.size() - MAX_STORED_MESSAGES, combined.size()));
    }

    private void writeSseQuietly(OutputStream out, Object lock, String eventName, Object data) {
        try {
            writeSseFrame(out, lock, eventName, data);
        } catch (IOException ex) {
            log.debug("SSE client disconnected during event={}: {}", eventName, ex.getMessage());
        }
    }

    private void writeSseFrame(OutputStream out, Object lock, String eventName, Object data) throws IOException {
        String json = objectMapper.writeValueAsString(data);
        byte[] bytes = ("event: " + eventName + "\ndata: " + json + "\n\n").getBytes(StandardCharsets.UTF_8);
        synchronized (lock) {
            out.write(bytes);
            out.flush();
        }
    }

    private static List<String> sanitizeKbIds(@Nullable List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        return raw.stream()
                .filter(id -> id != null && !id.isBlank())
                .map(String::trim)
                .distinct()
                .limit(20)
                .toList();
    }

    private static String deriveTitle(String firstMessage) {
        String singleLine = firstMessage.replaceAll("\\s+", " ").trim();
        return singleLine.length() <= 32 ? singleLine : singleLine.substring(0, 32) + "…";
    }

    private static String safeClientErrorMessage(RuntimeException ex) {
        if (ex instanceof top.egon.cola.component.common.core.exception.CommonException common) {
            return switch (common.getStatus()) {
                case "RAG_ACCESS_DENIED", "RAG_USER_AUTHORIZATION_REQUIRED" -> "当前身份无权检索知识库，请重新登录或联系管理员。";
                case "RAG_EVIDENCE_CHANGED" -> "引用来源或访问权限已变化，请重新提问。";
                case "RAG_EVIDENCE_VALIDATION_FAILED", "RAG_RETRIEVAL_FAILED" -> "知识检索暂不可用，请稍后重试。";
                default -> "知识检索响应异常，请稍后重试。";
            };
        }
        if (ex instanceof AgentLedgerException ledgerEx) {
            if (ledgerEx.code() == AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND) {
                return "所选智能体未发布或不存在，请检查天枢超级智能目录。";
            }
            if (ledgerEx.code() == AgentErrorCodeEnum.TIANJI_BUDGET_EXCEEDED) {
                return "当前对话上下文超出模型窗口预算，请新建对话或精简输入内容后重试。";
            }
        }
        return "智能助手当前响应异常，请稍后重试。";
    }

    private static String truncate(String value, int maxLen) {
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private record ActiveStreamHandleVO(TrustedAgentActor actor, String chatId, AtomicBoolean cancelled) {
    }

    public record CreateChatCommand(
            @Nullable @Size(max = 80) String title,
            @Nullable @Size(max = 128) String agentKey,
            @Nullable List<String> kbIds) {
    }

    public record UpdateChatCommand(
            @Nullable @Size(max = 80) String title,
            @Nullable List<String> kbIds) {
    }

    public record SendChatMessageCommand(
            @Nullable @Size(max = 128) String clientMessageId,
            @Nullable @Size(max = 16_000) String message,
            @Nullable @Size(max = 128) String agentKey,
            @Nullable List<String> kbIds,
            @Nullable Boolean enableRag,
            @Nullable @Size(max = 10) List<String> attachmentIds,
            @Nullable @Size(max = 128) String activeSkillKey,
            @Nullable @jakarta.validation.constraints.Pattern(regexp = "WORKFLOW|AGENTIC|AUTO") String orchestrationMode,
            @Nullable @jakarta.validation.constraints.Pattern(regexp = "HYBRID|VECTOR|KEYWORD") String searchMode) {

        public SendChatMessageCommand(String clientMessageId, String message, String agentKey, List<String> kbIds,
                Boolean enableRag, List<String> attachmentIds, String activeSkillKey) {
            this(clientMessageId, message, agentKey, kbIds, enableRag, attachmentIds, activeSkillKey, null, null);
        }

        public SendChatMessageCommand(
                @Nullable String clientMessageId,
                @Nullable String message,
                @Nullable String agentKey,
                @Nullable List<String> kbIds,
                @Nullable Boolean enableRag) {
            this(clientMessageId, message, agentKey, kbIds, enableRag, null, null);
        }

        @JsonIgnore
        @AssertTrue(message = "message or attachmentIds must not both be empty")
        public boolean isMessageOrAttachmentPresent() {
            boolean hasText = message != null && !message.isBlank();
            boolean hasAttachments = attachmentIds != null
                    && attachmentIds.stream().anyMatch(id -> id != null && !id.isBlank());
            return hasText || hasAttachments;
        }
    }
}
