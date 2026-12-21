package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.domain.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextAssembler.ContextSourceItemVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextAssembler.ContextTrimStepVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextAssembler.ZoneMetricsVO;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeSqlHelper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * JDBC + in-memory repository for {@code tianji_agent.agent_turn_context_manifest} (§5.1).
 * Strictly enforces full {@code OwnerKey} ({@code tenant_id + owner_issuer + owner_type + owner_id})
 * isolation on all self-queries.
 */
@Slf4j
public class TianjiTurnContextManifestRepository {

    private static final TypeReference<Map<String, ZoneMetricsVO>> ZONES_TYPE = new TypeReference<>() {
    };
    private static final TypeReference<List<ContextSourceItemVO>> SOURCES_TYPE = new TypeReference<>() {
    };
    private static final TypeReference<List<ContextTrimStepVO>> TRIMS_TYPE = new TypeReference<>() {
    };
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    @Nullable
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final Map<String, TurnContextManifestRecordVO> inlineStore = new ConcurrentHashMap<>();

    public TianjiTurnContextManifestRepository(@Nullable JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper")
                .copy()
                .findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    public void upsert(TrustedAgentActor actor, TurnContextManifestRecordVO record) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(record, "record");
        if (jdbc == null) {
            inlineStore.put(inlineKey(actor.tenantId(), record.runId()), record);
            return;
        }
        long orgId = TianquanDataScopeContext.currentOrgId();
        long deptId = TianquanDataScopeContext.currentDeptId();
        String createUserId = TianquanDataScopeSqlHelper.currentCreateUserId(actor.subjectId());
        jdbc.update("""
                        INSERT INTO tianji_agent.agent_turn_context_manifest (
                            tenant_id, owner_issuer, owner_type, owner_id, chat_id, run_id, turn_id,
                            agent_key, agent_version, agent_content_sha256, model_alias,
                            window_tokens, output_reserve, estimated_input_tokens,
                            actual_input_tokens, cached_tokens, output_tokens,
                            zones, sources, trims, compaction, memory,
                            content_ref, content_sha256, content_expires_at,
                            org_id, dept_id, create_user_id, created_at
                        ) VALUES (
                            ?, ?, ?, ?, ?, ?, ?,
                            ?, ?, ?, ?,
                            ?, ?, ?,
                            ?, ?, ?,
                            CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb),
                            ?, ?, ?,
                            ?, ?, ?, ?
                        )
                        ON CONFLICT (tenant_id, run_id) DO UPDATE SET
                            actual_input_tokens = EXCLUDED.actual_input_tokens,
                            cached_tokens = EXCLUDED.cached_tokens,
                            output_tokens = EXCLUDED.output_tokens,
                            zones = EXCLUDED.zones,
                            sources = EXCLUDED.sources,
                            trims = EXCLUDED.trims,
                            compaction = EXCLUDED.compaction,
                            memory = EXCLUDED.memory,
                            content_ref = EXCLUDED.content_ref,
                            content_sha256 = EXCLUDED.content_sha256,
                            content_expires_at = EXCLUDED.content_expires_at
                        """,
                actor.tenantId(),
                actor.issuerFingerprint(),
                actor.subjectType().name(),
                actor.subjectId(),
                record.chatId(),
                record.runId(),
                record.turnId(),
                record.agentKey(),
                record.agentVersion(),
                record.agentContentSha256(),
                record.modelAlias(),
                record.windowTokens(),
                record.outputReserve(),
                record.estimatedInputTokens(),
                record.actualInputTokens(),
                record.cachedTokens(),
                record.outputTokens(),
                writeJson(record.zones()),
                writeJson(record.sources()),
                writeJson(record.trims()),
                writeJson(record.compaction()),
                writeJson(record.memory()),
                record.contentRef(),
                record.contentSha256(),
                record.contentExpiresAt() == null ? null : Timestamp.from(record.contentExpiresAt()),
                orgId,
                deptId,
                createUserId,
                Timestamp.from(record.createdAt()));
    }

    public Optional<TurnContextManifestRecordVO> findOwnedByRunId(TrustedAgentActor actor, String runId) {
        Objects.requireNonNull(actor, "actor");
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        String trimmedRunId = runId.trim();
        if (jdbc == null) {
            TurnContextManifestRecordVO row = inlineStore.get(inlineKey(actor.tenantId(), trimmedRunId));
            if (row != null && matchesOwner(actor, row)) {
                return Optional.of(row);
            }
            return Optional.empty();
        }
        List<TurnContextManifestRecordVO> rows = jdbc.query("""
                        SELECT tenant_id, owner_issuer, owner_type, owner_id, chat_id, run_id, turn_id,
                               agent_key, agent_version, agent_content_sha256, model_alias,
                               window_tokens, output_reserve, estimated_input_tokens,
                               actual_input_tokens, cached_tokens, output_tokens,
                               zones::text AS zones, sources::text AS sources, trims::text AS trims,
                               compaction::text AS compaction, memory::text AS memory,
                               content_ref, content_sha256, content_expires_at,
                               org_id, dept_id, create_user_id, created_at
                        FROM tianji_agent.agent_turn_context_manifest
                        WHERE tenant_id = ? AND owner_issuer = ? AND owner_type = ? AND owner_id = ?
                          AND run_id = ?
                        """,
                (rs, idx) -> mapRow(rs),
                actor.tenantId(),
                actor.issuerFingerprint(),
                actor.subjectType().name(),
                actor.subjectId(),
                trimmedRunId);
        return rows.stream().findFirst();
    }

    public Optional<TurnContextManifestRecordVO> findPreviousOwnedInChat(
            TrustedAgentActor actor,
            String chatId,
            Instant beforeCreatedAt,
            String excludeRunId) {
        Objects.requireNonNull(actor, "actor");
        if (chatId == null || chatId.isBlank() || "chat-ephemeral".equals(chatId)) {
            return Optional.empty();
        }
        if (jdbc == null) {
            return inlineStore.values().stream()
                    .filter(r -> matchesOwner(actor, r)
                            && chatId.trim().equals(r.chatId())
                            && !r.runId().equals(excludeRunId)
                            && !r.createdAt().isAfter(beforeCreatedAt))
                    .max(Comparator.comparing(TurnContextManifestRecordVO::createdAt));
        }
        List<TurnContextManifestRecordVO> rows = jdbc.query("""
                        SELECT tenant_id, owner_issuer, owner_type, owner_id, chat_id, run_id, turn_id,
                               agent_key, agent_version, agent_content_sha256, model_alias,
                               window_tokens, output_reserve, estimated_input_tokens,
                               actual_input_tokens, cached_tokens, output_tokens,
                               zones::text AS zones, sources::text AS sources, trims::text AS trims,
                               compaction::text AS compaction, memory::text AS memory,
                               content_ref, content_sha256, content_expires_at,
                               org_id, dept_id, create_user_id, created_at
                        FROM tianji_agent.agent_turn_context_manifest
                        WHERE tenant_id = ? AND owner_issuer = ? AND owner_type = ? AND owner_id = ?
                          AND chat_id = ? AND run_id <> ? AND created_at <= ?
                        ORDER BY created_at DESC, run_id DESC
                        LIMIT 1
                        """,
                (rs, idx) -> mapRow(rs),
                actor.tenantId(),
                actor.issuerFingerprint(),
                actor.subjectType().name(),
                actor.subjectId(),
                chatId.trim(),
                excludeRunId,
                Timestamp.from(beforeCreatedAt));
        return rows.stream().findFirst();
    }

    public List<ExpiredContentRefVO> findExpiredContentRefs(Instant now, int limit) {
        int bounded = Math.max(1, Math.min(500, limit));
        if (jdbc == null) {
            return inlineStore.values().stream()
                    .filter(r -> r.contentRef() != null && r.contentExpiresAt() != null && !r.contentExpiresAt().isAfter(now))
                    .limit(bounded)
                    .map(r -> new ExpiredContentRefVO(r.tenantId(), r.runId(), r.contentRef()))
                    .toList();
        }
        return jdbc.query("""
                        SELECT tenant_id, run_id, content_ref
                        FROM tianji_agent.agent_turn_context_manifest
                        WHERE content_ref IS NOT NULL
                          AND content_expires_at IS NOT NULL
                          AND content_expires_at <= ?
                        ORDER BY content_expires_at ASC
                        LIMIT ?
                        """,
                (rs, idx) -> new ExpiredContentRefVO(
                        rs.getLong("tenant_id"),
                        rs.getString("run_id"),
                        rs.getString("content_ref")),
                Timestamp.from(now),
                bounded);
    }

    public void clearExpiredContentRef(long tenantId, String runId) {
        if (jdbc == null) {
            inlineStore.computeIfPresent(inlineKey(tenantId, runId), (k, existing) ->
                    existing.withoutContentRef());
            return;
        }
        jdbc.update("""
                        UPDATE tianji_agent.agent_turn_context_manifest
                        SET content_ref = NULL
                        WHERE tenant_id = ? AND run_id = ?
                        """,
                tenantId, runId);
    }

    public int deleteMetadataOlderThan(Instant cutoff) {
        if (jdbc == null) {
            int before = inlineStore.size();
            inlineStore.entrySet().removeIf(e -> e.getValue().createdAt().isBefore(cutoff));
            return before - inlineStore.size();
        }
        return jdbc.update("""
                        DELETE FROM tianji_agent.agent_turn_context_manifest
                        WHERE created_at < ?
                        """,
                Timestamp.from(cutoff));
    }

    public List<TurnContextManifestRecordVO> listDataScopeBoundedRecent(
            long tenantId,
            @Nullable String agentKey,
            int limit) {
        int bounded = Math.max(1, Math.min(500, limit));
        String trimmedAgent = (agentKey == null || agentKey.isBlank()) ? null : agentKey.trim();
        if (jdbc == null) {
            return inlineStore.values().stream()
                    .filter(r -> r.tenantId() == tenantId)
                    .filter(r -> trimmedAgent == null || trimmedAgent.equals(r.agentKey()))
                    .sorted(Comparator.comparing(TurnContextManifestRecordVO::createdAt).reversed())
                    .limit(bounded)
                    .toList();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT m.tenant_id, m.owner_issuer, m.owner_type, m.owner_id, m.chat_id, m.run_id, m.turn_id,
                       m.agent_key, m.agent_version, m.agent_content_sha256, m.model_alias,
                       m.window_tokens, m.output_reserve, m.estimated_input_tokens,
                       m.actual_input_tokens, m.cached_tokens, m.output_tokens,
                       m.zones::text AS zones, m.sources::text AS sources, m.trims::text AS trims,
                       m.compaction::text AS compaction, m.memory::text AS memory,
                       m.content_ref, m.content_sha256, m.content_expires_at,
                       m.org_id, m.dept_id, m.create_user_id, m.created_at
                FROM tianji_agent.agent_turn_context_manifest m
                WHERE m.tenant_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(tenantId);
        if (trimmedAgent != null) {
            sql.append(" AND m.agent_key = ?");
            params.add(trimmedAgent);
        }
        TianquanDataScopeSqlHelper.appendReadPredicate(sql, params, TianquanDataScopeSqlHelper.SqlColumns.standard("m"));
        sql.append(" ORDER BY m.created_at DESC, m.run_id DESC LIMIT ?");
        params.add(bounded);
        return jdbc.query(sql.toString(), (rs, idx) -> mapRow(rs), params.toArray());
    }

    public Optional<TurnContextManifestRecordVO> findDataScopeBoundedByRunId(long tenantId, String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        String trimmed = runId.trim();
        if (jdbc == null) {
            TurnContextManifestRecordVO row = inlineStore.get(inlineKey(tenantId, trimmed));
            return Optional.ofNullable(row);
        }
        StringBuilder sql = new StringBuilder("""
                SELECT m.tenant_id, m.owner_issuer, m.owner_type, m.owner_id, m.chat_id, m.run_id, m.turn_id,
                       m.agent_key, m.agent_version, m.agent_content_sha256, m.model_alias,
                       m.window_tokens, m.output_reserve, m.estimated_input_tokens,
                       m.actual_input_tokens, m.cached_tokens, m.output_tokens,
                       m.zones::text AS zones, m.sources::text AS sources, m.trims::text AS trims,
                       m.compaction::text AS compaction, m.memory::text AS memory,
                       m.content_ref, m.content_sha256, m.content_expires_at,
                       m.org_id, m.dept_id, m.create_user_id, m.created_at
                FROM tianji_agent.agent_turn_context_manifest m
                WHERE m.tenant_id = ? AND m.run_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(tenantId);
        params.add(trimmed);
        TianquanDataScopeSqlHelper.appendReadPredicate(sql, params, TianquanDataScopeSqlHelper.SqlColumns.standard("m"));
        return jdbc.query(sql.toString(), (rs, idx) -> mapRow(rs), params.toArray()).stream().findFirst();
    }

    public static PreviousTurnDiffVO computeDiff(
            TurnContextManifestRecordVO current,
            @Nullable TurnContextManifestRecordVO previous) {
        if (previous == null) {
            return null;
        }
        int deltaEstimatedTokens = current.estimatedInputTokens() - previous.estimatedInputTokens();
        Integer deltaActualTokens = (current.actualInputTokens() != null && previous.actualInputTokens() != null)
                ? (current.actualInputTokens() - previous.actualInputTokens())
                : null;
        Set<String> prevKeys = new LinkedHashSet<>();
        for (ContextSourceItemVO s : previous.sources()) {
            if (s.included()) {
                prevKeys.add(s.kind() + ":" + s.id());
            }
        }
        Set<String> currKeys = new LinkedHashSet<>();
        for (ContextSourceItemVO s : current.sources()) {
            if (s.included()) {
                currKeys.add(s.kind() + ":" + s.id());
            }
        }
        List<String> added = currKeys.stream().filter(k -> !prevKeys.contains(k)).toList();
        List<String> removed = prevKeys.stream().filter(k -> !currKeys.contains(k)).toList();

        long prevSummaryRev = numberField(previous.compaction(), "summaryRevision");
        long currSummaryRev = numberField(current.compaction(), "summaryRevision");
        Map<String, Integer> zoneDeltas = new LinkedHashMap<>();
        for (String zoneKey : List.of("Z0", "Z1", "Z2", "Z3", "Z4", "Z5")) {
            int currTok = current.zones().containsKey(zoneKey) ? current.zones().get(zoneKey).tokens() : 0;
            int prevTok = previous.zones().containsKey(zoneKey) ? previous.zones().get(zoneKey).tokens() : 0;
            zoneDeltas.put(zoneKey, currTok - prevTok);
        }
        return new PreviousTurnDiffVO(
                previous.runId(),
                previous.turnId(),
                deltaEstimatedTokens,
                deltaActualTokens,
                prevSummaryRev,
                currSummaryRev,
                zoneDeltas,
                added,
                removed);
    }

    private static long numberField(Map<String, Object> map, String key) {
        if (map == null) {
            return 0L;
        }
        Object v = map.get(key);
        return v instanceof Number n ? n.longValue() : 0L;
    }

    private static boolean matchesOwner(TrustedAgentActor actor, TurnContextManifestRecordVO row) {
        return row.tenantId() == actor.tenantId()
                && row.ownerIssuer().equals(actor.issuerFingerprint())
                && row.ownerType().equals(actor.subjectType().name())
                && row.ownerId().equals(actor.subjectId());
    }

    private static String inlineKey(long tenantId, String runId) {
        return tenantId + "|" + runId;
    }

    private TurnContextManifestRecordVO mapRow(ResultSet rs) throws SQLException {
        Timestamp expiresTs = rs.getTimestamp("content_expires_at");
        Integer actualIn = (Integer) rs.getObject("actual_input_tokens");
        Integer cached = (Integer) rs.getObject("cached_tokens");
        Integer out = (Integer) rs.getObject("output_tokens");
        return new TurnContextManifestRecordVO(
                rs.getLong("tenant_id"),
                rs.getString("owner_issuer"),
                rs.getString("owner_type"),
                rs.getString("owner_id"),
                rs.getString("chat_id"),
                rs.getString("run_id"),
                rs.getString("turn_id"),
                rs.getString("agent_key"),
                rs.getLong("agent_version"),
                rs.getString("agent_content_sha256"),
                rs.getString("model_alias"),
                rs.getInt("window_tokens"),
                rs.getInt("output_reserve"),
                rs.getInt("estimated_input_tokens"),
                actualIn,
                cached,
                out,
                readJson(rs.getString("zones"), ZONES_TYPE, Map.of()),
                readJson(rs.getString("sources"), SOURCES_TYPE, List.of()),
                readJson(rs.getString("trims"), TRIMS_TYPE, List.of()),
                readJson(rs.getString("compaction"), MAP_TYPE, Map.of()),
                readJson(rs.getString("memory"), MAP_TYPE, Map.of()),
                rs.getString("content_ref"),
                rs.getString("content_sha256"),
                expiresTs == null ? null : expiresTs.toInstant(),
                rs.getLong("org_id"),
                rs.getLong("dept_id"),
                rs.getString("create_user_id"),
                rs.getTimestamp("created_at").toInstant());
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize context manifest JSON", ex);
        }
    }

    private <T> T readJson(@Nullable String json, TypeReference<T> type, T fallback) {
        if (json == null || json.isBlank()) {
            return fallback;
        }
        try {
            T val = objectMapper.readValue(json, type);
            return val == null ? fallback : val;
        } catch (Exception ex) {
            log.warn("Failed to parse context manifest JSON column: {}", ex.getMessage());
            return fallback;
        }
    }

    public record ExpiredContentRefVO(long tenantId, String runId, String contentRef) {
    }

    public record PreviousTurnDiffVO(
            String previousRunId,
            String previousTurnId,
            int deltaEstimatedInputTokens,
            @Nullable Integer deltaActualInputTokens,
            long previousSummaryRevision,
            long currentSummaryRevision,
            Map<String, Integer> zoneTokenDeltas,
            List<String> addedSources,
            List<String> removedSources) {
    }

    public record TurnContextManifestRecordVO(
            long tenantId,
            String ownerIssuer,
            String ownerType,
            String ownerId,
            String chatId,
            String runId,
            String turnId,
            String agentKey,
            long agentVersion,
            String agentContentSha256,
            String modelAlias,
            int windowTokens,
            int outputReserve,
            int estimatedInputTokens,
            @Nullable Integer actualInputTokens,
            @Nullable Integer cachedTokens,
            @Nullable Integer outputTokens,
            Map<String, ZoneMetricsVO> zones,
            List<ContextSourceItemVO> sources,
            List<ContextTrimStepVO> trims,
            Map<String, Object> compaction,
            Map<String, Object> memory,
            @Nullable String contentRef,
            @Nullable String contentSha256,
            @Nullable Instant contentExpiresAt,
            long orgId,
            long deptId,
            String createUserId,
            Instant createdAt) {

        public TurnContextManifestRecordVO withoutContentRef() {
            return new TurnContextManifestRecordVO(
                    tenantId, ownerIssuer, ownerType, ownerId, chatId, runId, turnId,
                    agentKey, agentVersion, agentContentSha256, modelAlias,
                    windowTokens, outputReserve, estimatedInputTokens,
                    actualInputTokens, cachedTokens, outputTokens,
                    zones, sources, trims, compaction, memory,
                    null, contentSha256, contentExpiresAt,
                    orgId, deptId, createUserId, createdAt);
        }
    }
}
