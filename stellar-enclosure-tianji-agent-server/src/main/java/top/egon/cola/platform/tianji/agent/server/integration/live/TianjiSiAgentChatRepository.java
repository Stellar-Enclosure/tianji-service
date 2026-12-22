package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.domain.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiAgentObjectStorageService.ArtifactViewVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiAgentObjectStorageService.AttachmentViewVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiExtensionOnboardingService.InstallProposalVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentFlowExecutionService.TokenUsageVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.YaoguangKnowledgeHttpClient.YaoguangHitVO;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeSqlHelper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Persists multi-turn SI Agent chat sessions and messages in {@code tianji_agent.agent_session}
 * ({@code app_name = 'tianji-si-chat'}), preserving full tenant, issuer, subject, and DataScope isolation
 * without requiring any new shared-database DDL migration.
 */
@Slf4j
public class TianjiSiAgentChatRepository {

    public static final String APP_NAME = "tianji-si-chat";
    private static final TypeReference<ChatStateRecordVO> STATE_TYPE = new TypeReference<>() {
    };

    @Nullable
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final Map<String, StoredMemoryRowVO> memoryStore = new ConcurrentHashMap<>();

    public TianjiSiAgentChatRepository(@Nullable JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper")
                .copy()
                .findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    public ChatSessionDetailVO insert(TrustedAgentActor actor, String chatId, ChatStateRecordVO state, Instant now) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(chatId, "chatId");
        Objects.requireNonNull(state, "state");
        String json = serializeState(state);
        if (jdbc == null) {
            memoryStore.put(memoryKey(actor, chatId), new StoredMemoryRowVO(actor, chatId, json, 1L, now, now));
            return toDetail(chatId, state, 1L, now, now);
        }
        jdbc.update("""
                        INSERT INTO tianji_agent.agent_session
                            (tenant_id, subject_type, subject_issuer, subject_id, app_name, session_id,
                             session_state, state_codec_version, revision, last_event_sequence,
                             org_id, dept_id, create_user_id, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), 1, 1, ?, ?, ?, ?, ?, ?)
                        """,
                actor.tenantId(),
                actor.subjectType().name(),
                actor.issuerFingerprint(),
                actor.subjectId(),
                APP_NAME,
                chatId,
                json,
                state.messages().size(),
                TianquanDataScopeContext.currentOrgId(),
                TianquanDataScopeContext.currentDeptId(),
                TianquanDataScopeSqlHelper.currentCreateUserId(actor.subjectId()),
                Timestamp.from(now),
                Timestamp.from(now));
        return toDetail(chatId, state, 1L, now, now);
    }

    public Optional<ChatSessionDetailVO> findById(TrustedAgentActor actor, String chatId) {
        Objects.requireNonNull(actor, "actor");
        if (chatId == null || chatId.isBlank()) {
            return Optional.empty();
        }
        String trimmedId = chatId.trim();
        if (jdbc == null) {
            StoredMemoryRowVO row = memoryStore.get(memoryKey(actor, trimmedId));
            if (row == null) {
                return Optional.empty();
            }
            return Optional.of(toDetail(trimmedId, deserializeState(row.json), row.revision, row.createdAt, row.updatedAt));
        }
        StringBuilder sql = new StringBuilder("""
                SELECT session_id, session_state::text AS session_state, revision, created_at, updated_at
                FROM tianji_agent.agent_session
                WHERE tenant_id = ? AND subject_type = ? AND subject_issuer = ? AND subject_id = ?
                  AND app_name = ? AND session_id = ?
                """);
        List<Object> params = new ArrayList<>(List.of(
                actor.tenantId(),
                actor.subjectType().name(),
                actor.issuerFingerprint(),
                actor.subjectId(),
                APP_NAME,
                trimmedId));
        TianquanDataScopeSqlHelper.appendReadPredicate(sql, params, TianquanDataScopeSqlHelper.SqlColumns.standard(""));
        List<ChatSessionDetailVO> rows = jdbc.query(sql.toString(), (rs, idx) -> {
            ChatStateRecordVO state = deserializeState(rs.getString("session_state"));
            return toDetail(
                    rs.getString("session_id"),
                    state,
                    rs.getLong("revision"),
                    rs.getTimestamp("created_at").toInstant(),
                    rs.getTimestamp("updated_at").toInstant());
        }, params.toArray());
        return rows.stream().findFirst();
    }

    public List<ChatSessionSummaryVO> listByOwner(TrustedAgentActor actor, int limit) {
        Objects.requireNonNull(actor, "actor");
        int boundedLimit = Math.max(1, limit);
        if (jdbc == null) {
            String prefix = actor.tenantId() + "|" + actor.subjectType().name() + "|"
                    + actor.issuerFingerprint() + "|" + actor.subjectId() + "|";
            return memoryStore.entrySet().stream()
                    .filter(e -> e.getKey().startsWith(prefix))
                    .map(Map.Entry::getValue)
                    .sorted(Comparator.comparing((StoredMemoryRowVO r) -> r.updatedAt).reversed())
                    .limit(boundedLimit)
                    .map(r -> toSummary(r.chatId, deserializeState(r.json), r.revision, r.createdAt, r.updatedAt))
                    .toList();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT session_id, session_state::text AS session_state, revision, created_at, updated_at
                FROM tianji_agent.agent_session
                WHERE tenant_id = ? AND subject_type = ? AND subject_issuer = ? AND subject_id = ?
                  AND app_name = ?
                """);
        List<Object> params = new ArrayList<>(List.of(
                actor.tenantId(),
                actor.subjectType().name(),
                actor.issuerFingerprint(),
                actor.subjectId(),
                APP_NAME));
        TianquanDataScopeSqlHelper.appendReadPredicate(sql, params, TianquanDataScopeSqlHelper.SqlColumns.standard(""));
        sql.append(" ORDER BY updated_at DESC, session_id DESC LIMIT ?");
        params.add(boundedLimit);
        return jdbc.query(sql.toString(), (rs, idx) -> {
            ChatStateRecordVO state = deserializeState(rs.getString("session_state"));
            return toSummary(
                    rs.getString("session_id"),
                    state,
                    rs.getLong("revision"),
                    rs.getTimestamp("created_at").toInstant(),
                    rs.getTimestamp("updated_at").toInstant());
        }, params.toArray());
    }

    public ChatSessionDetailVO updateState(
            TrustedAgentActor actor,
            String chatId,
            ChatStateRecordVO nextState,
            Instant now) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(chatId, "chatId");
        Objects.requireNonNull(nextState, "nextState");
        String trimmedId = chatId.trim();
        String json = serializeState(nextState);
        if (jdbc == null) {
            String key = memoryKey(actor, trimmedId);
            StoredMemoryRowVO updated = memoryStore.compute(key, (k, existing) -> {
                if (existing == null) {
                    return null;
                }
                return new StoredMemoryRowVO(actor, trimmedId, json, existing.revision + 1L, existing.createdAt, now);
            });
            if (updated == null) {
                throw new IllegalArgumentException("Chat session not found: " + trimmedId);
            }
            return toDetail(trimmedId, nextState, updated.revision, updated.createdAt, updated.updatedAt);
        }
        assertWriteAllowed(actor, trimmedId);
        int affected = jdbc.update("""
                        UPDATE tianji_agent.agent_session
                        SET session_state = CAST(? AS jsonb),
                            revision = revision + 1,
                            last_event_sequence = ?,
                            updated_at = ?
                        WHERE tenant_id = ? AND subject_type = ? AND subject_issuer = ? AND subject_id = ?
                          AND app_name = ? AND session_id = ?
                        """,
                json,
                nextState.messages().size(),
                Timestamp.from(now),
                actor.tenantId(),
                actor.subjectType().name(),
                actor.issuerFingerprint(),
                actor.subjectId(),
                APP_NAME,
                trimmedId);
        if (affected == 0) {
            throw new IllegalArgumentException("Chat session not found: " + trimmedId);
        }
        return findById(actor, trimmedId)
                .orElseGet(() -> toDetail(trimmedId, nextState, 1L, now, now));
    }

    public boolean compareAndUpdateRollingSummary(
            TrustedAgentActor actor,
            String chatId,
            long expectedRevision,
            RollingSummaryStateVO nextSummary,
            Instant now) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(chatId, "chatId");
        Objects.requireNonNull(nextSummary, "nextSummary");
        String trimmedId = chatId.trim();
        Optional<ChatSessionDetailVO> currentOpt = findById(actor, trimmedId);
        if (currentOpt.isEmpty() || currentOpt.get().revision() != expectedRevision) {
            return false;
        }
        ChatSessionDetailVO current = currentOpt.get();
        if (current.rollingSummary() != null
                && current.rollingSummary().summaryRevision() >= nextSummary.summaryRevision()) {
            return false;
        }
        ChatStateRecordVO mergedState = new ChatStateRecordVO(
                current.title(),
                current.agentKey(),
                current.kbIds(),
                current.messages(),
                nextSummary);
        String json = serializeState(mergedState);
        if (jdbc == null) {
            String key = memoryKey(actor, trimmedId);
            var casApplied = new java.util.concurrent.atomic.AtomicBoolean(false);
            memoryStore.computeIfPresent(key, (k, existing) -> {
                if (existing.revision != expectedRevision) {
                    return existing;
                }
                casApplied.set(true);
                return new StoredMemoryRowVO(actor, trimmedId, json, existing.revision + 1L, existing.createdAt, now);
            });
            return casApplied.get();
        }
        assertWriteAllowed(actor, trimmedId);
        int affected = jdbc.update("""
                        UPDATE tianji_agent.agent_session
                        SET session_state = CAST(? AS jsonb),
                            revision = revision + 1,
                            updated_at = ?
                        WHERE tenant_id = ? AND subject_type = ? AND subject_issuer = ? AND subject_id = ?
                          AND app_name = ? AND session_id = ? AND revision = ?
                        """,
                json,
                Timestamp.from(now),
                actor.tenantId(),
                actor.subjectType().name(),
                actor.issuerFingerprint(),
                actor.subjectId(),
                APP_NAME,
                trimmedId,
                expectedRevision);
        return affected == 1;
    }

    public Optional<RollingSummaryStateVO> mergeRollingSummaryWithRetry(
            TrustedAgentActor actor,
            String chatId,
            RollingSummaryStateVO candidate,
            Instant now) {
        for (int attempt = 0; attempt < 3; attempt++) {
            Optional<ChatSessionDetailVO> latestOpt = findById(actor, chatId);
            if (latestOpt.isEmpty()) {
                return Optional.empty();
            }
            ChatSessionDetailVO latest = latestOpt.get();
            long latestSumRev = latest.rollingSummary() == null ? 0L : latest.rollingSummary().summaryRevision();
            if (latestSumRev >= candidate.summaryRevision()) {
                return Optional.ofNullable(latest.rollingSummary());
            }
            if (compareAndUpdateRollingSummary(actor, chatId, latest.revision(), candidate, now)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    public boolean delete(TrustedAgentActor actor, String chatId) {
        Objects.requireNonNull(actor, "actor");
        if (chatId == null || chatId.isBlank()) {
            return false;
        }
        String trimmedId = chatId.trim();
        if (jdbc == null) {
            return memoryStore.remove(memoryKey(actor, trimmedId)) != null;
        }
        assertWriteAllowed(actor, trimmedId);
        int deleted = jdbc.update("""
                        DELETE FROM tianji_agent.agent_session
                        WHERE tenant_id = ? AND subject_type = ? AND subject_issuer = ? AND subject_id = ?
                          AND app_name = ? AND session_id = ?
                        """,
                actor.tenantId(),
                actor.subjectType().name(),
                actor.issuerFingerprint(),
                actor.subjectId(),
                APP_NAME,
                trimmedId);
        return deleted > 0;
    }

    private void assertWriteAllowed(TrustedAgentActor actor, String chatId) {
        if (jdbc == null) {
            return;
        }
        if (TianquanDataScopeContext.currentQueryScope() == null && TianquanDataScopeContext.currentActionScope() == null) {
            return;
        }
        List<RowScopeVO> rows = jdbc.query("""
                        SELECT org_id, dept_id, create_user_id
                        FROM tianji_agent.agent_session
                        WHERE tenant_id = ? AND subject_type = ? AND subject_issuer = ? AND subject_id = ?
                          AND app_name = ? AND session_id = ?
                        """,
                (rs, idx) -> new RowScopeVO(rs.getLong("org_id"), rs.getLong("dept_id"), rs.getString("create_user_id")),
                actor.tenantId(),
                actor.subjectType().name(),
                actor.issuerFingerprint(),
                actor.subjectId(),
                APP_NAME,
                chatId);
        if (!rows.isEmpty()) {
            RowScopeVO row = rows.getFirst();
            TianquanDataScopeContext.assertWriteAllowed(row.orgId(), row.deptId(), null, row.createUserId());
        }
    }

    private String serializeState(ChatStateRecordVO state) {
        try {
            return objectMapper.writeValueAsString(compactInlinePreviews(state));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize SI chat state", ex);
        }
    }

    private static ChatStateRecordVO compactInlinePreviews(ChatStateRecordVO state) {
        List<ChatMessageVO> compacted = state.messages().stream()
                .map(msg -> {
                    boolean hasInlineAtt = msg.attachments().stream()
                            .anyMatch(a -> a.previewUrl() != null && a.previewUrl().startsWith("data:"));
                    boolean hasInlineArt = msg.artifacts().stream()
                            .anyMatch(a -> a.previewUrl() != null && a.previewUrl().startsWith("data:"));
                    if (!hasInlineAtt && !hasInlineArt) {
                        return msg;
                    }
                    List<AttachmentViewVO> atts = msg.attachments().stream()
                            .map(a -> (a.previewUrl() != null && a.previewUrl().startsWith("data:"))
                                    ? new AttachmentViewVO(a.attachmentId(), a.name(), a.mimeType(), a.sizeBytes(),
                                    a.kind(), a.status(), null, a.downloadUrl(), a.transcriptText(), a.extractedPreview())
                                    : a)
                            .toList();
                    List<ArtifactViewVO> arts = msg.artifacts().stream()
                            .map(a -> (a.previewUrl() != null && a.previewUrl().startsWith("data:"))
                                    ? new ArtifactViewVO(a.artifactId(), a.fileName(), a.mimeType(), a.sizeBytes(),
                                    a.downloadUrl(), null, a.previewText(), a.createdAt())
                                    : a)
                            .toList();
                    return new ChatMessageVO(
                            msg.messageId(), msg.role(), msg.content(), msg.clientMessageId(), msg.runId(),
                            msg.agentKey(), msg.agentDisplayName(), msg.agentVersion(), msg.modelName(),
                            msg.activeSkillKey(), atts, msg.toolCalls(), msg.citations(), msg.searchEntryPointHtml(),
                            msg.installProposals(), arts, msg.usage(), msg.status(), msg.createdAt(), msg.ragExecution());
                })
                .toList();
        return new ChatStateRecordVO(state.title(), state.agentKey(), state.kbIds(), compacted, state.rollingSummary());
    }

    private ChatStateRecordVO deserializeState(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return new ChatStateRecordVO("新对话", "portal-general-assistant", List.of(), List.of());
        }
        try {
            return objectMapper.readValue(rawJson, STATE_TYPE);
        } catch (Exception ex) {
            log.warn("Failed to deserialize SI chat state: {}", ex.getMessage());
            return new ChatStateRecordVO("新对话", "portal-general-assistant", List.of(), List.of());
        }
    }

    private static ChatSessionDetailVO toDetail(
            String chatId,
            ChatStateRecordVO state,
            long revision,
            Instant createdAt,
            Instant updatedAt) {
        return new ChatSessionDetailVO(
                chatId,
                state.title(),
                state.agentKey(),
                state.kbIds(),
                state.messages(),
                revision,
                createdAt,
                updatedAt,
                state.rollingSummary());
    }

    private static ChatSessionSummaryVO toSummary(
            String chatId,
            ChatStateRecordVO state,
            long revision,
            Instant createdAt,
            Instant updatedAt) {
        String preview = "";
        List<ChatMessageVO> msgs = state.messages();
        if (!msgs.isEmpty()) {
            String last = msgs.getLast().content();
            preview = last == null ? "" : (last.length() <= 120 ? last : last.substring(0, 120));
        }
        return new ChatSessionSummaryVO(
                chatId,
                state.title(),
                state.agentKey(),
                state.kbIds(),
                msgs.size(),
                preview,
                revision,
                createdAt,
                updatedAt);
    }

    private static String memoryKey(TrustedAgentActor actor, String chatId) {
        return actor.tenantId() + "|" + actor.subjectType().name() + "|"
                + actor.issuerFingerprint() + "|" + actor.subjectId() + "|" + chatId;
    }

    private record RowScopeVO(long orgId, long deptId, String createUserId) {
    }

    private record StoredMemoryRowVO(
            TrustedAgentActor actor,
            String chatId,
            String json,
            long revision,
            Instant createdAt,
            Instant updatedAt) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ChatMessageVO(
            String messageId,
            String role,
            String content,
            @Nullable String clientMessageId,
            @Nullable String runId,
            @Nullable String agentKey,
            @Nullable String agentDisplayName,
            @Nullable Long agentVersion,
            @Nullable String modelName,
            @Nullable String activeSkillKey,
            List<AttachmentViewVO> attachments,
            List<TianjiAgentToolTraceVO> toolCalls,
            List<YaoguangHitVO> citations,
            @Nullable String searchEntryPointHtml,
            List<InstallProposalVO> installProposals,
            List<ArtifactViewVO> artifacts,
            @Nullable TokenUsageVO usage,
            String status,
            Instant createdAt,
            TianjiRagExecutionVO ragExecution) {

        public ChatMessageVO {
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
            toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
            citations = citations == null ? List.of() : List.copyOf(citations);
            installProposals = installProposals == null ? List.of() : List.copyOf(installProposals);
            artifacts = artifacts == null ? List.of() : List.copyOf(artifacts);
        }

        public ChatMessageVO(String messageId, String role, String content, String clientMessageId, String runId,
                String agentKey, String displayName, Long agentVersion, String modelName, String activeSkillKey,
                List<AttachmentViewVO> attachments, List<TianjiAgentToolTraceVO> tools, List<YaoguangHitVO> citations,
                String searchEntryPointHtml, List<InstallProposalVO> proposals, List<ArtifactViewVO> artifacts,
                TokenUsageVO usage, String status, Instant createdAt) {
            this(messageId, role, content, clientMessageId, runId, agentKey, displayName, agentVersion, modelName,
                    activeSkillKey, attachments, tools, citations, searchEntryPointHtml, proposals, artifacts,
                    usage, status, createdAt, null);
        }

        public ChatMessageVO(
                String messageId,
                String role,
                String content,
                @Nullable String clientMessageId,
                @Nullable String runId,
                @Nullable String agentKey,
                @Nullable String agentDisplayName,
                @Nullable Long agentVersion,
                @Nullable String modelName,
                List<TianjiAgentToolTraceVO> toolCalls,
                List<YaoguangHitVO> citations,
                @Nullable TokenUsageVO usage,
                String status,
                Instant createdAt) {
            this(messageId, role, content, clientMessageId, runId, agentKey, agentDisplayName, agentVersion,
                    modelName, null, List.of(), toolCalls, citations, null, List.of(), List.of(), usage, status, createdAt);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RollingSummaryStateVO(
            String summary,
            long summaryRevision,
            @Nullable String summarizedThroughTurnId,
            @Nullable String summaryModel,
            @Nullable String summaryPromptRef,
            @Nullable Instant updatedAt) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ChatStateRecordVO(
            String title,
            String agentKey,
            List<String> kbIds,
            List<ChatMessageVO> messages,
            @Nullable RollingSummaryStateVO rollingSummary) {

        public ChatStateRecordVO {
            title = (title == null || title.isBlank()) ? "新对话" : title.trim();
            agentKey = (agentKey == null || agentKey.isBlank()) ? "portal-general-assistant" : agentKey.trim();
            kbIds = kbIds == null ? List.of() : List.copyOf(kbIds);
            messages = messages == null ? List.of() : List.copyOf(messages);
        }

        public ChatStateRecordVO(
                String title,
                String agentKey,
                List<String> kbIds,
                List<ChatMessageVO> messages) {
            this(title, agentKey, kbIds, messages, null);
        }
    }

    public record ChatSessionSummaryVO(
            String chatId,
            String title,
            String agentKey,
            List<String> kbIds,
            int messageCount,
            String lastMessagePreview,
            long revision,
            Instant createdAt,
            Instant updatedAt) {
    }

    public record ActiveChatRunVO(
            String runId,
            String clientMessageId,
            String agentKey,
            @Nullable String agentDisplayName,
            @Nullable String userMessageId,
            String userMessageContent,
            @Nullable String activeSkillKey,
            String status,
            Instant startedAt) {
    }

    public record ChatSessionDetailVO(
            String chatId,
            String title,
            String agentKey,
            List<String> kbIds,
            List<ChatMessageVO> messages,
            long revision,
            Instant createdAt,
            Instant updatedAt,
            @Nullable RollingSummaryStateVO rollingSummary,
            @Nullable ActiveChatRunVO activeRun) {

        public ChatSessionDetailVO(
                String chatId,
                String title,
                String agentKey,
                List<String> kbIds,
                List<ChatMessageVO> messages,
                long revision,
                Instant createdAt,
                Instant updatedAt,
                @Nullable RollingSummaryStateVO rollingSummary) {
            this(chatId, title, agentKey, kbIds, messages, revision, createdAt, updatedAt, rollingSummary, null);
        }

        public ChatSessionDetailVO(
                String chatId,
                String title,
                String agentKey,
                List<String> kbIds,
                List<ChatMessageVO> messages,
                long revision,
                Instant createdAt,
                Instant updatedAt) {
            this(chatId, title, agentKey, kbIds, messages, revision, createdAt, updatedAt, null, null);
        }

        public ChatSessionDetailVO withActiveRun(@Nullable ActiveChatRunVO nextActiveRun) {
            return new ChatSessionDetailVO(
                    chatId, title, agentKey, kbIds, messages, revision, createdAt, updatedAt, rollingSummary, nextActiveRun);
        }
    }
}
