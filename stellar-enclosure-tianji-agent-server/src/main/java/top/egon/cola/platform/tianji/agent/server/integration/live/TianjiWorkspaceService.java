package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.domain.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.domain.TrustedAgentActor;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeSqlHelper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Owner-scoped, immutable workspace snapshots published using the session revision as a CAS fence. */
@Slf4j
public final class TianjiWorkspaceService {

    static final String APP_NAME = "tianji-agent-workspace";
    static final Duration RETENTION = Duration.ofDays(7);
    private static final int MAX_CHECKPOINTS = 8;
    private static final int MAX_RETIRED_SNAPSHOTS = 32;
    private static final TypeReference<Map<String, byte[]>> FILES_TYPE = new TypeReference<>() { };
    private static final String OWNER_PREDICATE = """
            tenant_id = ? AND subject_type = ? AND subject_issuer = ? AND subject_id = ?
            AND app_name = ? AND session_id = ?
            """;
    private final JdbcTemplate jdbc;
    private final TianjiAgentObjectStorageService storage;
    private final ObjectMapper json;
    private final Clock clock;
    private final Map<Scope, Metadata> inline = new ConcurrentHashMap<>();
    // A deleted in-memory chat cannot be recreated by a previously admitted tool.
    private final Map<Scope, Instant> inlineDeletedChats = new ConcurrentHashMap<>();

    public TianjiWorkspaceService(@Nullable JdbcTemplate jdbc, TianjiAgentObjectStorageService storage,
                                 ObjectMapper json) {
        this(jdbc, storage, json, Clock.systemUTC());
    }

    TianjiWorkspaceService(@Nullable JdbcTemplate jdbc, TianjiAgentObjectStorageService storage,
                           ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.storage = Objects.requireNonNull(storage, "object storage");
        this.json = Objects.requireNonNull(json, "object mapper");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Inspecting a conversation must never allocate a workspace, extend retention or change its revision. */
    public WorkspaceInventoryVO inspect(TrustedAgentActor actor, String chatId, @Nullable String path) {
        if (path != null) TianjiWorkspacePaths.file(path);
        Scope scope = new Scope(actor, chatId);
        Metadata metadata = find(scope, true).orElse(null);
        if (metadata == null || metadata.index().deleted()
                || !metadata.updatedAt().plus(RETENTION).isAfter(clock.instant())) {
            if (path != null) throw fileNotFound();
            return new WorkspaceInventoryVO(0, null, List.of(), List.of(), null);
        }
        Map<String, byte[]> files = readFiles(scope, metadata.index().current());
        WorkspacePreviewVO preview = null;
        if (path != null) {
            byte[] data = files.get(path);
            if (data == null) throw fileNotFound();
            try {
                String text = TianjiWorkspacePaths.text(data);
                preview = new WorkspacePreviewVO(path, TianjiWorkspacePaths.clip(text, 65_536),
                        text.length() > 65_536, false);
            } catch (IllegalArgumentException binary) {
                preview = new WorkspacePreviewVO(path, null, false, true);
            }
        }
        var entries = files.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(entry -> new WorkspaceFileVO(entry.getKey(), entry.getValue().length)).toList();
        return new WorkspaceInventoryVO(metadata.revision(), metadata.updatedAt().plus(RETENTION).toString(),
                List.copyOf(metadata.index().checkpoints().keySet()), entries, preview);
    }

    private static AgentLedgerException fileNotFound() {
        return new AgentLedgerException(
                AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                "Workspace file not found");
    }

    public record WorkspaceInventoryVO(long revision, @Nullable String expiresAt, List<String> checkpoints,
                                       List<WorkspaceFileVO> files, @Nullable WorkspacePreviewVO preview) {
        public WorkspaceInventoryVO {
            checkpoints = List.copyOf(checkpoints);
            files = List.copyOf(files);
        }
    }

    public record WorkspacePreviewVO(String path, @Nullable String text, boolean truncated, boolean binary) {
        @Override public String toString() { return "WorkspacePreviewVO[redacted]"; }
    }

    public record WorkspaceFileVO(String path, int sizeBytes) { }

    public WorkspaceViewVO open(TrustedAgentActor actor, String chatId) {
        Scope scope = new Scope(actor, chatId);
        Metadata current = openMetadata(scope);
        return new WorkspaceViewVO(current.revision(), readFiles(scope, current.index().current()));
    }

    public long commit(TrustedAgentActor actor, String chatId, long expectedRevision,
                       Map<String, byte[]> files, BooleanSupplier cancelled) {
        Scope scope = new Scope(actor, chatId);
        Metadata previous = expected(scope, expectedRevision);
        ensureActive(cancelled);
        Map<String, byte[]> frozen = TianjiWorkspacePaths.freeze(files);
        byte[] snapshot = encode(frozen);
        SnapshotRefVO current = previous.index().current();
        if (current == null && frozen.isEmpty()
                || current != null && current.sha256().equals(TianjiWorkspacePaths.sha256(snapshot))) {
            return previous.revision();
        }
        // Reject a read-only actor before uploading any bytes. The CAS rechecks before publishing.
        if (jdbc != null) assertWriteScope(scope);
        SnapshotRefVO ref = storage.storeWorkspaceSnapshot(actor, chatId, snapshot);
        WorkspaceIndex next;
        try {
            next = replaceCurrent(previous.index(), ref);
            ensureActive(cancelled);
        } catch (RuntimeException failure) {
            cleanupUnpublished(scope, ref);
            throw failure;
        }
        boolean published;
        try {
            published = compareAndSet(scope, previous, next, true);
        } catch (RuntimeException failure) {
            // A connection loss can follow a successful commit. Never delete a potentially live snapshot.
            try {
                Metadata observed = find(scope, false).orElse(null);
                if (observed == null || !observed.index().liveReferences().contains(ref)) {
                    cleanupUnpublished(scope, ref);
                }
            } catch (RuntimeException unavailable) {
                log.warn("Unable to confirm workspace publication, failureType={}",
                        unavailable.getClass().getSimpleName());
            }
            throw failure;
        }
        if (!published) {
            cleanupUnpublished(scope, ref);
            throw conflict();
        }
        safePruneRetired(scope);
        return expectedRevision + 1;
    }

    public long createCheckpoint(TrustedAgentActor actor, String chatId, String name, long expectedRevision,
                                 BooleanSupplier cancelled) {
        Scope scope = new Scope(actor, chatId);
        Metadata current = expected(scope, expectedRevision);
        checkName(name);
        if (current.index().checkpoints().containsKey(name)) {
            throw new WorkspaceException("CHECKPOINT_EXISTS", "Checkpoint name already exists");
        }
        if (current.index().checkpoints().size() >= MAX_CHECKPOINTS) {
            throw new WorkspaceException("WORKSPACE_LIMIT", "Checkpoint limit is reached");
        }
        Map<String, CheckpointVO> checkpoints = new LinkedHashMap<>(current.index().checkpoints());
        checkpoints.put(name, new CheckpointVO(current.index().current(), clock.instant()));
        var next = new WorkspaceIndex(current.index().current(), current.index().previous(),
                checkpoints, current.index().retired(), false);
        ensureActive(cancelled);
        if (!compareAndSet(scope, current, next, true)) throw conflict();
        return expectedRevision + 1;
    }

    public long restoreCheckpoint(TrustedAgentActor actor, String chatId, String name, long expectedRevision,
                                  BooleanSupplier cancelled) {
        Scope scope = new Scope(actor, chatId);
        Metadata current = expected(scope, expectedRevision);
        CheckpointVO checkpoint = requireCheckpoint(current.index(), name);
        // Authenticate and validate the immutable snapshot before republishing its reference.
        readFiles(scope, checkpoint.snapshot());
        var next = replaceCurrent(current.index(), checkpoint.snapshot());
        ensureActive(cancelled);
        if (!compareAndSet(scope, current, next, true)) throw conflict();
        safePruneRetired(scope);
        return expectedRevision + 1;
    }

    public WorkspaceDiffVO diff(TrustedAgentActor actor, String chatId, @Nullable String checkpointName) {
        Scope scope = new Scope(actor, chatId);
        Metadata current = openMetadata(scope);
        SnapshotRefVO base = checkpointName == null
                ? current.index().previous() : requireCheckpoint(current.index(), checkpointName).snapshot();
        return new WorkspaceDiffVO(current.revision(), readFiles(scope, base),
                readFiles(scope, current.index().current()));
    }

    public List<String> checkpoints(TrustedAgentActor actor, String chatId) {
        return List.copyOf(openMetadata(new Scope(actor, chatId)).index().checkpoints().keySet());
    }

    /** Called after authorized chat deletion. Active writers can no longer publish. */
    public void delete(TrustedAgentActor actor, String chatId) {
        Scope scope = new Scope(actor, chatId);
        if (jdbc == null) inlineDeletedChats.put(scope, clock.instant());
        for (int attempt = 0; attempt < 5; attempt++) {
            Optional<Metadata> found = find(scope, false);
            if (found.isEmpty()) return;
            Metadata current = found.orElseThrow();
            if (current.index().deleted()) {
                finishDeletion(scope, current);
                return;
            }
            WorkspaceIndex tombstone = current.index().tombstone();
            if (compareAndSet(scope, current, tombstone, false)) {
                finishDeletion(scope, new Metadata(current.revision() + 1, tombstone, clock.instant()));
                return;
            }
        }
        throw conflict();
    }

    /** Removes expired workspaces and retries known obsolete snapshot cleanup, bounded per invocation. */
    public int purgeExpired(Instant now, int limit) {
        Objects.requireNonNull(now, "now");
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Invalid workspace cleanup limit");
        Instant cutoff = now.minus(RETENTION);
        if (jdbc == null) {
            inlineDeletedChats.entrySet().removeIf(entry -> entry.getValue().isBefore(cutoff));
        }
        List<Scope> candidates = expiredCandidates(cutoff, limit);
        int cleaned = 0;
        for (Scope scope : candidates) {
            try {
                Metadata current = find(scope, false).orElse(null);
                if (current == null) continue;
                if (current.index().deleted()) {
                    if (finishDeletion(scope, current)) cleaned++;
                } else if (current.updatedAt().isBefore(cutoff)) {
                    WorkspaceIndex next = current.index().tombstone();
                    if (compareAndSet(scope, current, next, false)
                            && finishDeletion(scope, new Metadata(current.revision() + 1, next, now))) {
                        cleaned++;
                    }
                } else {
                    pruneRetired(scope);
                }
            } catch (RuntimeException failure) {
                log.warn("Workspace cleanup deferred, failureType={}", failure.getClass().getSimpleName());
            }
        }
        return cleaned;
    }

    private List<Scope> expiredCandidates(Instant cutoff, int limit) {
        if (jdbc == null) {
            return inline.entrySet().stream()
                    .filter(entry -> entry.getValue().index().deleted()
                            || entry.getValue().updatedAt().isBefore(cutoff)
                            || !entry.getValue().index().retired().isEmpty())
                    .limit(limit).map(Map.Entry::getKey).toList();
        }
        return jdbc.query("""
                SELECT tenant_id, subject_type, subject_issuer, subject_id, session_id
                FROM tianji_agent.agent_session
                WHERE app_name = ? AND (updated_at < ?
                  OR session_state ->> 'deleted' = 'true'
                  OR CASE WHEN jsonb_typeof(session_state -> 'retired') = 'array'
                      THEN jsonb_array_length(session_state -> 'retired') ELSE 0 END > 0)
                ORDER BY updated_at, session_id
                LIMIT ?
                """, (rs, idx) -> new Scope(new TrustedAgentActor(rs.getLong("tenant_id"),
                TrustedAgentActor.SubjectType.valueOf(rs.getString("subject_type")),
                rs.getString("subject_id"), rs.getString("subject_issuer")), rs.getString("session_id")),
                APP_NAME, Timestamp.from(cutoff), limit);
    }

    private Metadata openMetadata(Scope scope) {
        Optional<Metadata> found = find(scope, true);
        if (found.isPresent()) return requireLive(found.orElseThrow());
        Instant now = clock.instant();
        var initial = new Metadata(0, WorkspaceIndex.empty(), now);
        if (jdbc == null) {
            if (inlineDeletedChats.containsKey(scope)) throw unavailable();
            Metadata value = inline.putIfAbsent(scope, initial);
            if (inlineDeletedChats.containsKey(scope)) {
                inline.remove(scope, initial);
                throw unavailable();
            }
            return requireLive(value == null ? initial : value);
        }
        // The existing authenticated chat is the authority for the workspace's organization/dept scope.
        jdbc.update("""
                INSERT INTO tianji_agent.agent_session
                    (tenant_id, subject_type, subject_issuer, subject_id, app_name, session_id,
                     session_state, state_codec_version, revision, last_event_sequence,
                     org_id, dept_id, create_user_id, created_at, updated_at)
                SELECT tenant_id, subject_type, subject_issuer, subject_id, ?, session_id,
                    CAST(? AS jsonb), 1, 0, 0, org_id, dept_id, create_user_id, ?, ?
                FROM tianji_agent.agent_session WHERE
                """ + OWNER_PREDICATE + """
                ON CONFLICT (tenant_id, subject_type, subject_issuer, subject_id, app_name, session_id) DO NOTHING
                """, insertParams(scope, initial, now));
        return requireLive(find(scope, true).orElseThrow(TianjiWorkspaceService::unavailable));
    }

    private Object[] insertParams(Scope scope, Metadata metadata, Instant now) {
        var params = new ArrayList<Object>(List.of(APP_NAME, encodeIndex(metadata.index()),
                Timestamp.from(now), Timestamp.from(now)));
        params.addAll(ownerParams(scope, TianjiSiAgentChatRepository.APP_NAME));
        return params.toArray();
    }

    private Optional<Metadata> find(Scope scope, boolean checkReadScope) {
        if (jdbc == null) return Optional.ofNullable(inline.get(scope));
        var sql = new StringBuilder("""
                SELECT session_state::text AS session_state, revision, updated_at
                FROM tianji_agent.agent_session WHERE
                """ + OWNER_PREDICATE);
        List<Object> params = ownerParams(scope, APP_NAME);
        if (checkReadScope) {
            sql.append(" AND EXISTS (SELECT 1 FROM tianji_agent.agent_session WHERE ")
                    .append(OWNER_PREDICATE).append(") ");
            params.addAll(ownerParams(scope, TianjiSiAgentChatRepository.APP_NAME));
            TianquanDataScopeSqlHelper.appendReadPredicate(sql, params, TianquanDataScopeSqlHelper.SqlColumns.standard(""));
        }
        return jdbc.query(sql.toString(), (rs, idx) -> new Metadata(rs.getLong("revision"),
                decodeIndex(rs.getString("session_state")), rs.getTimestamp("updated_at").toInstant()),
                params.toArray()).stream().findFirst();
    }

    private Metadata expected(Scope scope, long expectedRevision) {
        Metadata current = openMetadata(scope);
        if (current.revision() != expectedRevision) throw conflict();
        return current;
    }

    private boolean compareAndSet(Scope scope, Metadata expected, WorkspaceIndex next, boolean requireChat) {
        Instant now = clock.instant();
        if (jdbc == null) {
            if (requireChat && inlineDeletedChats.containsKey(scope)) return false;
            AtomicBoolean changed = new AtomicBoolean();
            inline.computeIfPresent(scope, (key, existing) -> {
                if (existing.revision() != expected.revision() || (requireChat && existing.index().deleted())) {
                    return existing;
                }
                changed.set(true);
                return new Metadata(expected.revision() + 1, next, now);
            });
            return changed.get();
        }
        if (requireChat) assertWriteScope(scope);
        String statement = """
                UPDATE tianji_agent.agent_session SET session_state = CAST(? AS jsonb),
                    revision = revision + 1, updated_at = ?
                WHERE
                """ + OWNER_PREDICATE + " AND revision = ? ";
        var params = new ArrayList<Object>(List.of(encodeIndex(next), Timestamp.from(now)));
        params.addAll(ownerParams(scope, APP_NAME));
        params.add(expected.revision());
        if (requireChat) {
            statement += " AND EXISTS (SELECT 1 FROM tianji_agent.agent_session WHERE " + OWNER_PREDICATE + ") ";
            params.addAll(ownerParams(scope, TianjiSiAgentChatRepository.APP_NAME));
        }
        return jdbc.update(statement, params.toArray()) == 1;
    }

    private void assertWriteScope(Scope scope) {
        if (TianquanDataScopeContext.currentQueryScope() == null && TianquanDataScopeContext.currentActionScope() == null) {
            return;
        }
        jdbc.query("""
                        SELECT org_id, dept_id, create_user_id FROM tianji_agent.agent_session WHERE
                        """ + OWNER_PREDICATE,
                (RowCallbackHandler) rs -> TianquanDataScopeContext.assertWriteAllowed(rs.getLong("org_id"), rs.getLong("dept_id"),
                        null, rs.getString("create_user_id")), ownerParams(scope, APP_NAME).toArray());
    }

    /**
     * Old immutable references are journaled in the same CAS as the new head. An interrupted
     * object-store deletion can be retried without touching references still in use.
     */
    private WorkspaceIndex replaceCurrent(WorkspaceIndex old, @Nullable SnapshotRefVO newRef) {
        var retired = new LinkedHashSet<>(old.retired());
        SnapshotRefVO previous = old.previous();
        if (previous != null && !previous.equals(newRef) && !previous.equals(old.current())
                && old.checkpoints().values().stream().noneMatch(checkpoint -> previous.equals(checkpoint.snapshot()))) {
            retired.add(previous);
        }
        if (retired.size() > MAX_RETIRED_SNAPSHOTS) {
            throw new WorkspaceException("WORKSPACE_LIMIT", "Workspace snapshot cleanup is pending");
        }
        return new WorkspaceIndex(newRef, old.current(), old.checkpoints(), List.copyOf(retired), false);
    }

    private void safePruneRetired(Scope scope) {
        try {
            pruneRetired(scope);
        } catch (RuntimeException failure) {
            log.warn("Workspace snapshot cleanup deferred, failureType={}", failure.getClass().getSimpleName());
        }
    }

    private void pruneRetired(Scope scope) {
        Metadata current = find(scope, false).orElse(null);
        if (current == null || current.index().deleted() || current.index().retired().isEmpty()) return;
        List<SnapshotRefVO> remaining = new ArrayList<>();
        Set<SnapshotRefVO> live = current.index().liveReferences();
        for (SnapshotRefVO ref : current.index().retired()) {
            if (live.contains(ref)) continue;
            try {
                storage.deleteWorkspaceSnapshot(scope.actor(), scope.chatId(), ref);
            } catch (RuntimeException failure) {
                remaining.add(ref);
                log.warn("Workspace snapshot cleanup deferred, failureType={}", failure.getClass().getSimpleName());
            }
        }
        WorkspaceIndex next = new WorkspaceIndex(current.index().current(), current.index().previous(),
                current.index().checkpoints(), remaining, false);
        // Cleanup does not change the user-visible workspace revision or activity time.
        if (jdbc == null) {
            inline.computeIfPresent(scope, (key, existing) -> existing.revision() == current.revision()
                    ? new Metadata(existing.revision(), next, existing.updatedAt()) : existing);
        } else {
            var params = new ArrayList<Object>(List.of(encodeIndex(next)));
            params.addAll(ownerParams(scope, APP_NAME));
            params.add(current.revision());
            jdbc.update("""
                    UPDATE tianji_agent.agent_session SET session_state = CAST(? AS jsonb)
                    WHERE
                    """ + OWNER_PREDICATE + " AND revision = ?", params.toArray());
        }
    }

    private boolean finishDeletion(Scope scope, Metadata metadata) {
        var refs = new LinkedHashSet<>(metadata.index().liveReferences());
        refs.addAll(metadata.index().retired());
        try {
            for (SnapshotRefVO ref : refs) storage.deleteWorkspaceSnapshot(scope.actor(), scope.chatId(), ref);
        } catch (RuntimeException failure) {
            log.warn("Workspace deletion deferred, failureType={}", failure.getClass().getSimpleName());
            return false;
        }
        if (jdbc == null) {
            AtomicBoolean deleted = new AtomicBoolean();
            inline.computeIfPresent(scope, (key, existing) -> {
                if (existing.revision() != metadata.revision() || !existing.index().deleted()) return existing;
                deleted.set(true);
                return null;
            });
            return deleted.get();
        }
        List<Object> params = ownerParams(scope, APP_NAME);
        params.add(metadata.revision());
        return jdbc.update("DELETE FROM tianji_agent.agent_session WHERE " + OWNER_PREDICATE
                + " AND revision = ? AND session_state ->> 'deleted' = 'true'", params.toArray()) > 0;
    }

    private void cleanupUnpublished(Scope scope, SnapshotRefVO ref) {
        try {
            storage.deleteWorkspaceSnapshot(scope.actor(), scope.chatId(), ref);
        } catch (RuntimeException failure) {
            log.warn("Unpublished workspace snapshot cleanup deferred, failureType={}", failure.getClass().getSimpleName());
        }
    }

    private Map<String, byte[]> readFiles(Scope scope, @Nullable SnapshotRefVO reference) {
        if (reference == null) return Map.of();
        try {
            byte[] bytes = storage.loadWorkspaceSnapshot(scope.actor(), scope.chatId(), reference);
            return TianjiWorkspacePaths.freeze(json.readValue(bytes, FILES_TYPE));
        } catch (Exception failure) {
            throw new WorkspaceException("WORKSPACE_UNAVAILABLE", "Workspace snapshot could not be read");
        }
    }

    private byte[] encode(Map<String, byte[]> files) {
        try {
            byte[] data = json.writeValueAsBytes(files);
            if (data.length > TianjiWorkspacePaths.MAX_SNAPSHOT_BYTES) {
                throw new WorkspaceException("WORKSPACE_LIMIT", "Workspace snapshot exceeds storage limit");
            }
            return data;
        } catch (WorkspaceException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new WorkspaceException("WORKSPACE_UNAVAILABLE", "Workspace snapshot could not be encoded");
        }
    }

    private String encodeIndex(WorkspaceIndex index) {
        try {
            return json.writeValueAsString(index);
        } catch (Exception failure) {
            throw new IllegalStateException("Workspace metadata could not be encoded", failure);
        }
    }

    private WorkspaceIndex decodeIndex(String value) {
        try {
            return json.readValue(value, WorkspaceIndex.class);
        } catch (Exception failure) {
            throw new IllegalStateException("Workspace metadata could not be decoded", failure);
        }
    }

    static void ensureActive(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
            throw new WorkspaceException("CANCELLED", "Workspace operation was cancelled");
        }
    }

    private Metadata requireLive(Metadata current) {
        if (current.index().deleted() || !current.updatedAt().plus(RETENTION).isAfter(clock.instant())) throw unavailable();
        return current;
    }

    private static CheckpointVO requireCheckpoint(WorkspaceIndex index, String name) {
        checkName(name);
        CheckpointVO checkpoint = index.checkpoints().get(name);
        if (checkpoint == null) throw new WorkspaceException("CHECKPOINT_NOT_FOUND", "Checkpoint does not exist");
        return checkpoint;
    }

    private static void checkName(String name) {
        if (name == null || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
            throw new IllegalArgumentException("Invalid checkpoint name");
        }
    }

    private static List<Object> ownerParams(Scope scope, String appName) {
        TrustedAgentActor actor = scope.actor();
        return new ArrayList<>(List.of(actor.tenantId(), actor.subjectType().name(), actor.issuerFingerprint(),
                actor.subjectId(), appName, scope.chatId()));
    }

    private static WorkspaceException unavailable() {
        return new WorkspaceException("WORKSPACE_UNAVAILABLE", "Workspace is unavailable");
    }

    private static WorkspaceException conflict() {
        return new WorkspaceException("WORKSPACE_CONFLICT", "Workspace revision changed; refresh and retry with the current revision");
    }

    private record Scope(TrustedAgentActor actor, String chatId) {
        private Scope {
            Objects.requireNonNull(actor, "actor");
            if (chatId == null || !chatId.matches("[A-Za-z0-9_-]{1,128}")) {
                throw new IllegalArgumentException("Invalid chat identifier");
            }
        }
    }

    private record Metadata(long revision, WorkspaceIndex index, Instant updatedAt) { }

    private record WorkspaceIndex(@Nullable SnapshotRefVO current, @Nullable SnapshotRefVO previous,
                                  Map<String, CheckpointVO> checkpoints, List<SnapshotRefVO> retired, boolean deleted) {
        private WorkspaceIndex {
            checkpoints = checkpoints == null ? Map.of() : Map.copyOf(checkpoints);
            retired = retired == null ? List.of() : List.copyOf(retired);
            if (checkpoints.size() > MAX_CHECKPOINTS || retired.size() > MAX_RETIRED_SNAPSHOTS) {
                throw new IllegalArgumentException("Invalid workspace metadata");
            }
        }

        static WorkspaceIndex empty() {
            return new WorkspaceIndex(null, null, Map.of(), List.of(), false);
        }

        WorkspaceIndex tombstone() {
            return new WorkspaceIndex(current, previous, checkpoints, retired, true);
        }

        Set<SnapshotRefVO> liveReferences() {
            var refs = new LinkedHashSet<SnapshotRefVO>();
            if (current != null) refs.add(current);
            if (previous != null) refs.add(previous);
            checkpoints.values().forEach(checkpoint -> {
                if (checkpoint.snapshot() != null) refs.add(checkpoint.snapshot());
            });
            return refs;
        }
    }

    private record CheckpointVO(@Nullable SnapshotRefVO snapshot, Instant createdAt) { }

    public record WorkspaceViewVO(long revision, Map<String, byte[]> files) {
        public WorkspaceViewVO {
            files = TianjiWorkspacePaths.freeze(files);
        }
    }

    public record WorkspaceDiffVO(long revision, Map<String, byte[]> before, Map<String, byte[]> after) {
        public WorkspaceDiffVO {
            before = TianjiWorkspacePaths.freeze(before);
            after = TianjiWorkspacePaths.freeze(after);
        }
    }

    record SnapshotRefVO(String snapshotId, String sha256, int sizeBytes) {
        SnapshotRefVO {
            if (snapshotId == null || !snapshotId.matches("[a-f0-9]{32}") || sha256 == null
                    || !sha256.matches("[a-f0-9]{64}") || sizeBytes <= 0
                    || sizeBytes > TianjiWorkspacePaths.MAX_SNAPSHOT_BYTES) {
                throw new IllegalArgumentException("Invalid workspace snapshot reference");
            }
        }
    }

    public static final class WorkspaceException extends RuntimeException {
        private final String code;
        WorkspaceException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }
}
