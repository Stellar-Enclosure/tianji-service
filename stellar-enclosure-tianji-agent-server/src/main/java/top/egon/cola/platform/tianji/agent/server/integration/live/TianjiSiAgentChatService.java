package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Size;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.lang.Nullable;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import top.egon.cola.platform.tianji.agent.domain.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.domain.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiAgentObjectStorageService.ArtifactViewVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiAgentObjectStorageService.AttachmentViewVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiAgentObjectStorageService.DownloadedAssetVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiAgentObjectStorageService.LoadedAttachmentVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiAgentToolTraceVO.TianjiAgentStreamObserver;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiChatStreamWalService.AcquireOutcomeVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiExtensionOnboardingService.InstallProposalVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentChatRepository.ActiveChatRunVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentChatRepository.ChatMessageVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentChatRepository.ChatSessionDetailVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentChatRepository.ChatSessionSummaryVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentChatRepository.ChatStateRecordVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentFlowExecutionService.ChatHistoryMessageVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentFlowExecutionService.InteractiveSiAgentCommand;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentFlowExecutionService.SiAgentInteractiveExecutionResultVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.YaoguangKnowledgeHttpClient.YaoguangHitVO;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanMeDataScopeVO;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Multi-turn SI Agent chat orchestration service supporting session CRUD, {@code clientMessageId}
 * idempotent in-flight & completed deduplication, decoupled JDK 25 Virtual Thread producer execution,
 * Redis Stream Write-Ahead Log (WAL) with {@code Last-Event-ID} exact catch-up, page-refresh
 * {@code activeRun} discovery, and cross-Pod cooperative cancellation.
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
    private volatile TianjiChatStreamWalService walService;
    private volatile TianjiContextObservabilityMetrics metrics;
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
        this.metrics = TianjiContextObservabilityMetrics.noop();
        TianjiIntegratedRuntimeProperties fallbackProps = new TianjiIntegratedRuntimeProperties();
        fallbackProps.getStreamWal().setRedisEnabled(false);
        this.walService = new TianjiChatStreamWalService(fallbackProps, this.metrics);
    }

    public TianjiSiAgentChatService withCompactionService(
            @Nullable TianjiConversationCompactionService compactionService) {
        this.compactionService = compactionService;
        return this;
    }

    public TianjiSiAgentChatService withStreamWalService(
            TianjiChatStreamWalService walService,
            @Nullable TianjiContextObservabilityMetrics metrics) {
        this.walService = Objects.requireNonNull(walService, "walService");
        this.metrics = metrics == null ? TianjiContextObservabilityMetrics.noop() : metrics;
        return this;
    }

    TianjiChatStreamWalService streamWalService() {
        return walService;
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
        ActiveChatRunVO activeRun = walService.findActiveRun(actor, stored.chatId()).orElse(null);
        if (storageService == null || stored.messages().isEmpty()) {
            return stored.withActiveRun(activeRun);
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
                hydrated, stored.revision(), stored.createdAt(), stored.updatedAt(),
                stored.rollingSummary(), activeRun);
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
        ActiveChatRunVO active = walService.findActiveRun(actor, chatId).orElse(null);
        boolean deleted = repository.delete(actor, chatId);
        if (!deleted) {
            throw new AgentLedgerException(
                    AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                    "Chat session not found: " + chatId);
        }
        if (active != null) {
            walService.requestCancel(actor, chatId, active.runId());
        }
        activeRuns.values().stream().filter(h -> h.actor.equals(actor) && h.chatId.equals(chatId.trim()))
                .forEach(h -> h.cancelled.set(true));
        if (storageService != null) storageService.workspaces().delete(actor, chatId);
    }

    public Map<String, Object> cancelRun(TrustedAgentActor actor, String chatId, String runId) {
        Objects.requireNonNull(actor, "actor");
        getChat(actor, chatId);
        String trimmedRunId = runId == null ? "" : runId.trim();
        ActiveStreamHandleVO handle = trimmedRunId.isEmpty() ? null : activeRuns.get(trimmedRunId);
        boolean localCancelled = false;
        if (handle != null && handle.actor.equals(actor) && handle.chatId.equals(chatId.trim())) {
            handle.cancelled.set(true);
            localCancelled = true;
        }
        boolean walCancelled = !trimmedRunId.isEmpty() && walService.requestCancel(actor, chatId, trimmedRunId);
        return Map.of(
                "chatId", chatId,
                "runId", trimmedRunId,
                "cancelled", localCancelled || walCancelled,
                "timestamp", Instant.now().toString());
    }

    public void streamMessage(
            TrustedAgentActor actor,
            String chatId,
            SendChatMessageCommand command,
            OutputStream outputStream) throws IOException {
        streamMessage(actor, chatId, command, null, null, outputStream);
    }

    public void streamMessage(
            TrustedAgentActor actor,
            String chatId,
            SendChatMessageCommand command,
            @Nullable String lastEventId,
            @Nullable HttpServletResponse response,
            OutputStream outputStream) throws IOException {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(outputStream, "outputStream");
        if (!command.isMessageOrAttachmentPresent()) {
            throw new IllegalArgumentException("message or attachmentIds is required");
        }
        TianjiChatStreamWalService.parseCursor(lastEventId);

        ChatSessionDetailVO session = getChat(actor, chatId);
        String clientMessageId = command.clientMessageId() != null && !command.clientMessageId().isBlank()
                ? command.clientMessageId().trim()
                : "msg-" + UUID.randomUUID();

        // 1. Persisted idempotency check: if turn already committed to PostgreSQL, replay cleanly with SSE IDs
        ChatMessageVO existingReply = findIdempotentAssistantReply(session.messages(), clientMessageId);
        if (existingReply != null) {
            commitSseHeaders(response);
            replayExistingTurn(session.chatId(), existingReply, outputStream, false);
            return;
        }

        String effectiveAgentKey = command.agentKey() != null && !command.agentKey().isBlank()
                ? command.agentKey().trim()
                : session.agentKey();
        String activeSkillKey = command.activeSkillKey() != null && !command.activeSkillKey().isBlank()
                ? command.activeSkillKey().trim()
                : null;

        List<LoadedAttachmentVO> loadedAttachments = (storageService != null && command.attachmentIds() != null
                && !command.attachmentIds().isEmpty())
                ? storageService.loadAttachmentsForTurn(actor, session.chatId(), command.attachmentIds())
                : List.of();
        List<AttachmentViewVO> attachmentViews = loadedAttachments.stream().map(LoadedAttachmentVO::view).toList();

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

        // 2. In-flight deduplication check via Redis Stream WAL (prevents duplicate LLM runs on pre-runId reconnect)
        AcquireOutcomeVO acquired = walService.acquireOrAttach(
                actor,
                session.chatId(),
                clientMessageId,
                effectiveAgentKey,
                null,
                userMessageId,
                trimmedUserText,
                activeSkillKey,
                userTimestamp);
        if (acquired.attachedExisting()) {
            commitSseHeaders(response);
            boolean served = walService.tailStream(
                    actor, session.chatId(), acquired.walId(), lastEventId, outputStream, maxStreamWait());
            if (!served) {
                ChatSessionDetailVO refreshed = getChat(actor, session.chatId());
                ChatMessageVO persisted = findIdempotentAssistantReply(refreshed.messages(), clientMessageId);
                if (persisted != null) {
                    replayExistingTurn(session.chatId(), persisted, outputStream, lastEventId != null && !lastEventId.isBlank());
                }
            }
            return;
        }

        // 3. Synchronous pre-flight observation admission BEFORE committing HTTP 200 text/event-stream
        final TianjiObservedRun observation;
        try {
            observation = executionService.beginChat(
                    actor, effectiveAgentKey, session.chatId(), command.message() == null ? "" : command.message(), clientMessageId);
        } catch (RuntimeException failure) {
            walService.abortAcquisition(session.chatId(), clientMessageId, acquired.walId());
            throw failure;
        }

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

        // Snapshot ThreadLocal contexts before spawning background JDK 25 Virtual Thread
        Authentication capturedAuth = SecurityContextHolder.getContext().getAuthentication();
        TianquanMeDataScopeVO capturedDataScope = TianquanDataScopeContext.currentActor();
        Map<String, String> capturedMdc = MDC.getCopyOfContextMap();

        commitSseHeaders(response);
        metrics.recordSseProducerRun(actor.tenantId(), "started");

        // 4. Launch decoupled background Producer Virtual Thread writing to Redis Stream WAL
        String walId = acquired.walId();
        Thread.ofVirtual()
                .name("tianji-chat-producer-" + session.chatId())
                .start(() -> runDecoupledProducer(
                        actor,
                        session,
                        command,
                        walId,
                        clientMessageId,
                        effectiveAgentKey,
                        activeSkillKey,
                        loadedAttachments,
                        trimmedUserText,
                        userMessage,
                        observation,
                        capturedAuth,
                        capturedDataScope,
                        capturedMdc));

        // 5. Current request thread acts solely as a non-blocking WAL Consumer (client drops never kill Producer!)
        walService.tailStream(actor, session.chatId(), walId, lastEventId, outputStream, maxStreamWait());
    }

    /**
     * Resumes or tails an in-flight or recently completed chat run SSE stream from {@code Last-Event-ID}.
     */
    public void resumeRunStream(
            TrustedAgentActor actor,
            String chatId,
            String runId,
            @Nullable String lastEventId,
            @Nullable HttpServletResponse response,
            OutputStream outputStream) throws IOException {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(outputStream, "outputStream");
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId is required");
        }
        TianjiChatStreamWalService.StreamCursor cursor = TianjiChatStreamWalService.parseCursor(lastEventId);
        ChatSessionDetailVO session = getChat(actor, chatId);
        String trimmedRunId = runId.trim();

        if (walService.hasAccessibleWal(actor, session.chatId(), trimmedRunId)) {
            commitSseHeaders(response);
            boolean served = walService.tailStream(
                    actor, session.chatId(), trimmedRunId, lastEventId, outputStream, maxStreamWait());
            if (served) {
                return;
            }
        }

        // WAL expired past TTL: consult PostgreSQL persisted turn ledger
        ChatMessageVO persisted = findAssistantReplyByRunId(session.messages(), trimmedRunId);
        if (persisted == null) {
            metrics.recordSseResume(actor.tenantId(), "not_found");
            throw new AgentLedgerException(
                    AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                    "Agent run stream not found: " + trimmedRunId);
        }
        metrics.recordSseResume(actor.tenantId(), "pg_fallback");
        commitSseHeaders(response);
        replayExistingTurn(session.chatId(), persisted, outputStream, !cursor.isOrigin());
    }

    private void runDecoupledProducer(
            TrustedAgentActor actor,
            ChatSessionDetailVO session,
            SendChatMessageCommand command,
            String walId,
            String clientMessageId,
            String effectiveAgentKey,
            @Nullable String activeSkillKey,
            List<LoadedAttachmentVO> loadedAttachments,
            String trimmedUserText,
            ChatMessageVO userMessage,
            @Nullable TianjiObservedRun observation,
            @Nullable Authentication capturedAuth,
            @Nullable TianquanMeDataScopeVO capturedDataScope,
            @Nullable Map<String, String> capturedMdc) {
        if (capturedMdc != null) {
            MDC.setContextMap(capturedMdc);
        } else {
            MDC.clear();
        }
        SecurityContext secCtx = SecurityContextHolder.createEmptyContext();
        secCtx.setAuthentication(capturedAuth);
        SecurityContextHolder.setContext(secCtx);

        try (var ignoredScope = capturedDataScope != null
                ? TianquanDataScopeContext.openActor(capturedDataScope)
                : null) {
            executeProducerTurn(
                    actor,
                    session,
                    command,
                    walId,
                    clientMessageId,
                    effectiveAgentKey,
                    activeSkillKey,
                    loadedAttachments,
                    trimmedUserText,
                    userMessage,
                    observation);
        } finally {
            SecurityContextHolder.clearContext();
            MDC.clear();
        }
    }

    private void executeProducerTurn(
            TrustedAgentActor actor,
            ChatSessionDetailVO session,
            SendChatMessageCommand command,
            String walId,
            String clientMessageId,
            String effectiveAgentKey,
            @Nullable String activeSkillKey,
            List<LoadedAttachmentVO> loadedAttachments,
            String trimmedUserText,
            ChatMessageVO userMessage,
            @Nullable TianjiObservedRun observation) {
        List<String> effectiveKbIds = command.kbIds() != null ? sanitizeKbIds(command.kbIds()) : session.kbIds();
        List<ChatHistoryMessageVO> history = session.messages().stream()
                .map(m -> new ChatHistoryMessageVO(m.role(), m.content()))
                .toList();
        String derivedTitle = DEFAULT_TITLE.equals(session.title()) && session.messages().isEmpty()
                ? deriveTitle(trimmedUserText)
                : session.title();

        AtomicBoolean cancelledFlag = new AtomicBoolean(walService.isCancelRequested(session.chatId(), walId));
        AtomicReference<String> rootRunIdRef = new AtomicReference<>();
        WalMicroBatchWriter walWriter = new WalMicroBatchWriter(
                session.chatId(),
                walId,
                walService,
                objectMapper,
                walService.config().getDeltaBatchWindowMs(),
                walService.config().getDeltaBatchChars());

        TianjiAgentStreamObserver observer = new TianjiAgentStreamObserver() {
            @Override
            public TianjiObservedRun observation() {
                return observation;
            }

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
                    walService.bindRunId(session.chatId(), walId, runId, agentKey, agentDisplayName);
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
                walWriter.emitEvent("run_started", event, null);
            }

            @Override
            public void onToolCallStarted(TianjiAgentToolTraceVO started) {
                walWriter.emitEvent("tool_call_started", started, null);
            }

            @Override
            public void onToolCallFinished(TianjiAgentToolTraceVO finished) {
                walWriter.emitEvent("tool_call_finished", finished, null);
            }

            @Override
            public void onCitation(YaoguangHitVO citation) {
                walWriter.emitEvent("citation", citation, null);
            }

            @Override
            public void onGroundingEntryPoint(String searchEntryPointHtml) {
                if (searchEntryPointHtml != null && !searchEntryPointHtml.isBlank()) {
                    walWriter.emitEvent("grounding_entry_point", Map.of("html", searchEntryPointHtml), null);
                }
            }

            @Override
            public void onArtifact(ArtifactViewVO artifact) {
                walWriter.emitEvent("artifact", artifact, null);
            }

            @Override
            public void onInstallProposal(InstallProposalVO proposal) {
                walWriter.emitEvent("install_proposal", proposal, null);
            }

            @Override
            public void onDelta(String textDelta) {
                walWriter.appendDelta(textDelta);
            }

            @Override
            public boolean isCancelled() {
                if (cancelledFlag.get()) {
                    return true;
                }
                if (walService.isCancelRequested(session.chatId(), walId)) {
                    cancelledFlag.set(true);
                    return true;
                }
                return false;
            }
        };

        try (AutoCloseable ignoredCancelSub = walService.subscribeCancelSignal(
                session.chatId(), walId, () -> cancelledFlag.set(true))) {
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
                            userMessage.messageId(),
                            TianjiConversationCompactionService.toSlot(session.rollingSummary())),
                    observer);

            walWriter.flushPendingDelta();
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

            // Re-read latest state & rollingSummary so concurrent title edits or sync compaction are preserved
            var latestStored = repository.findById(actor, session.chatId()).orElse(session);
            List<ChatMessageVO> updatedMessages = appendBoundedMessages(latestStored.messages(), userMessage, assistantMessage);
            String titleToPersist = DEFAULT_TITLE.equals(latestStored.title()) ? derivedTitle : latestStored.title();
            ChatStateRecordVO nextState = new ChatStateRecordVO(
                    titleToPersist,
                    effectiveAgentKey,
                    effectiveKbIds,
                    updatedMessages,
                    latestStored.rollingSummary());
            ChatSessionDetailVO saved = repository.updateState(actor, session.chatId(), nextState, Instant.now());
            if ("COMPLETED".equals(finalStatus) && compactionService != null) {
                compactionService.schedulePostTurnCompactionIfNeeded(actor, saved.chatId(), effectiveAgentKey);
            }

            if (observation != null) {
                observation.finish(finalStatus, result.answer(), null);
            }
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
            walWriter.emitEvent("run_finished", finishedPayload, "CANCELLED".equals(finalStatus) ? "CANCELLED" : "COMPLETED");
            metrics.recordSseProducerRun(actor.tenantId(), "CANCELLED".equals(finalStatus) ? "cancelled" : "completed");
        } catch (Exception ex) {
            walWriter.flushPendingDelta();
            RuntimeException runtimeEx = (ex instanceof RuntimeException re) ? re : new IllegalStateException(ex);
            String termState = TianjiSiAgentFlowExecutionService.terminalFailure(runtimeEx, cancelledFlag.get());
            if (observation != null) {
                observation.finish(termState, null, "CHAT_EXECUTION_FAILED");
            }
            log.warn("Chat turn execution failed chatId={} agentKey={} errorType={}",
                    session.chatId(), effectiveAgentKey, runtimeEx.getClass().getSimpleName());
            Map<String, Object> errPayload = new LinkedHashMap<>();
            errPayload.put("chatId", session.chatId());
            errPayload.put("runId", rootRunIdRef.get());
            String errorCode = "CHAT_EXECUTION_FAILED";
            if (runtimeEx instanceof top.egon.cola.component.common.core.exception.CommonException common
                    && common.getStatus().startsWith("RAG_")) {
                errorCode = common.getStatus();
            } else if (runtimeEx instanceof AgentLedgerException ledgerEx
                    && ledgerEx.code() == AgentErrorCodeEnum.TIANJI_BUDGET_EXCEEDED) {
                errorCode = AgentErrorCodeEnum.TIANJI_BUDGET_EXCEEDED.name();
            } else if ("CANCELLED".equals(termState)) {
                errorCode = "RUN_CANCELLED";
            }
            errPayload.put("code", errorCode);
            errPayload.put("message", "CANCELLED".equals(termState) ? "当前生成任务已停止。" : safeClientErrorMessage(runtimeEx));
            walWriter.emitEvent("error", errPayload, "CANCELLED".equals(termState) ? "CANCELLED" : "FAILED");
            metrics.recordSseProducerRun(actor.tenantId(), "CANCELLED".equals(termState) ? "cancelled" : "failed");
        } finally {
            String trackedRunId = rootRunIdRef.get();
            if (trackedRunId != null) {
                activeRuns.remove(trackedRunId);
            }
        }
    }

    private Duration maxStreamWait() {
        Duration exec = properties.getExecutionTimeout();
        if (exec == null || exec.isNegative() || exec.isZero()) {
            return Duration.ofSeconds(150);
        }
        return exec.plusSeconds(30);
    }

    private static void commitSseHeaders(@Nullable HttpServletResponse response) {
        if (response == null || response.isCommitted()) {
            return;
        }
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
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

    @Nullable
    private static ChatMessageVO findAssistantReplyByRunId(List<ChatMessageVO> messages, String runId) {
        for (ChatMessageVO msg : messages) {
            if ("assistant".equalsIgnoreCase(msg.role()) && runId.equals(msg.runId())) {
                return msg;
            }
        }
        return null;
    }

    private void replayExistingTurn(
            String chatId,
            ChatMessageVO assistantMsg,
            OutputStream out,
            boolean terminalOnly) throws IOException {
        long baseMillis = assistantMsg.createdAt() != null
                ? Math.max(1L, assistantMsg.createdAt().toEpochMilli())
                : System.currentTimeMillis();
        long seq = 0L;
        if (!terminalOnly) {
            Map<String, Object> started = new LinkedHashMap<>();
            started.put("chatId", chatId);
            started.put("runId", assistantMsg.runId());
            started.put("agentKey", assistantMsg.agentKey());
            started.put("agentDisplayName", assistantMsg.agentDisplayName());
            started.put("agentVersion", assistantMsg.agentVersion());
            started.put("depth", 0);
            started.put("idempotentReplay", true);
            started.put("timestamp", Instant.now().toString());
            writeReplayFrame(out, baseMillis + "-" + (seq++), "run_started", started);
            for (YaoguangHitVO citation : assistantMsg.citations()) {
                writeReplayFrame(out, baseMillis + "-" + (seq++), "citation", citation);
            }
            if (assistantMsg.searchEntryPointHtml() != null && !assistantMsg.searchEntryPointHtml().isBlank()) {
                writeReplayFrame(out, baseMillis + "-" + (seq++), "grounding_entry_point",
                        Map.of("html", assistantMsg.searchEntryPointHtml()));
            }
            for (ArtifactViewVO artifact : assistantMsg.artifacts()) {
                writeReplayFrame(out, baseMillis + "-" + (seq++), "artifact", artifact);
            }
            for (InstallProposalVO proposal : assistantMsg.installProposals()) {
                writeReplayFrame(out, baseMillis + "-" + (seq++), "install_proposal", proposal);
            }
            if (assistantMsg.content() != null && !assistantMsg.content().isEmpty()) {
                writeReplayFrame(out, baseMillis + "-" + (seq++), "delta", Map.of("content", assistantMsg.content()));
            }
        }
        Map<String, Object> finished = new LinkedHashMap<>();
        finished.put("chatId", chatId);
        finished.put("runId", assistantMsg.runId());
        finished.put("status", assistantMsg.status());
        finished.put("idempotentReplay", true);
        finished.put("message", assistantMsg);
        finished.put("ragExecution", assistantMsg.ragExecution());
        writeReplayFrame(out, baseMillis + "-" + seq, "run_finished", finished);
    }

    private void writeReplayFrame(OutputStream out, String entryId, String eventName, Object payload) throws IOException {
        String json = objectMapper.writeValueAsString(payload);
        TianjiChatStreamWalService.writeSseEntry(out, entryId, eventName, json);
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

    /**
     * Micro-batches rapid {@code delta} chunks (by char threshold or elapsed time window) before writing
     * to the Redis Stream WAL, and flushes immediately prior to any non-delta event.
     */
    static final class WalMicroBatchWriter {
        private final String chatId;
        private final String walId;
        private final TianjiChatStreamWalService walService;
        private final ObjectMapper objectMapper;
        private final long batchWindowNanos;
        private final int batchChars;
        private final StringBuilder pendingDelta = new StringBuilder();
        private long windowStartedNanos = 0L;

        WalMicroBatchWriter(
                String chatId,
                String walId,
                TianjiChatStreamWalService walService,
                ObjectMapper objectMapper,
                long batchWindowMs,
                int batchChars) {
            this.chatId = chatId;
            this.walId = walId;
            this.walService = walService;
            this.objectMapper = objectMapper;
            this.batchWindowNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0L, batchWindowMs));
            this.batchChars = Math.max(1, batchChars);
        }

        synchronized void appendDelta(String chunk) {
            if (chunk == null || chunk.isEmpty()) {
                return;
            }
            long now = System.nanoTime();
            if (pendingDelta.isEmpty()) {
                windowStartedNanos = now;
            }
            pendingDelta.append(chunk);
            if (pendingDelta.length() >= batchChars || (now - windowStartedNanos) >= batchWindowNanos) {
                flushPendingDeltaLocked();
            }
        }

        synchronized void flushPendingDelta() {
            flushPendingDeltaLocked();
        }

        synchronized void emitEvent(String eventName, Object payload, @Nullable String terminalStatus) {
            flushPendingDeltaLocked();
            writeEntryLocked(eventName, payload, terminalStatus);
        }

        private void flushPendingDeltaLocked() {
            if (pendingDelta.isEmpty()) {
                return;
            }
            String text = pendingDelta.toString();
            pendingDelta.setLength(0);
            writeEntryLocked("delta", Map.of("content", text), null);
        }

        private void writeEntryLocked(String eventName, Object payload, @Nullable String terminalStatus) {
            try {
                String json = objectMapper.writeValueAsString(payload);
                walService.appendFrame(chatId, walId, eventName, json, terminalStatus);
            } catch (Exception ex) {
                log.warn("Failed to append WAL frame chatId={} walId={} event={}: {}",
                        chatId, walId, eventName, ex.getClass().getSimpleName());
            }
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
