package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.lang.Nullable;
import org.springframework.transaction.support.TransactionTemplate;
import top.egon.cola.platform.tianji.agent.domain.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.domain.TrustedAgentActor;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeSqlHelper;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Dual-mode (JDBC + in-memory unit-test) repository backing Phase 3 governed dual-scope long-term memory.
 *
 * <p>Persists canonical fact/revision rows in {@code tianji_agent.agent_memory_scope},
 * {@code tianji_agent.agent_memory_entry}, and {@code tianji_agent.agent_memory_revision} (satisfying every V10
 * schema check constraint), 1024-dim {@code bge-m3} embeddings in {@code tianji_agent.agent_live_memory_embedding},
 * per-user profile sharing preference in {@code tianji_agent.agent_memory_user_preference}, and observability audit
 * logs in {@code tianji_agent.agent_memory_access_log}.
 *
 * <p>Every query and mutation strictly binds the caller's full {@code OwnerKey}
 * ({@code tenant_id + owner_issuer + owner_type + owner_id}). Cross-user reads or mutations are structurally impossible.
 */
@Slf4j
public class TianjiLiveMemoryRepository {

    public static final String PROFILE_SCOPE = "user:profile";
    public static final String AGENT_SCOPE_PREFIX = "agent:";
    private static final String DEFAULT_RETENTION_POLICY_REF = "tianji-memory-default@1";
    private static final String DEFAULT_MODEL_REF = "yuheng:bge-m3@1";
    private static final int EXPECTED_VECTOR_DIMENSIONS = 1_024;
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    @Nullable
    private final JdbcTemplate jdbc;
    @Nullable
    private final TransactionTemplate tx;
    private final ObjectMapper objectMapper;

    // In-memory unit-test stores (used only when DataSource is null)
    private final Map<String, StoredLiveMemoryVO> inlineEntries = new ConcurrentHashMap<>();
    private final Map<String, Map<Long, StoredRevisionSnapshotVO>> inlineRevisions = new ConcurrentHashMap<>();
    private final Map<String, Boolean> inlineProfilePrefs = new ConcurrentHashMap<>();
    private final List<MemoryAccessLogVO> inlineAccessLogs = new CopyOnWriteArrayList<>();
    private final AtomicLong inlineLogSeq = new AtomicLong(1L);

    public TianjiLiveMemoryRepository(@Nullable DataSource dataSource, ObjectMapper objectMapper) {
        if (dataSource != null) {
            this.jdbc = new JdbcTemplate(dataSource);
            this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        } else {
            this.jdbc = null;
            this.tx = null;
        }
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper")
                .copy()
                .findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    public static String agentScope(String agentKey) {
        if (agentKey == null || agentKey.isBlank()) {
            throw new IllegalArgumentException("agentKey is required for agent memory scope");
        }
        return AGENT_SCOPE_PREFIX + agentKey.trim();
    }

    public static String canonicalOwnerType(TrustedAgentActor actor) {
        return actor.subjectType() == TrustedAgentActor.SubjectType.USER ? "USER" : "APPLICATION";
    }

    public boolean isUserProfileEnabled(TrustedAgentActor actor) {
        Objects.requireNonNull(actor, "actor");
        String ownerType = canonicalOwnerType(actor);
        if (jdbc == null) {
            return inlineProfilePrefs.getOrDefault(ownerKey(actor), Boolean.TRUE);
        }
        List<Boolean> rows = jdbc.query("""
                        SELECT profile_enabled
                        FROM tianji_agent.agent_memory_user_preference
                        WHERE tenant_id = ? AND owner_issuer = ? AND owner_type = ? AND owner_id = ?
                        """,
                (rs, idx) -> rs.getBoolean("profile_enabled"),
                actor.tenantId(),
                actor.issuerFingerprint(),
                ownerType,
                actor.subjectId());
        return rows.isEmpty() || Boolean.TRUE.equals(rows.getFirst());
    }

    public ProfilePreferenceVO setUserProfileEnabled(TrustedAgentActor actor, boolean enabled, Instant now) {
        Objects.requireNonNull(actor, "actor");
        Instant ts = now == null ? Instant.now() : now;
        String ownerType = canonicalOwnerType(actor);
        if (jdbc == null) {
            inlineProfilePrefs.put(ownerKey(actor), enabled);
            return new ProfilePreferenceVO(enabled, ts);
        }
        jdbc.update("""
                        INSERT INTO tianji_agent.agent_memory_user_preference (
                            tenant_id, owner_issuer, owner_type, owner_id, profile_enabled, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, owner_issuer, owner_type, owner_id) DO UPDATE SET
                            profile_enabled = EXCLUDED.profile_enabled,
                            updated_at = EXCLUDED.updated_at
                        """,
                actor.tenantId(),
                actor.issuerFingerprint(),
                ownerType,
                actor.subjectId(),
                enabled,
                Timestamp.from(ts));
        return new ProfilePreferenceVO(enabled, ts);
    }

    public List<StoredLiveMemoryVO> listOwnedMemories(
            TrustedAgentActor actor,
            @Nullable String scopeId,
            @Nullable String stateFilter,
            @Nullable String keyword,
            int limit,
            Instant now) {
        Objects.requireNonNull(actor, "actor");
        int bounded = Math.max(1, Math.min(500, limit));
        Instant ts = now == null ? Instant.now() : now;
        String normalizedScope = (scopeId == null || scopeId.isBlank()) ? null : scopeId.trim();
        String normalizedState = (stateFilter == null || stateFilter.isBlank() || "ALL".equalsIgnoreCase(stateFilter))
                ? null
                : stateFilter.trim().toUpperCase(Locale.ROOT);
        String kw = (keyword == null || keyword.isBlank()) ? null : keyword.trim().toLowerCase(Locale.ROOT);

        List<StoredLiveMemoryVO> base;
        if (jdbc == null) {
            String prefix = ownerKey(actor) + "|";
            base = inlineEntries.entrySet().stream()
                    .filter(e -> e.getKey().startsWith(prefix))
                    .map(Map.Entry::getValue)
                    .filter(m -> normalizedScope == null || normalizedScope.equals(m.scopeId()))
                    .filter(m -> normalizedState == null || normalizedState.equals(m.state()))
                    .filter(m -> !"ACTIVE".equals(normalizedState) || m.expiresAt().isAfter(ts))
                    .filter(m -> kw == null || (m.text() != null && m.text().toLowerCase(Locale.ROOT).contains(kw))
                            || (m.topicKey() != null && m.topicKey().toLowerCase(Locale.ROOT).contains(kw)))
                    .sorted(Comparator.comparing(StoredLiveMemoryVO::updatedAt).reversed())
                    .limit(bounded)
                    .toList();
        } else {
            String ownerType = canonicalOwnerType(actor);
            StringBuilder sql = new StringBuilder("""
                    SELECT e.scope_id, e.memory_id, e.kind, e.current_revision, e.state,
                           e.content_sha256, e.confirmed, e.sensitivity, e.retention_policy_ref,
                           e.index_model_ref, e.effective_at, e.expires_at, e.created_at, e.updated_at, e.retired_at,
                           r.supersedes_revision, r.confidence, r.reason_code,
                           r.content_json::text AS content_json, r.source_json::text AS source_json
                    FROM tianji_agent.agent_memory_entry e
                    JOIN tianji_agent.agent_memory_revision r
                      ON r.tenant_id = e.tenant_id
                     AND r.owner_issuer = e.owner_issuer
                     AND r.owner_type = e.owner_type
                     AND r.owner_id = e.owner_id
                     AND r.scope_id = e.scope_id
                     AND r.memory_id = e.memory_id
                     AND r.revision = e.current_revision
                    WHERE e.tenant_id = ? AND e.owner_issuer = ? AND e.owner_type = ? AND e.owner_id = ?
                    """);
            List<Object> params = new ArrayList<>();
            params.add(actor.tenantId());
            params.add(actor.issuerFingerprint());
            params.add(ownerType);
            params.add(actor.subjectId());
            if (normalizedScope != null) {
                sql.append(" AND e.scope_id = ?");
                params.add(normalizedScope);
            }
            if (normalizedState != null) {
                sql.append(" AND e.state = ?");
                params.add(normalizedState);
                if ("ACTIVE".equals(normalizedState)) {
                    sql.append(" AND e.expires_at > ?");
                    params.add(Timestamp.from(ts));
                }
            }
            if (kw != null) {
                sql.append(" AND LOWER(COALESCE(r.content_json->>'text', '')) LIKE ?");
                params.add("%" + kw.replace("%", "\\%").replace("_", "\\_") + "%");
            }
            sql.append(" ORDER BY e.updated_at DESC, e.memory_id DESC LIMIT ?");
            params.add(bounded);
            base = jdbc.query(sql.toString(), (rs, idx) -> mapStoredMemoryRow(rs), params.toArray());
        }
        return enrichWithRecallStats(actor, base);
    }

    public List<ScoredMemoryCandidateVO> queryActiveForRecall(
            TrustedAgentActor actor,
            String scopeId,
            @Nullable float[] queryVector,
            int limit,
            Instant now) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(scopeId, "scopeId");
        int bounded = Math.max(1, Math.min(200, limit));
        Instant ts = now == null ? Instant.now() : now;

        if (jdbc == null) {
            List<StoredLiveMemoryVO> active = listOwnedMemories(actor, scopeId, "ACTIVE", null, bounded, ts);
            List<ScoredMemoryCandidateVO> out = new ArrayList<>();
            for (StoredLiveMemoryVO item : active) {
                double cosine = (queryVector != null && item.embedding() != null
                        && queryVector.length == item.embedding().length)
                        ? cosineSimilarity(queryVector, item.embedding())
                        : 0.5d;
                out.add(new ScoredMemoryCandidateVO(item, cosine));
            }
            return out;
        }

        String ownerType = canonicalOwnerType(actor);
        if (queryVector != null && queryVector.length == EXPECTED_VECTOR_DIMENSIONS) {
            String pgVectorLiteral = formatVectorLiteral(queryVector);
            return jdbc.query("""
                            SELECT e.scope_id, e.memory_id, e.kind, e.current_revision, e.state,
                                   e.content_sha256, e.confirmed, e.sensitivity, e.retention_policy_ref,
                                   e.index_model_ref, e.effective_at, e.expires_at, e.created_at, e.updated_at, e.retired_at,
                                   r.supersedes_revision, r.confidence, r.reason_code,
                                   r.content_json::text AS content_json, r.source_json::text AS source_json,
                                   CASE WHEN v.embedding IS NOT NULL
                                        THEN GREATEST(0.0, 1.0 - (v.embedding OPERATOR(public.<=>) CAST(? AS public.vector)))
                                        ELSE 0.35 END AS vector_similarity
                            FROM tianji_agent.agent_memory_entry e
                            JOIN tianji_agent.agent_memory_revision r
                              ON r.tenant_id = e.tenant_id
                             AND r.owner_issuer = e.owner_issuer
                             AND r.owner_type = e.owner_type
                             AND r.owner_id = e.owner_id
                             AND r.scope_id = e.scope_id
                             AND r.memory_id = e.memory_id
                             AND r.revision = e.current_revision
                            LEFT JOIN tianji_agent.agent_live_memory_embedding v
                              ON v.tenant_id = e.tenant_id
                             AND v.owner_issuer = e.owner_issuer
                             AND v.owner_type = e.owner_type
                             AND v.owner_id = e.owner_id
                             AND v.scope_id = e.scope_id
                             AND v.memory_id = e.memory_id
                            WHERE e.tenant_id = ? AND e.owner_issuer = ? AND e.owner_type = ? AND e.owner_id = ?
                              AND e.scope_id = ?
                              AND e.state = 'ACTIVE' AND e.confirmed
                              AND e.effective_at <= ? AND e.expires_at > ?
                            ORDER BY vector_similarity DESC, e.updated_at DESC
                            LIMIT ?
                            """,
                    (rs, idx) -> new ScoredMemoryCandidateVO(
                            mapStoredMemoryRow(rs),
                            rs.getDouble("vector_similarity")),
                    pgVectorLiteral,
                    actor.tenantId(),
                    actor.issuerFingerprint(),
                    ownerType,
                    actor.subjectId(),
                    scopeId.trim(),
                    Timestamp.from(ts),
                    Timestamp.from(ts),
                    bounded);
        }

        List<StoredLiveMemoryVO> rows = listOwnedMemories(actor, scopeId, "ACTIVE", null, bounded, ts);
        return rows.stream().map(m -> new ScoredMemoryCandidateVO(m, 0.4d)).toList();
    }

    public Optional<StoredLiveMemoryVO> findOwnedEntry(
            TrustedAgentActor actor,
            String scopeId,
            String memoryId) {
        Objects.requireNonNull(actor, "actor");
        if (scopeId == null || scopeId.isBlank() || memoryId == null || memoryId.isBlank()) {
            return Optional.empty();
        }
        if (jdbc == null) {
            return Optional.ofNullable(inlineEntries.get(entryKey(actor, scopeId.trim(), memoryId.trim())));
        }
        String ownerType = canonicalOwnerType(actor);
        List<StoredLiveMemoryVO> rows = jdbc.query("""
                        SELECT e.scope_id, e.memory_id, e.kind, e.current_revision, e.state,
                               e.content_sha256, e.confirmed, e.sensitivity, e.retention_policy_ref,
                               e.index_model_ref, e.effective_at, e.expires_at, e.created_at, e.updated_at, e.retired_at,
                               r.supersedes_revision, r.confidence, r.reason_code,
                               r.content_json::text AS content_json, r.source_json::text AS source_json
                        FROM tianji_agent.agent_memory_entry e
                        JOIN tianji_agent.agent_memory_revision r
                          ON r.tenant_id = e.tenant_id
                         AND r.owner_issuer = e.owner_issuer
                         AND r.owner_type = e.owner_type
                         AND r.owner_id = e.owner_id
                         AND r.scope_id = e.scope_id
                         AND r.memory_id = e.memory_id
                         AND r.revision = e.current_revision
                        WHERE e.tenant_id = ? AND e.owner_issuer = ? AND e.owner_type = ? AND e.owner_id = ?
                          AND e.scope_id = ? AND e.memory_id = ?
                        """,
                (rs, idx) -> mapStoredMemoryRow(rs),
                actor.tenantId(),
                actor.issuerFingerprint(),
                ownerType,
                actor.subjectId(),
                scopeId.trim(),
                memoryId.trim());
        return rows.stream().findFirst();
    }

    public UpsertOutcomeVO upsertActiveMemory(
            TrustedAgentActor actor,
            MemoryWriteSpecVO spec,
            int maxActiveEntries,
            Duration ttl,
            Instant now) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(spec, "spec");
        Instant ts = now == null ? Instant.now() : now;
        Duration effectiveTtl = (ttl == null || ttl.isNegative() || ttl.isZero()) ? Duration.ofDays(180) : ttl;
        String canonicalKind = normalizeCanonicalKind(spec.kind());
        String contentJson = buildContentJson(spec);
        String contentSha = sha256Hex(contentJson);
        String evidenceSha = sha256Hex(spec.evidenceText() == null ? spec.text() : spec.evidenceText());
        String sourceJson = buildSourceJson(evidenceSha, spec.sourceReference(), spec.sourceRunId(), spec.sourceEventId());
        String retentionRef = (spec.retentionPolicyRef() == null || spec.retentionPolicyRef().isBlank())
                ? DEFAULT_RETENTION_POLICY_REF
                : spec.retentionPolicyRef().trim();
        String modelRef = (spec.modelRef() == null || spec.modelRef().isBlank())
                ? DEFAULT_MODEL_REF
                : spec.modelRef().trim();

        if (jdbc == null || tx == null) {
            return upsertInline(actor, spec, canonicalKind, contentJson, contentSha, evidenceSha,
                    retentionRef, modelRef, maxActiveEntries, effectiveTtl, ts);
        }

        String ownerType = canonicalOwnerType(actor);
        return Objects.requireNonNull(tx.execute(status -> {
            ensureScopeLocked(actor, ownerType, spec.scopeId(), ts);

            // 1. Exact duplicate check by (kind, content_sha256) among ACTIVE/CANDIDATE entries
            List<StoredLiveMemoryVO> exactDup = jdbc.query("""
                            SELECT e.scope_id, e.memory_id, e.kind, e.current_revision, e.state,
                                   e.content_sha256, e.confirmed, e.sensitivity, e.retention_policy_ref,
                                   e.index_model_ref, e.effective_at, e.expires_at, e.created_at, e.updated_at, e.retired_at,
                                   r.supersedes_revision, r.confidence, r.reason_code,
                                   r.content_json::text AS content_json, r.source_json::text AS source_json
                            FROM tianji_agent.agent_memory_entry e
                            JOIN tianji_agent.agent_memory_revision r
                              ON r.tenant_id = e.tenant_id AND r.owner_issuer = e.owner_issuer
                             AND r.owner_type = e.owner_type AND r.owner_id = e.owner_id
                             AND r.scope_id = e.scope_id AND r.memory_id = e.memory_id
                             AND r.revision = e.current_revision
                            WHERE e.tenant_id = ? AND e.owner_issuer = ? AND e.owner_type = ? AND e.owner_id = ?
                              AND e.scope_id = ? AND e.kind = ? AND e.content_sha256 = ?
                              AND e.state IN ('CANDIDATE', 'ACTIVE')
                            FOR UPDATE OF e
                            """,
                    (rs, idx) -> mapStoredMemoryRow(rs),
                    actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(),
                    spec.scopeId(), canonicalKind, contentSha);
            if (!exactDup.isEmpty()) {
                return new UpsertOutcomeVO("DEDUPLICATED", exactDup.getFirst(), List.of());
            }

            // 2. Topic conflict or explicit target memoryId -> CORRECT (supersede revision)
            StoredLiveMemoryVO conflictTarget = findConflictTargetLocked(
                    actor, ownerType, spec.scopeId(), spec.conflictMemoryId(), spec.topicKey(), ts);
            if (conflictTarget != null) {
                StoredLiveMemoryVO corrected = performCorrectionInTx(
                        actor, ownerType, conflictTarget, contentJson, contentSha, sourceJson, evidenceSha,
                        spec.confidence(), spec.sensitivity(), modelRef, spec.embedding(),
                        "AUTO_SUPERSEDED", spec, ts);
                return new UpsertOutcomeVO("CORRECTED", corrected, List.of());
            }

            // 3. Enforce per-scope active capacity via LRU expiry before insert
            List<String> expiredIds = enforceCapacityLruInTx(
                    actor, ownerType, spec.scopeId(), Math.max(1, maxActiveEntries), ts);

            // 4. Insert brand-new ACTIVE entry + revision 1 (DEFERRABLE INITIALLY DEFERRED FK commits at tx end)
            Instant expiresAt = ts.plus(effectiveTtl);
            jdbc.update("""
                            INSERT INTO tianji_agent.agent_memory_entry (
                                tenant_id, owner_issuer, owner_type, owner_id, scope_id, memory_id,
                                kind, current_revision, state, content_sha256, confirmed, sensitivity,
                                retention_policy_ref, index_model_ref, effective_at, expires_at,
                                created_at, updated_at, retired_at
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, 1, 'ACTIVE', ?, TRUE, ?, ?, ?, ?, ?, ?, ?, NULL)
                            """,
                    actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(),
                    spec.scopeId(), spec.memoryId(), canonicalKind, contentSha, spec.sensitivity(),
                    retentionRef, modelRef, Timestamp.from(ts), Timestamp.from(expiresAt),
                    Timestamp.from(ts), Timestamp.from(ts));

            jdbc.update("""
                            INSERT INTO tianji_agent.agent_memory_revision (
                                tenant_id, owner_issuer, owner_type, owner_id, scope_id, memory_id,
                                revision, supersedes_revision, state, content_json, source_json,
                                content_sha256, source_evidence_sha256, source_actor_sha256,
                                confidence, confirmed, sensitivity, retention_policy_ref, index_model_ref,
                                effective_at, expires_at, written_at, reason_code, redacted_at
                            ) VALUES (
                                ?, ?, ?, ?, ?, ?,
                                1, NULL, 'ACTIVE', CAST(? AS jsonb), CAST(? AS jsonb),
                                ?, ?, ?,
                                ?, TRUE, ?, ?, ?,
                                ?, ?, ?, 'AUTO_CONFIRMED', NULL
                            )
                            """,
                    actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(),
                    spec.scopeId(), spec.memoryId(),
                    contentJson, sourceJson,
                    contentSha, evidenceSha, actor.identityFingerprint(),
                    scaleConfidence(spec.confidence()), spec.sensitivity(), retentionRef, modelRef,
                    Timestamp.from(ts), Timestamp.from(expiresAt), Timestamp.from(ts));

            upsertEmbeddingInTx(actor, ownerType, spec.scopeId(), spec.memoryId(), 1L, modelRef, contentSha, spec.embedding(), ts);

            StoredLiveMemoryVO created = new StoredLiveMemoryVO(
                    spec.scopeId(),
                    spec.memoryId(),
                    canonicalKind,
                    spec.subKind(),
                    spec.topicKey(),
                    spec.text(),
                    1L,
                    null,
                    "ACTIVE",
                    spec.confidence(),
                    spec.sensitivity(),
                    spec.sourceAgentKey(),
                    spec.sourceChatId(),
                    spec.sourceRunId(),
                    "AUTO_CONFIRMED",
                    ts,
                    ts,
                    expiresAt,
                    null,
                    0L,
                    List.of(),
                    spec.embedding());
            return new UpsertOutcomeVO("CREATED", created, expiredIds);
        }));
    }

    public StoredLiveMemoryVO correctOwnedMemory(
            TrustedAgentActor actor,
            String scopeId,
            String memoryId,
            String newText,
            @Nullable float[] newEmbedding,
            String reasonCode,
            @Nullable String sourceRunId,
            Instant now) {
        Objects.requireNonNull(actor, "actor");
        Instant ts = now == null ? Instant.now() : now;
        StoredLiveMemoryVO current = findOwnedEntry(actor, scopeId, memoryId)
                .orElseThrow(() -> new AgentLedgerException(
                        AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                        "Memory entry not found: " + memoryId));
        if (!"ACTIVE".equals(current.state())) {
            throw new AgentLedgerException(
                    AgentErrorCodeEnum.TIANJI_IDEMPOTENCY_CONFLICT,
                    "Only ACTIVE memory entries can be edited: " + memoryId);
        }
        MemoryWriteSpecVO spec = new MemoryWriteSpecVO(
                current.scopeId(),
                current.memoryId(),
                current.kind(),
                current.subKind(),
                current.topicKey(),
                newText.trim(),
                1.0d,
                current.sensitivity(),
                current.sourceAgentKey(),
                current.sourceChatId(),
                sourceRunId,
                sourceRunId == null ? null : ("edit-" + current.revision()),
                "user-memory-center",
                newText.trim(),
                DEFAULT_RETENTION_POLICY_REF,
                DEFAULT_MODEL_REF,
                null,
                newEmbedding);
        String contentJson = buildContentJson(spec);
        String contentSha = sha256Hex(contentJson);
        String evidenceSha = sha256Hex(newText.trim());
        String sourceJson = buildSourceJson(evidenceSha, "user-memory-center", spec.sourceRunId(), spec.sourceEventId());
        String safeReason = sanitizeReasonCode(reasonCode, "USER_EDITED");

        if (jdbc == null || tx == null) {
            long nextRev = current.revision() + 1L;
            StoredLiveMemoryVO updated = new StoredLiveMemoryVO(
                    current.scopeId(),
                    current.memoryId(),
                    current.kind(),
                    current.subKind(),
                    current.topicKey(),
                    newText.trim(),
                    nextRev,
                    current.revision(),
                    "ACTIVE",
                    1.0d,
                    current.sensitivity(),
                    current.sourceAgentKey(),
                    current.sourceChatId(),
                    sourceRunId == null ? current.sourceRunId() : sourceRunId,
                    safeReason,
                    current.createdAt(),
                    ts,
                    current.expiresAt(),
                    current.lastRecalledAt(),
                    current.recallCount(),
                    current.recalledByAgents(),
                    newEmbedding);
            String key = entryKey(actor, scopeId.trim(), memoryId.trim());
            inlineEntries.put(key, updated);
            inlineRevisions.computeIfAbsent(key, k -> new ConcurrentHashMap<>())
                    .put(nextRev, new StoredRevisionSnapshotVO(nextRev, current.revision(), newText.trim(), current.subKind(), current.topicKey(),
                            current.sourceAgentKey(), current.sourceChatId(), updated.sourceRunId()));
            return updated;
        }

        String ownerType = canonicalOwnerType(actor);
        return Objects.requireNonNull(tx.execute(status -> {
            ensureScopeLocked(actor, ownerType, scopeId.trim(), ts);
            StoredLiveMemoryVO locked = findOwnedEntry(actor, scopeId.trim(), memoryId.trim())
                    .orElseThrow(() -> new AgentLedgerException(
                            AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND, "Memory entry not found"));
            if (locked.contentSha256() != null && locked.contentSha256().equals(contentSha)) {
                return locked;
            }
            return performCorrectionInTx(
                    actor, ownerType, locked, contentJson, contentSha, sourceJson, evidenceSha,
                    1.0d, locked.sensitivity(), DEFAULT_MODEL_REF, newEmbedding, safeReason, spec, ts);
        }));
    }

    public StoredLiveMemoryVO forgetOwnedMemory(
            TrustedAgentActor actor,
            String scopeId,
            String memoryId,
            String reasonCode,
            Instant now) {
        Objects.requireNonNull(actor, "actor");
        Instant ts = now == null ? Instant.now() : now;
        String safeReason = sanitizeReasonCode(reasonCode, "USER_FORGOTTEN");
        StoredLiveMemoryVO existing = findOwnedEntry(actor, scopeId, memoryId)
                .orElseThrow(() -> new AgentLedgerException(
                        AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                        "Memory entry not found: " + memoryId));
        if ("FORGOTTEN".equals(existing.state())) {
            return existing;
        }

        if (jdbc == null || tx == null) {
            long nextRev = existing.revision() + 1L;
            StoredLiveMemoryVO forgotten = new StoredLiveMemoryVO(
                    existing.scopeId(),
                    existing.memoryId(),
                    existing.kind(),
                    existing.subKind(),
                    existing.topicKey(),
                    null,
                    nextRev,
                    existing.revision(),
                    "FORGOTTEN",
                    existing.confidence(),
                    existing.sensitivity(),
                    existing.sourceAgentKey(),
                    existing.sourceChatId(),
                    existing.sourceRunId(),
                    safeReason,
                    existing.createdAt(),
                    ts,
                    existing.expiresAt(),
                    existing.lastRecalledAt(),
                    existing.recallCount(),
                    existing.recalledByAgents(),
                    null);
            String key = entryKey(actor, scopeId.trim(), memoryId.trim());
            inlineEntries.put(key, forgotten);
            inlineRevisions.remove(key);
            return forgotten;
        }

        String ownerType = canonicalOwnerType(actor);
        return Objects.requireNonNull(tx.execute(status -> {
            ensureScopeLocked(actor, ownerType, scopeId.trim(), ts);
            retireEntryInTx(actor, ownerType, scopeId.trim(), memoryId.trim(), "FORGOTTEN", safeReason, ts);
            return new StoredLiveMemoryVO(
                    existing.scopeId(),
                    existing.memoryId(),
                    existing.kind(),
                    existing.subKind(),
                    existing.topicKey(),
                    null,
                    existing.revision() + 1L,
                    existing.revision(),
                    "FORGOTTEN",
                    existing.confidence(),
                    existing.sensitivity(),
                    existing.sourceAgentKey(),
                    existing.sourceChatId(),
                    existing.sourceRunId(),
                    safeReason,
                    existing.createdAt(),
                    ts,
                    existing.expiresAt(),
                    existing.lastRecalledAt(),
                    existing.recallCount(),
                    existing.recalledByAgents(),
                    null);
        }));
    }

    public Optional<StoredRevisionSnapshotVO> findSupersededRevisionText(
            TrustedAgentActor actor,
            String scopeId,
            String memoryId,
            long revision) {
        Objects.requireNonNull(actor, "actor");
        if (revision <= 0L) {
            return Optional.empty();
        }
        if (jdbc == null) {
            Map<Long, StoredRevisionSnapshotVO> revMap = inlineRevisions.get(entryKey(actor, scopeId, memoryId));
            return revMap == null ? Optional.empty() : Optional.ofNullable(revMap.get(revision));
        }
        String ownerType = canonicalOwnerType(actor);
        List<StoredRevisionSnapshotVO> rows = jdbc.query("""
                        SELECT revision, supersedes_revision, content_json::text AS content_json
                        FROM tianji_agent.agent_memory_revision
                        WHERE tenant_id = ? AND owner_issuer = ? AND owner_type = ? AND owner_id = ?
                          AND scope_id = ? AND memory_id = ? AND revision = ?
                          AND content_json IS NOT NULL
                        """,
                (rs, idx) -> {
                    Map<String, Object> content = parseJsonMap(rs.getString("content_json"));
                    String text = stringOrNull(content.get("text"));
                    @SuppressWarnings("unchecked")
                    Map<String, Object> facts = content.get("facts") instanceof Map<?, ?> m
                            ? (Map<String, Object>) m
                            : Map.of();
                    Long sup = rs.getObject("supersedes_revision") == null ? null : rs.getLong("supersedes_revision");
                    return new StoredRevisionSnapshotVO(
                            rs.getLong("revision"),
                            sup,
                            text,
                            stringOrNull(facts.get("subKind")),
                            stringOrNull(facts.get("topicKey")),
                            stringOrNull(facts.get("sourceAgentKey")),
                            stringOrNull(facts.get("sourceChatId")),
                            stringOrNull(facts.get("sourceRunId")));
                },
                actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(),
                scopeId.trim(), memoryId.trim(), revision);
        return rows.stream().findFirst();
    }

    public void appendAccessLog(TrustedAgentActor actor, AppendAccessLogVO logEntry) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(logEntry, "logEntry");
        Instant ts = logEntry.createdAt() == null ? Instant.now() : logEntry.createdAt();
        String ownerType = canonicalOwnerType(actor);
        if (jdbc == null) {
            inlineAccessLogs.add(new MemoryAccessLogVO(
                    inlineLogSeq.getAndIncrement(),
                    actor.tenantId(),
                    ownerType,
                    actor.subjectId(),
                    logEntry.scopeId(),
                    logEntry.memoryId(),
                    logEntry.memoryRevision(),
                    logEntry.agentKey() == null ? "" : logEntry.agentKey(),
                    logEntry.chatId(),
                    logEntry.runId(),
                    logEntry.action(),
                    logEntry.reasonCode(),
                    logEntry.score(),
                    logEntry.confidence(),
                    logEntry.details() == null ? Map.of() : logEntry.details(),
                    ts));
            return;
        }
        long orgId = TianquanDataScopeContext.currentOrgId();
        long deptId = TianquanDataScopeContext.currentDeptId();
        String createUserId = TianquanDataScopeSqlHelper.currentCreateUserId(actor.subjectId());
        jdbc.update("""
                        INSERT INTO tianji_agent.agent_memory_access_log (
                            tenant_id, owner_issuer, owner_type, owner_id, scope_id,
                            memory_id, memory_revision, agent_key, chat_id, run_id,
                            action, reason_code, score, confidence, details,
                            org_id, dept_id, create_user_id, created_at
                        ) VALUES (
                            ?, ?, ?, ?, ?,
                            ?, ?, ?, ?, ?,
                            ?, ?, ?, ?, CAST(? AS jsonb),
                            ?, ?, ?, ?
                        )
                        """,
                actor.tenantId(),
                actor.issuerFingerprint(),
                ownerType,
                actor.subjectId(),
                logEntry.scopeId(),
                logEntry.memoryId(),
                logEntry.memoryRevision(),
                logEntry.agentKey() == null ? "" : logEntry.agentKey(),
                logEntry.chatId(),
                logEntry.runId(),
                logEntry.action(),
                logEntry.reasonCode(),
                logEntry.score(),
                logEntry.confidence(),
                writeJson(logEntry.details() == null ? Map.of() : logEntry.details()),
                orgId,
                deptId,
                createUserId,
                Timestamp.from(ts));
    }

    public List<MemoryAccessLogVO> listOwnedAccessLogs(
            TrustedAgentActor actor,
            @Nullable String scopeId,
            @Nullable String runId,
            @Nullable String action,
            int limit) {
        Objects.requireNonNull(actor, "actor");
        int bounded = Math.max(1, Math.min(200, limit));
        String ownerType = canonicalOwnerType(actor);
        String trimmedScope = (scopeId == null || scopeId.isBlank()) ? null : scopeId.trim();
        String trimmedRun = (runId == null || runId.isBlank()) ? null : runId.trim();
        String trimmedAction = (action == null || action.isBlank()) ? null : action.trim().toUpperCase(Locale.ROOT);

        if (jdbc == null) {
            return inlineAccessLogs.stream()
                    .filter(l -> l.tenantId() == actor.tenantId()
                            && ownerType.equals(l.ownerType())
                            && actor.subjectId().equals(l.ownerId()))
                    .filter(l -> trimmedScope == null || trimmedScope.equals(l.scopeId()))
                    .filter(l -> trimmedRun == null || trimmedRun.equals(l.runId()))
                    .filter(l -> trimmedAction == null || trimmedAction.equals(l.action()))
                    .sorted(Comparator.comparing(MemoryAccessLogVO::createdAt).reversed()
                            .thenComparing(Comparator.comparingLong(MemoryAccessLogVO::logId).reversed()))
                    .limit(bounded)
                    .toList();
        }

        StringBuilder sql = new StringBuilder("""
                SELECT log_id, tenant_id, owner_type, owner_id, scope_id,
                       memory_id, memory_revision, agent_key, chat_id, run_id,
                       action, reason_code, score, confidence, details::text AS details, created_at
                FROM tianji_agent.agent_memory_access_log
                WHERE tenant_id = ? AND owner_issuer = ? AND owner_type = ? AND owner_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(actor.tenantId());
        params.add(actor.issuerFingerprint());
        params.add(ownerType);
        params.add(actor.subjectId());
        if (trimmedScope != null) {
            sql.append(" AND scope_id = ?");
            params.add(trimmedScope);
        }
        if (trimmedRun != null) {
            sql.append(" AND run_id = ?");
            params.add(trimmedRun);
        }
        if (trimmedAction != null) {
            sql.append(" AND action = ?");
            params.add(trimmedAction);
        }
        sql.append(" ORDER BY created_at DESC, log_id DESC LIMIT ?");
        params.add(bounded);

        return jdbc.query(sql.toString(), (rs, idx) -> new MemoryAccessLogVO(
                rs.getLong("log_id"),
                rs.getLong("tenant_id"),
                rs.getString("owner_type"),
                rs.getString("owner_id"),
                rs.getString("scope_id"),
                rs.getString("memory_id"),
                rs.getObject("memory_revision") == null ? null : rs.getLong("memory_revision"),
                rs.getString("agent_key"),
                rs.getString("chat_id"),
                rs.getString("run_id"),
                rs.getString("action"),
                rs.getString("reason_code"),
                rs.getObject("score") == null ? null : rs.getDouble("score"),
                rs.getObject("confidence") == null ? null : rs.getDouble("confidence"),
                parseJsonMap(rs.getString("details")),
                rs.getTimestamp("created_at").toInstant()), params.toArray());
    }

    public Map<String, Long> countDataScopeBoundedGateDropsByAgent(long tenantId) {
        if (jdbc == null) {
            Map<String, Long> out = new LinkedHashMap<>();
            for (MemoryAccessLogVO row : inlineAccessLogs) {
                if (row.tenantId() == tenantId && "DROP_GATE".equals(row.action()) && !row.agentKey().isBlank()) {
                    out.merge(row.agentKey(), 1L, Long::sum);
                }
            }
            return out;
        }
        StringBuilder sql = new StringBuilder("""
                SELECT l.agent_key, COUNT(*) AS cnt
                FROM tianji_agent.agent_memory_access_log l
                WHERE l.tenant_id = ? AND l.action = 'DROP_GATE' AND l.agent_key <> ''
                """);
        List<Object> params = new ArrayList<>();
        params.add(tenantId);
        TianquanDataScopeSqlHelper.appendReadPredicate(sql, params, TianquanDataScopeSqlHelper.SqlColumns.standard("l"));
        sql.append(" GROUP BY l.agent_key");
        Map<String, Long> out = new LinkedHashMap<>();
        jdbc.query(sql.toString(), rs -> {
            out.put(rs.getString("agent_key"), rs.getLong("cnt"));
        }, params.toArray());
        return out;
    }

    // --- Internal JDBC & Inline Helpers ---

    private void ensureScopeLocked(TrustedAgentActor actor, String ownerType, String scopeId, Instant ts) {
        Objects.requireNonNull(jdbc);
        jdbc.update("""
                        INSERT INTO tianji_agent.agent_memory_scope (
                            tenant_id, owner_issuer, owner_type, owner_id, scope_id, created_at, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, owner_issuer, owner_type, owner_id, scope_id) DO UPDATE SET
                            updated_at = GREATEST(tianji_agent.agent_memory_scope.updated_at, EXCLUDED.updated_at)
                        """,
                actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(),
                scopeId, Timestamp.from(ts), Timestamp.from(ts));
        jdbc.query("SELECT scope_id FROM tianji_agent.agent_memory_scope "
                        + "WHERE tenant_id = ? AND owner_issuer = ? AND owner_type = ? AND owner_id = ? AND scope_id = ? FOR UPDATE",
                (rs, idx) -> rs.getString(1),
                actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(), scopeId);
    }

    @Nullable
    private StoredLiveMemoryVO findConflictTargetLocked(
            TrustedAgentActor actor,
            String ownerType,
            String scopeId,
            @Nullable String explicitConflictMemoryId,
            @Nullable String topicKey,
            Instant ts) {
        Objects.requireNonNull(jdbc);
        if (explicitConflictMemoryId != null && !explicitConflictMemoryId.isBlank()) {
            List<StoredLiveMemoryVO> explicit = jdbc.query("""
                            SELECT e.scope_id, e.memory_id, e.kind, e.current_revision, e.state,
                                   e.content_sha256, e.confirmed, e.sensitivity, e.retention_policy_ref,
                                   e.index_model_ref, e.effective_at, e.expires_at, e.created_at, e.updated_at, e.retired_at,
                                   r.supersedes_revision, r.confidence, r.reason_code,
                                   r.content_json::text AS content_json, r.source_json::text AS source_json
                            FROM tianji_agent.agent_memory_entry e
                            JOIN tianji_agent.agent_memory_revision r
                              ON r.tenant_id = e.tenant_id AND r.owner_issuer = e.owner_issuer
                             AND r.owner_type = e.owner_type AND r.owner_id = e.owner_id
                             AND r.scope_id = e.scope_id AND r.memory_id = e.memory_id
                             AND r.revision = e.current_revision
                            WHERE e.tenant_id = ? AND e.owner_issuer = ? AND e.owner_type = ? AND e.owner_id = ?
                              AND e.scope_id = ? AND e.memory_id = ?
                              AND e.state = 'ACTIVE' AND e.expires_at > ?
                            FOR UPDATE OF e
                            """,
                    (rs, idx) -> mapStoredMemoryRow(rs),
                    actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(),
                    scopeId, explicitConflictMemoryId.trim(), Timestamp.from(ts));
            if (!explicit.isEmpty()) {
                return explicit.getFirst();
            }
        }
        if (topicKey != null && !topicKey.isBlank() && !"general".equalsIgnoreCase(topicKey)) {
            List<StoredLiveMemoryVO> byTopic = jdbc.query("""
                            SELECT e.scope_id, e.memory_id, e.kind, e.current_revision, e.state,
                                   e.content_sha256, e.confirmed, e.sensitivity, e.retention_policy_ref,
                                   e.index_model_ref, e.effective_at, e.expires_at, e.created_at, e.updated_at, e.retired_at,
                                   r.supersedes_revision, r.confidence, r.reason_code,
                                   r.content_json::text AS content_json, r.source_json::text AS source_json
                            FROM tianji_agent.agent_memory_entry e
                            JOIN tianji_agent.agent_memory_revision r
                              ON r.tenant_id = e.tenant_id AND r.owner_issuer = e.owner_issuer
                             AND r.owner_type = e.owner_type AND r.owner_id = e.owner_id
                             AND r.scope_id = e.scope_id AND r.memory_id = e.memory_id
                             AND r.revision = e.current_revision
                            WHERE e.tenant_id = ? AND e.owner_issuer = ? AND e.owner_type = ? AND e.owner_id = ?
                              AND e.scope_id = ? AND e.state = 'ACTIVE' AND e.expires_at > ?
                              AND r.content_json->'facts'->>'topicKey' = ?
                            ORDER BY e.updated_at DESC
                            LIMIT 1
                            FOR UPDATE OF e
                            """,
                    (rs, idx) -> mapStoredMemoryRow(rs),
                    actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(),
                    scopeId, Timestamp.from(ts), topicKey.trim());
            if (!byTopic.isEmpty()) {
                return byTopic.getFirst();
            }
        }
        return null;
    }

    private StoredLiveMemoryVO performCorrectionInTx(
            TrustedAgentActor actor,
            String ownerType,
            StoredLiveMemoryVO previous,
            String contentJson,
            String contentSha,
            String sourceJson,
            String evidenceSha,
            double confidence,
            String sensitivity,
            String modelRef,
            @Nullable float[] embedding,
            String reasonCode,
            MemoryWriteSpecVO spec,
            Instant ts) {
        Objects.requireNonNull(jdbc);
        long oldRev = previous.revision();
        long newRev = oldRev + 1L;
        Instant updatedTs = ts.isBefore(previous.createdAt()) ? previous.createdAt() : ts;

        jdbc.update("""
                        UPDATE tianji_agent.agent_memory_revision
                        SET state = 'SUPERSEDED'
                        WHERE tenant_id = ? AND owner_issuer = ? AND owner_type = ? AND owner_id = ?
                          AND scope_id = ? AND memory_id = ? AND revision = ?
                        """,
                actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(),
                previous.scopeId(), previous.memoryId(), oldRev);

        jdbc.update("""
                        INSERT INTO tianji_agent.agent_memory_revision (
                            tenant_id, owner_issuer, owner_type, owner_id, scope_id, memory_id,
                            revision, supersedes_revision, state, content_json, source_json,
                            content_sha256, source_evidence_sha256, source_actor_sha256,
                            confidence, confirmed, sensitivity, retention_policy_ref, index_model_ref,
                            effective_at, expires_at, written_at, reason_code, redacted_at
                        ) VALUES (
                            ?, ?, ?, ?, ?, ?,
                            ?, ?, 'ACTIVE', CAST(? AS jsonb), CAST(? AS jsonb),
                            ?, ?, ?,
                            ?, TRUE, ?, ?, ?,
                            ?, ?, ?, ?, NULL
                        )
                        """,
                actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(),
                previous.scopeId(), previous.memoryId(),
                newRev, oldRev, contentJson, sourceJson,
                contentSha, evidenceSha, actor.identityFingerprint(),
                scaleConfidence(confidence), sensitivity, DEFAULT_RETENTION_POLICY_REF, modelRef,
                Timestamp.from(previous.createdAt()), Timestamp.from(previous.expiresAt()),
                Timestamp.from(updatedTs), reasonCode);

        jdbc.update("""
                        UPDATE tianji_agent.agent_memory_entry
                        SET current_revision = ?,
                            content_sha256 = ?,
                            sensitivity = ?,
                            index_model_ref = ?,
                            updated_at = ?
                        WHERE tenant_id = ? AND owner_issuer = ? AND owner_type = ? AND owner_id = ?
                          AND scope_id = ? AND memory_id = ?
                        """,
                newRev, contentSha, sensitivity, modelRef, Timestamp.from(updatedTs),
                actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(),
                previous.scopeId(), previous.memoryId());

        upsertEmbeddingInTx(actor, ownerType, previous.scopeId(), previous.memoryId(), newRev,
                modelRef, contentSha, embedding, updatedTs);

        return new StoredLiveMemoryVO(
                previous.scopeId(),
                previous.memoryId(),
                previous.kind(),
                spec.subKind(),
                spec.topicKey(),
                spec.text(),
                newRev,
                oldRev,
                "ACTIVE",
                confidence,
                sensitivity,
                spec.sourceAgentKey() == null ? previous.sourceAgentKey() : spec.sourceAgentKey(),
                spec.sourceChatId() == null ? previous.sourceChatId() : spec.sourceChatId(),
                spec.sourceRunId() == null ? previous.sourceRunId() : spec.sourceRunId(),
                reasonCode,
                previous.createdAt(),
                updatedTs,
                previous.expiresAt(),
                previous.lastRecalledAt(),
                previous.recallCount(),
                previous.recalledByAgents(),
                embedding);
    }

    private List<String> enforceCapacityLruInTx(
            TrustedAgentActor actor,
            String ownerType,
            String scopeId,
            int maxActiveEntries,
            Instant ts) {
        Objects.requireNonNull(jdbc);
        Long activeCount = jdbc.queryForObject("""
                        SELECT COUNT(*)
                        FROM tianji_agent.agent_memory_entry
                        WHERE tenant_id = ? AND owner_issuer = ? AND owner_type = ? AND owner_id = ?
                          AND scope_id = ? AND state IN ('CANDIDATE', 'ACTIVE') AND expires_at > ?
                        """,
                Long.class,
                actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(),
                scopeId, Timestamp.from(ts));
        if (activeCount == null || activeCount < maxActiveEntries) {
            return List.of();
        }
        int toEvict = (int) Math.min(20L, (activeCount - maxActiveEntries) + 1L);
        List<String> victims = jdbc.query("""
                        SELECT memory_id
                        FROM tianji_agent.agent_memory_entry
                        WHERE tenant_id = ? AND owner_issuer = ? AND owner_type = ? AND owner_id = ?
                          AND scope_id = ? AND state IN ('CANDIDATE', 'ACTIVE') AND expires_at > ?
                        ORDER BY updated_at ASC, created_at ASC, memory_id ASC
                        LIMIT ?
                        FOR UPDATE
                        """,
                (rs, idx) -> rs.getString("memory_id"),
                actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(),
                scopeId, Timestamp.from(ts), toEvict);
        for (String victimId : victims) {
            retireEntryInTx(actor, ownerType, scopeId, victimId, "EXPIRED", "CAPACITY_LRU_EXPIRED", ts);
        }
        return List.copyOf(victims);
    }

    private void retireEntryInTx(
            TrustedAgentActor actor,
            String ownerType,
            String scopeId,
            String memoryId,
            String terminalState,
            String reasonCode,
            Instant ts) {
        Objects.requireNonNull(jdbc);
        jdbc.update("""
                        UPDATE tianji_agent.agent_memory_revision
                        SET state = ?,
                            content_json = NULL,
                            source_json = NULL,
                            redacted_at = ?,
                            reason_code = ?
                        WHERE tenant_id = ? AND owner_issuer = ? AND owner_type = ? AND owner_id = ?
                          AND scope_id = ? AND memory_id = ?
                        """,
                terminalState, Timestamp.from(ts), reasonCode,
                actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(),
                scopeId, memoryId);

        jdbc.update("""
                        UPDATE tianji_agent.agent_memory_entry
                        SET state = ?,
                            retired_at = ?,
                            updated_at = GREATEST(created_at, ?)
                        WHERE tenant_id = ? AND owner_issuer = ? AND owner_type = ? AND owner_id = ?
                          AND scope_id = ? AND memory_id = ?
                        """,
                terminalState, Timestamp.from(ts), Timestamp.from(ts),
                actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(),
                scopeId, memoryId);

        jdbc.update("""
                        DELETE FROM tianji_agent.agent_live_memory_embedding
                        WHERE tenant_id = ? AND owner_issuer = ? AND owner_type = ? AND owner_id = ?
                          AND scope_id = ? AND memory_id = ?
                        """,
                actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(),
                scopeId, memoryId);
    }

    private void upsertEmbeddingInTx(
            TrustedAgentActor actor,
            String ownerType,
            String scopeId,
            String memoryId,
            long revision,
            String modelRef,
            String contentSha,
            @Nullable float[] embedding,
            Instant ts) {
        Objects.requireNonNull(jdbc);
        if (embedding == null || embedding.length != EXPECTED_VECTOR_DIMENSIONS) {
            return;
        }
        String vectorLiteral = formatVectorLiteral(embedding);
        jdbc.update("""
                        INSERT INTO tianji_agent.agent_live_memory_embedding (
                            tenant_id, owner_issuer, owner_type, owner_id, scope_id, memory_id,
                            content_revision, model_ref, content_sha256, embedding, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS public.vector), ?)
                        ON CONFLICT (tenant_id, owner_issuer, owner_type, owner_id, scope_id, memory_id) DO UPDATE SET
                            content_revision = EXCLUDED.content_revision,
                            model_ref = EXCLUDED.model_ref,
                            content_sha256 = EXCLUDED.content_sha256,
                            embedding = EXCLUDED.embedding,
                            updated_at = EXCLUDED.updated_at
                        """,
                actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId(),
                scopeId, memoryId, revision, modelRef, contentSha, vectorLiteral, Timestamp.from(ts));
    }

    private UpsertOutcomeVO upsertInline(
            TrustedAgentActor actor,
            MemoryWriteSpecVO spec,
            String canonicalKind,
            String contentJson,
            String contentSha,
            String evidenceSha,
            String retentionRef,
            String modelRef,
            int maxActiveEntries,
            Duration ttl,
            Instant ts) {
        String scopePrefix = ownerKey(actor) + "|" + spec.scopeId() + "|";
        List<StoredLiveMemoryVO> activeInScope = inlineEntries.entrySet().stream()
                .filter(e -> e.getKey().startsWith(scopePrefix))
                .map(Map.Entry::getValue)
                .filter(m -> "ACTIVE".equals(m.state()) && m.expiresAt().isAfter(ts))
                .sorted(Comparator.comparing(StoredLiveMemoryVO::updatedAt))
                .toList();

        for (StoredLiveMemoryVO item : activeInScope) {
            if (canonicalKind.equals(item.kind()) && contentSha.equals(item.contentSha256())) {
                return new UpsertOutcomeVO("DEDUPLICATED", item, List.of());
            }
        }
        for (StoredLiveMemoryVO item : activeInScope) {
            boolean explicitMatch = spec.conflictMemoryId() != null && spec.conflictMemoryId().equals(item.memoryId());
            boolean topicMatch = spec.topicKey() != null && !spec.topicKey().isBlank()
                    && !"general".equalsIgnoreCase(spec.topicKey())
                    && spec.topicKey().equalsIgnoreCase(item.topicKey());
            if (explicitMatch || topicMatch) {
                long nextRev = item.revision() + 1L;
                StoredLiveMemoryVO corrected = new StoredLiveMemoryVO(
                        spec.scopeId(), item.memoryId(), canonicalKind, spec.subKind(), spec.topicKey(),
                        spec.text(), nextRev, item.revision(), "ACTIVE", spec.confidence(), spec.sensitivity(),
                        spec.sourceAgentKey(), spec.sourceChatId(), spec.sourceRunId(), "AUTO_SUPERSEDED",
                        item.createdAt(), ts, item.expiresAt(), item.lastRecalledAt(), item.recallCount(),
                        item.recalledByAgents(), spec.embedding(), contentSha);
                String key = entryKey(actor, spec.scopeId(), item.memoryId());
                inlineEntries.put(key, corrected);
                inlineRevisions.computeIfAbsent(key, k -> new ConcurrentHashMap<>())
                        .put(nextRev, new StoredRevisionSnapshotVO(nextRev, item.revision(), spec.text(),
                                spec.subKind(), spec.topicKey(), spec.sourceAgentKey(), spec.sourceChatId(), spec.sourceRunId()));
                return new UpsertOutcomeVO("CORRECTED", corrected, List.of());
            }
        }

        List<String> expiredIds = new ArrayList<>();
        if (activeInScope.size() >= Math.max(1, maxActiveEntries)) {
            int evictCount = (activeInScope.size() - Math.max(1, maxActiveEntries)) + 1;
            for (int i = 0; i < evictCount && i < activeInScope.size(); i++) {
                StoredLiveMemoryVO victim = activeInScope.get(i);
                expiredIds.add(victim.memoryId());
                inlineEntries.put(entryKey(actor, spec.scopeId(), victim.memoryId()),
                        new StoredLiveMemoryVO(victim.scopeId(), victim.memoryId(), victim.kind(), victim.subKind(),
                                victim.topicKey(), null, victim.revision() + 1L, victim.revision(), "EXPIRED",
                                victim.confidence(), victim.sensitivity(), victim.sourceAgentKey(), victim.sourceChatId(),
                                victim.sourceRunId(), "CAPACITY_LRU_EXPIRED", victim.createdAt(), ts, victim.expiresAt(),
                                victim.lastRecalledAt(), victim.recallCount(), victim.recalledByAgents(), null, victim.contentSha256()));
            }
        }

        Instant expiresAt = ts.plus(ttl);
        StoredLiveMemoryVO created = new StoredLiveMemoryVO(
                spec.scopeId(), spec.memoryId(), canonicalKind, spec.subKind(), spec.topicKey(),
                spec.text(), 1L, null, "ACTIVE", spec.confidence(), spec.sensitivity(),
                spec.sourceAgentKey(), spec.sourceChatId(), spec.sourceRunId(), "AUTO_CONFIRMED",
                ts, ts, expiresAt, null, 0L, List.of(), spec.embedding(), contentSha);
        String key = entryKey(actor, spec.scopeId(), spec.memoryId());
        inlineEntries.put(key, created);
        inlineRevisions.computeIfAbsent(key, k -> new ConcurrentHashMap<>())
                .put(1L, new StoredRevisionSnapshotVO(1L, null, spec.text(), spec.subKind(), spec.topicKey(),
                        spec.sourceAgentKey(), spec.sourceChatId(), spec.sourceRunId()));
        return new UpsertOutcomeVO("CREATED", created, List.copyOf(expiredIds));
    }

    private List<StoredLiveMemoryVO> enrichWithRecallStats(
            TrustedAgentActor actor,
            List<StoredLiveMemoryVO> entries) {
        if (entries.isEmpty()) {
            return entries;
        }
        Map<String, RecallStatAccumulator> stats = new LinkedHashMap<>();
        if (jdbc == null) {
            String ownerType = canonicalOwnerType(actor);
            for (MemoryAccessLogVO logRow : inlineAccessLogs) {
                if (logRow.tenantId() == actor.tenantId()
                        && ownerType.equals(logRow.ownerType())
                        && actor.subjectId().equals(logRow.ownerId())
                        && "INJECT".equals(logRow.action())
                        && logRow.memoryId() != null) {
                    String k = logRow.scopeId() + "|" + logRow.memoryId();
                    stats.computeIfAbsent(k, ignored -> new RecallStatAccumulator())
                            .observe(logRow.createdAt(), logRow.agentKey());
                }
            }
        } else {
            String ownerType = canonicalOwnerType(actor);
            jdbc.query("""
                            SELECT scope_id, memory_id, COUNT(*) AS cnt, MAX(created_at) AS last_at,
                                   ARRAY_AGG(DISTINCT agent_key) AS agents
                            FROM tianji_agent.agent_memory_access_log
                            WHERE tenant_id = ? AND owner_issuer = ? AND owner_type = ? AND owner_id = ?
                              AND action = 'INJECT' AND memory_id IS NOT NULL
                            GROUP BY scope_id, memory_id
                            """,
                    rs -> {
                        String k = rs.getString("scope_id") + "|" + rs.getString("memory_id");
                        RecallStatAccumulator acc = new RecallStatAccumulator();
                        acc.count = rs.getLong("cnt");
                        Timestamp lastTs = rs.getTimestamp("last_at");
                        acc.lastAt = lastTs == null ? null : lastTs.toInstant();
                        java.sql.Array arr = rs.getArray("agents");
                        if (arr != null && arr.getArray() instanceof Object[] rawArr) {
                            for (Object o : rawArr) {
                                if (o instanceof String s && !s.isBlank()) {
                                    acc.agents.add(s);
                                }
                            }
                        }
                        stats.put(k, acc);
                    },
                    actor.tenantId(), actor.issuerFingerprint(), ownerType, actor.subjectId());
        }
        if (stats.isEmpty()) {
            return entries;
        }
        return entries.stream().map(e -> {
            RecallStatAccumulator acc = stats.get(e.scopeId() + "|" + e.memoryId());
            if (acc == null) {
                return e;
            }
            return e.withRecallStats(acc.lastAt, acc.count, List.copyOf(acc.agents));
        }).toList();
    }

    private StoredLiveMemoryVO mapStoredMemoryRow(ResultSet rs) throws SQLException {
        String contentRaw = rs.getString("content_json");
        Map<String, Object> contentMap = parseJsonMap(contentRaw);
        String text = stringOrNull(contentMap.get("text"));
        @SuppressWarnings("unchecked")
        Map<String, Object> facts = contentMap.get("facts") instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : Map.of();
        Map<String, Object> sourceMap = parseJsonMap(rs.getString("source_json"));
        Long supersedesRev = rs.getObject("supersedes_revision") == null ? null : rs.getLong("supersedes_revision");
        String sourceRunId = stringOrNull(facts.get("sourceRunId"));
        if (sourceRunId == null) {
            sourceRunId = stringOrNull(sourceMap.get("sourceRunId"));
        }
        return new StoredLiveMemoryVO(
                rs.getString("scope_id"),
                rs.getString("memory_id"),
                rs.getString("kind"),
                stringOrNull(facts.get("subKind")),
                stringOrNull(facts.get("topicKey")),
                text,
                rs.getLong("current_revision"),
                supersedesRev,
                rs.getString("state"),
                rs.getDouble("confidence"),
                rs.getString("sensitivity"),
                stringOrNull(facts.get("sourceAgentKey")),
                stringOrNull(facts.get("sourceChatId")),
                sourceRunId,
                rs.getString("reason_code"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                rs.getTimestamp("expires_at").toInstant(),
                null,
                0L,
                List.of(),
                null,
                rs.getString("content_sha256"));
    }

    private String buildContentJson(MemoryWriteSpecVO spec) {
        Map<String, Object> facts = new LinkedHashMap<>();
        if (spec.subKind() != null && !spec.subKind().isBlank()) {
            facts.put("subKind", spec.subKind().trim());
        }
        if (spec.topicKey() != null && !spec.topicKey().isBlank()) {
            facts.put("topicKey", spec.topicKey().trim());
        }
        if (spec.sourceAgentKey() != null && !spec.sourceAgentKey().isBlank()) {
            facts.put("sourceAgentKey", spec.sourceAgentKey().trim());
        }
        if (spec.sourceChatId() != null && !spec.sourceChatId().isBlank()) {
            facts.put("sourceChatId", spec.sourceChatId().trim());
        }
        if (spec.sourceRunId() != null && !spec.sourceRunId().isBlank()) {
            facts.put("sourceRunId", spec.sourceRunId().trim());
        }
        // V10 CHECK: content_json must contain ONLY keys ['facts', 'text']!
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("facts", facts);
        root.put("text", spec.text());
        return writeJson(root);
    }

    private String buildSourceJson(
            String evidenceSha256,
            @Nullable String reference,
            @Nullable String sourceRunId,
            @Nullable String sourceEventId) {
        // V10 CHECK: source_json must contain ONLY ['evidenceSha256', 'reference', 'sourceEventId', 'sourceRunId'],
        // and (sourceRunId == null) == (sourceEventId == null)!
        boolean hasRun = sourceRunId != null && !sourceRunId.isBlank();
        String normRunId = hasRun ? sourceRunId.trim() : null;
        String normEventId = hasRun
                ? ((sourceEventId == null || sourceEventId.isBlank()) ? ("turn-" + normRunId) : sourceEventId.trim())
                : null;
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("evidenceSha256", evidenceSha256);
        root.put("reference", (reference == null || reference.isBlank()) ? "chat-utterance" : reference.trim());
        root.put("sourceEventId", normEventId);
        root.put("sourceRunId", normRunId);
        return writeJson(root);
    }

    public static String normalizeCanonicalKind(@Nullable String rawKind) {
        if (rawKind == null || rawKind.isBlank()) {
            return "PREFERENCE";
        }
        return switch (rawKind.trim().toUpperCase(Locale.ROOT)) {
            case "FACT" -> "FACT";
            case "EXPERIENCE", "EPISODE" -> "EXPERIENCE";
            default -> "PREFERENCE";
        };
    }

    private static BigDecimal scaleConfidence(double raw) {
        double clamped = Double.isFinite(raw) ? Math.max(0.0d, Math.min(1.0d, raw)) : 0.8d;
        return BigDecimal.valueOf(clamped).setScale(6, RoundingMode.HALF_UP);
    }

    private static String sanitizeReasonCode(@Nullable String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String candidate = raw.trim().toUpperCase(Locale.ROOT);
        return candidate.matches("^[A-Z][A-Z0-9_]{0,63}$") ? candidate : fallback;
    }

    private static String formatVectorLiteral(float[] vec) {
        StringBuilder sb = new StringBuilder(vec.length * 10 + 2);
        sb.append('[');
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            float v = Float.isFinite(vec[i]) ? vec[i] : 0.0f;
            sb.append(v);
        }
        sb.append(']');
        return sb.toString();
    }

    private static double cosineSimilarity(float[] a, float[] b) {
        double dot = 0.0d;
        double normA = 0.0d;
        double normB = 0.0d;
        int len = Math.min(a.length, b.length);
        for (int i = 0; i < len; i++) {
            dot += (double) a[i] * b[i];
            normA += (double) a[i] * a[i];
            normB += (double) b[i] * b[i];
        }
        if (normA <= 1e-12d || normB <= 1e-12d) {
            return 0.0d;
        }
        return Math.max(0.0d, Math.min(1.0d, dot / (Math.sqrt(normA) * Math.sqrt(normB))));
    }

    private Map<String, Object> parseJsonMap(@Nullable String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(json, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize memory JSON", ex);
        }
    }

    @Nullable
    private static String stringOrNull(@Nullable Object val) {
        if (val == null) {
            return null;
        }
        String s = val.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static String ownerKey(TrustedAgentActor actor) {
        return actor.tenantId() + "|" + actor.issuerFingerprint() + "|" + canonicalOwnerType(actor) + "|" + actor.subjectId();
    }

    private static String entryKey(TrustedAgentActor actor, String scopeId, String memoryId) {
        return ownerKey(actor) + "|" + scopeId + "|" + memoryId;
    }

    public static String sha256Hex(@Nullable String text) {
        try {
            byte[] bytes = (text == null ? "" : text).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception ex) {
            return "0".repeat(64);
        }
    }

    private static final class RecallStatAccumulator {
        long count;
        @Nullable
        Instant lastAt;
        final Set<String> agents = new LinkedHashSet<>();

        void observe(Instant ts, @Nullable String agentKey) {
            count++;
            if (lastAt == null || (ts != null && ts.isAfter(lastAt))) {
                lastAt = ts;
            }
            if (agentKey != null && !agentKey.isBlank()) {
                agents.add(agentKey.trim());
            }
        }
    }

    // --- Value Objects ---

    public record ProfilePreferenceVO(boolean profileEnabled, Instant updatedAt) {
    }

    public record MemoryWriteSpecVO(
            String scopeId,
            String memoryId,
            String kind,
            @Nullable String subKind,
            @Nullable String topicKey,
            String text,
            double confidence,
            String sensitivity,
            @Nullable String sourceAgentKey,
            @Nullable String sourceChatId,
            @Nullable String sourceRunId,
            @Nullable String sourceEventId,
            @Nullable String sourceReference,
            @Nullable String evidenceText,
            @Nullable String retentionPolicyRef,
            @Nullable String modelRef,
            @Nullable String conflictMemoryId,
            @Nullable float[] embedding) {
    }

    public record StoredLiveMemoryVO(
            String scopeId,
            String memoryId,
            String kind,
            @Nullable String subKind,
            @Nullable String topicKey,
            @Nullable String text,
            long revision,
            @Nullable Long supersedesRevision,
            String state,
            double confidence,
            String sensitivity,
            @Nullable String sourceAgentKey,
            @Nullable String sourceChatId,
            @Nullable String sourceRunId,
            @Nullable String reasonCode,
            Instant createdAt,
            Instant updatedAt,
            Instant expiresAt,
            @Nullable Instant lastRecalledAt,
            long recallCount,
            List<String> recalledByAgents,
            @Nullable float[] embedding,
            @Nullable String contentSha256) {

        public StoredLiveMemoryVO(
                String scopeId,
                String memoryId,
                String kind,
                @Nullable String subKind,
                @Nullable String topicKey,
                @Nullable String text,
                long revision,
                @Nullable Long supersedesRevision,
                String state,
                double confidence,
                String sensitivity,
                @Nullable String sourceAgentKey,
                @Nullable String sourceChatId,
                @Nullable String sourceRunId,
                @Nullable String reasonCode,
                Instant createdAt,
                Instant updatedAt,
                Instant expiresAt,
                @Nullable Instant lastRecalledAt,
                long recallCount,
                List<String> recalledByAgents,
                @Nullable float[] embedding) {
            this(scopeId, memoryId, kind, subKind, topicKey, text, revision, supersedesRevision,
                    state, confidence, sensitivity, sourceAgentKey, sourceChatId, sourceRunId,
                    reasonCode, createdAt, updatedAt, expiresAt, lastRecalledAt, recallCount,
                    recalledByAgents, embedding, null);
        }

        public StoredLiveMemoryVO withRecallStats(
                @Nullable Instant lastAt,
                long count,
                List<String> agents) {
            return new StoredLiveMemoryVO(
                    scopeId, memoryId, kind, subKind, topicKey, text, revision, supersedesRevision,
                    state, confidence, sensitivity, sourceAgentKey, sourceChatId, sourceRunId,
                    reasonCode, createdAt, updatedAt, expiresAt, lastAt, count, agents,
                    embedding, contentSha256);
        }
    }

    public record StoredRevisionSnapshotVO(
            long revision,
            @Nullable Long supersedesRevision,
            @Nullable String text,
            @Nullable String subKind,
            @Nullable String topicKey,
            @Nullable String sourceAgentKey,
            @Nullable String sourceChatId,
            @Nullable String sourceRunId) {
    }

    public record ScoredMemoryCandidateVO(
            StoredLiveMemoryVO memory,
            double vectorSimilarity) {
    }

    public record UpsertOutcomeVO(
            String outcome,
            StoredLiveMemoryVO entry,
            List<String> expiredMemoryIds) {
    }

    public record AppendAccessLogVO(
            String scopeId,
            @Nullable String memoryId,
            @Nullable Long memoryRevision,
            @Nullable String agentKey,
            @Nullable String chatId,
            @Nullable String runId,
            String action,
            @Nullable String reasonCode,
            @Nullable Double score,
            @Nullable Double confidence,
            @Nullable Map<String, Object> details,
            @Nullable Instant createdAt) {
    }

    public record MemoryAccessLogVO(
            long logId,
            long tenantId,
            String ownerType,
            String ownerId,
            String scopeId,
            @Nullable String memoryId,
            @Nullable Long memoryRevision,
            String agentKey,
            @Nullable String chatId,
            @Nullable String runId,
            String action,
            @Nullable String reasonCode,
            @Nullable Double score,
            @Nullable Double confidence,
            Map<String, Object> details,
            Instant createdAt) {
    }
}
