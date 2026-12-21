package top.egon.cola.platform.tianji.agent.server.integration.live;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.domain.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.domain.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiContextContentCryptoService.TurnContextContentVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiLiveMemoryService.MemoryCenterItemVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextAssembler.ZoneMetricsVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextManifestRepository.TurnContextManifestRecordVO;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanCompiledScopeVO;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanMeDataScopeVO;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Phase 4 DataScope-bounded context & memory governance overview and opt-in audited content
 * inspection service (§5.4 & §6 P4).
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Metadata views ({@code getAgentsSummary}, {@code listDesensitizedRuns}) require
 *       {@code tianji.page.agentContextOverview} page scope, enforce {@code TianquanDataScopeSqlHelper},
 *       and return only pseudonymized user hashes ({@code u-<8hex>}) with zero message/memory text.</li>
 *   <li>High-privilege content inspections ({@code inspectRunContent}, {@code inspectRunMemories})
 *       reject service accounts, require an explicit RBAC3 action grant
 *       ({@code tianji:agent:context:read-content} or {@code tianji:agent:memory:audit} — NOT implied by
 *       {@code TENANT_ADMIN} or {@code TIANJI_ADMIN}), verify DataScope on the target run, require a written
 *       justification of at least 8 non-blank characters, and append an immutable row to
 *       {@code tianji_agent.agent_observability_access_audit} BEFORE returning redacted data.</li>
 * </ul>
 */
@Slf4j
public class TianjiObservabilityAdminService {

    public static final String PAGE_OVERVIEW = "tianji.page.agentContextOverview";
    public static final String ACTION_READ_META = "tianji:agent:context:read-meta";
    public static final String ACTION_READ_CONTENT = "tianji:agent:context:read-content";
    public static final String ACTION_AUDIT_MEMORY = "tianji:agent:memory:audit";

    public static final String RESOURCE_CONTEXT_CONTENT = "CONTEXT_CONTENT";
    public static final String RESOURCE_MEMORY_CONTENT = "MEMORY_CONTENT";
    public static final int MIN_AUDIT_REASON_LENGTH = 8;

    private static final List<String> ZONE_KEYS = List.of("Z0", "Z1", "Z2", "Z3", "Z4", "Z5");

    @Nullable
    private final JdbcTemplate jdbc;
    private final TianjiTurnContextManifestRepository manifestRepository;
    private final TianjiLiveMemoryRepository memoryRepository;
    private final TianjiLiveMemoryService memoryService;
    @Nullable
    private final TianjiAgentObjectStorageService storageService;
    private final TianjiContextContentCryptoService cryptoService;
    private final TianjiContextObservabilityMetrics metrics;

    private final List<ObservabilityAccessAuditVO> inlineAudits = new CopyOnWriteArrayList<>();
    private final AtomicLong inlineAuditSeq = new AtomicLong(1L);

    public TianjiObservabilityAdminService(
            @Nullable JdbcTemplate jdbc,
            TianjiTurnContextManifestRepository manifestRepository,
            TianjiLiveMemoryRepository memoryRepository,
            TianjiLiveMemoryService memoryService,
            @Nullable TianjiAgentObjectStorageService storageService,
            TianjiContextContentCryptoService cryptoService,
            @Nullable TianjiContextObservabilityMetrics metrics) {
        this.jdbc = jdbc;
        this.manifestRepository = Objects.requireNonNull(manifestRepository, "manifestRepository");
        this.memoryRepository = Objects.requireNonNull(memoryRepository, "memoryRepository");
        this.memoryService = Objects.requireNonNull(memoryService, "memoryService");
        this.storageService = storageService;
        this.cryptoService = Objects.requireNonNull(cryptoService, "cryptoService");
        this.metrics = metrics == null ? TianjiContextObservabilityMetrics.noop() : metrics;
    }

    public AgentsObservabilitySummaryVO getAgentsSummary(TrustedAgentActor caller) {
        TianquanMeDataScopeVO me = requireOverviewReadActor(caller);
        boolean canInspectContent = hasExplicitHighPrivilegeAction(me, ACTION_READ_CONTENT);
        boolean canAuditMemories = hasExplicitHighPrivilegeAction(me, ACTION_AUDIT_MEMORY);

        List<TurnContextManifestRecordVO> recent = manifestRepository.listDataScopeBoundedRecent(
                caller.tenantId(), null, 500);
        Map<String, Long> gateDropsByAgent = memoryRepository.countDataScopeBoundedGateDropsByAgent(caller.tenantId());

        Map<String, List<TurnContextManifestRecordVO>> byAgent = new LinkedHashMap<>();
        for (TurnContextManifestRecordVO row : recent) {
            byAgent.computeIfAbsent(row.agentKey(), k -> new ArrayList<>()).add(row);
        }

        long totalTurns = recent.size();
        long totalCompactions = 0L;
        long totalMemoryRecalls = 0L;
        long totalMemoryWrites = 0L;
        long totalGateDrops = gateDropsByAgent.values().stream().mapToLong(Long::longValue).sum();

        Set<String> allAgents = new LinkedHashSet<>(byAgent.keySet());
        allAgents.addAll(gateDropsByAgent.keySet());

        List<AgentContextSummaryRowVO> agentRows = new ArrayList<>();
        for (String agentKey : allAgents) {
            List<TurnContextManifestRecordVO> rows = byAgent.getOrDefault(agentKey, List.of());
            long turnCount = rows.size();
            Set<String> distinctOwners = new LinkedHashSet<>();
            List<Integer> inputTokens = new ArrayList<>(rows.size());
            long sumInput = 0L;
            long sumCached = 0L;
            long sumActualForCache = 0L;
            long trimTurnCount = 0L;
            long compactionTurnCount = 0L;
            long recalledHits = 0L;
            long autoWritten = 0L;
            Map<String, Long> zoneSums = new LinkedHashMap<>();
            ZONE_KEYS.forEach(z -> zoneSums.put(z, 0L));
            Instant lastTurnAt = null;

            for (TurnContextManifestRecordVO r : rows) {
                distinctOwners.add(r.ownerIssuer() + "|" + r.ownerType() + "|" + r.ownerId());
                int tok = r.actualInputTokens() != null && r.actualInputTokens() > 0
                        ? r.actualInputTokens()
                        : r.estimatedInputTokens();
                inputTokens.add(tok);
                sumInput += tok;
                if (r.actualInputTokens() != null && r.actualInputTokens() > 0 && r.cachedTokens() != null && r.cachedTokens() >= 0) {
                    sumCached += r.cachedTokens();
                    sumActualForCache += r.actualInputTokens();
                }
                if (r.trims() != null && !r.trims().isEmpty()) {
                    trimTurnCount++;
                }
                if (extractSummaryRevision(r.compaction()) > 0L
                        || Boolean.TRUE.equals(r.compaction().get("syncCompactionTriggered"))) {
                    compactionTurnCount++;
                }
                int recCnt = extractInjectedRecallCount(r.memory());
                int wrCnt = extractListSize(r.memory(), "autoWritten");
                recalledHits += recCnt;
                autoWritten += wrCnt;
                for (String z : ZONE_KEYS) {
                    ZoneMetricsVO zm = r.zones() == null ? null : r.zones().get(z);
                    if (zm != null) {
                        zoneSums.put(z, zoneSums.get(z) + Math.max(0, zm.tokens()));
                    }
                }
                if (lastTurnAt == null || r.createdAt().isAfter(lastTurnAt)) {
                    lastTurnAt = r.createdAt();
                }
            }

            totalCompactions += compactionTurnCount;
            totalMemoryRecalls += recalledHits;
            totalMemoryWrites += autoWritten;

            int avgInput = turnCount == 0 ? 0 : (int) Math.round((double) sumInput / turnCount);
            int p95Input = percentile95(inputTokens);
            double cacheRatio = sumActualForCache <= 0L ? 0.0d : Math.min(1.0d, (double) sumCached / sumActualForCache);
            Map<String, Integer> avgZones = new LinkedHashMap<>();
            for (String z : ZONE_KEYS) {
                avgZones.put(z, turnCount == 0 ? 0 : (int) Math.round((double) zoneSums.get(z) / turnCount));
            }
            long agentGateDrops = gateDropsByAgent.getOrDefault(agentKey, 0L);

            agentRows.add(new AgentContextSummaryRowVO(
                    agentKey,
                    turnCount,
                    distinctOwners.size(),
                    avgInput,
                    p95Input,
                    cacheRatio,
                    trimTurnCount,
                    compactionTurnCount,
                    recalledHits,
                    autoWritten,
                    agentGateDrops,
                    avgZones,
                    lastTurnAt));
        }

        agentRows.sort(Comparator.comparingLong(AgentContextSummaryRowVO::turnCount).reversed()
                .thenComparing(AgentContextSummaryRowVO::agentKey));

        return new AgentsObservabilitySummaryVO(
                canInspectContent,
                canAuditMemories,
                totalTurns,
                totalCompactions,
                totalMemoryRecalls,
                totalMemoryWrites,
                totalGateDrops,
                List.copyOf(agentRows));
    }

    public List<DesensitizedObservedTurnVO> listDesensitizedRuns(
            TrustedAgentActor caller,
            @Nullable String agentKey,
            int limit) {
        requireOverviewReadActor(caller);
        int bounded = Math.max(1, Math.min(200, limit));
        List<TurnContextManifestRecordVO> rows = manifestRepository.listDataScopeBoundedRecent(
                caller.tenantId(), agentKey, bounded);
        Instant now = Instant.now();
        List<DesensitizedObservedTurnVO> out = new ArrayList<>(rows.size());
        for (TurnContextManifestRecordVO r : rows) {
            boolean contentAvailable = r.contentRef() != null
                    && !r.contentRef().isBlank()
                    && (r.contentExpiresAt() == null || r.contentExpiresAt().isAfter(now));
            Map<String, Integer> zoneTokens = new LinkedHashMap<>();
            for (String z : ZONE_KEYS) {
                ZoneMetricsVO zm = r.zones() == null ? null : r.zones().get(z);
                zoneTokens.put(z, zm == null ? 0 : zm.tokens());
            }
            out.add(new DesensitizedObservedTurnVO(
                    r.runId(),
                    r.chatId(),
                    r.agentKey(),
                    r.agentVersion(),
                    r.modelAlias(),
                    pseudonymizeOwner(r.tenantId(), r.ownerIssuer(), r.ownerType(), r.ownerId()),
                    r.estimatedInputTokens(),
                    r.actualInputTokens(),
                    r.cachedTokens(),
                    r.outputTokens(),
                    r.windowTokens(),
                    r.trims() == null ? 0 : r.trims().size(),
                    extractSummaryRevision(r.compaction()),
                    extractInjectedRecallCount(r.memory()),
                    extractListSize(r.memory(), "autoWritten"),
                    contentAvailable,
                    zoneTokens,
                    r.createdAt()));
        }
        return List.copyOf(out);
    }

    public TurnContextContentVO inspectRunContent(
            TrustedAgentActor caller,
            String runId,
            String rawReason) {
        TianquanMeDataScopeVO me = requireExplicitHighPrivilegeActor(caller, ACTION_READ_CONTENT);
        String reason = validateAuditReason(rawReason);

        TurnContextManifestRecordVO row = manifestRepository.findDataScopeBoundedByRunId(caller.tenantId(), runId)
                .orElseThrow(() -> new AgentLedgerException(
                        AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                        "Context manifest not found within authorized data scope: " + runId));
        verifyActionScopeCoversRow(me, ACTION_READ_CONTENT, row);

        Instant now = Instant.now();
        if (row.contentRef() == null || row.contentRef().isBlank()
                || (row.contentExpiresAt() != null && !row.contentExpiresAt().isAfter(now))
                || storageService == null) {
            throw new AgentLedgerException(
                    AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                    "Encrypted turn context content is expired or not captured for run: " + runId);
        }

        TrustedAgentActor targetOwner = reconstructTargetOwner(row);
        byte[] encrypted = storageService.getEncryptedContextObject(row.contentRef());
        TurnContextContentVO decrypted = cryptoService.decryptPayload(
                row.tenantId(),
                targetOwner.identityFingerprint(),
                row.chatId(),
                row.runId(),
                encrypted);

        // Mandatory append-only audit write + Prometheus counter BEFORE returning content!
        appendImmutableAuditRow(
                caller.tenantId(),
                resolveViewerSubject(caller, me),
                me.staffId(),
                targetOwner.issuerFingerprint(),
                targetOwner.subjectType().name(),
                targetOwner.subjectId(),
                RESOURCE_CONTEXT_CONTENT,
                row.runId(),
                null,
                null,
                reason,
                me.orgId() == null ? 0L : me.orgId(),
                me.deptId() == null ? 0L : me.deptId(),
                now);
        metrics.recordAdminContentRead(caller.tenantId(), RESOURCE_CONTEXT_CONTENT);
        return decrypted;
    }

    public AuditedMemoryInspectionResultVO inspectRunMemories(
            TrustedAgentActor caller,
            String runId,
            @Nullable String scopeId,
            String rawReason) {
        TianquanMeDataScopeVO me = requireExplicitHighPrivilegeActor(caller, ACTION_AUDIT_MEMORY);
        String reason = validateAuditReason(rawReason);

        TurnContextManifestRecordVO row = manifestRepository.findDataScopeBoundedByRunId(caller.tenantId(), runId)
                .orElseThrow(() -> new AgentLedgerException(
                        AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                        "Context manifest not found within authorized data scope: " + runId));
        verifyActionScopeCoversRow(me, ACTION_AUDIT_MEMORY, row);

        TrustedAgentActor targetOwner = reconstructTargetOwner(row);
        String effectiveScope = (scopeId == null || scopeId.isBlank()) ? null : scopeId.trim();
        List<MemoryCenterItemVO> items = memoryService.listCenterItems(
                targetOwner, effectiveScope, "ACTIVE", null, 200);

        Instant now = Instant.now();
        long auditId = appendImmutableAuditRow(
                caller.tenantId(),
                resolveViewerSubject(caller, me),
                me.staffId(),
                targetOwner.issuerFingerprint(),
                targetOwner.subjectType().name(),
                targetOwner.subjectId(),
                RESOURCE_MEMORY_CONTENT,
                row.runId(),
                effectiveScope == null ? ("agent:" + row.agentKey()) : effectiveScope,
                null,
                reason,
                me.orgId() == null ? 0L : me.orgId(),
                me.deptId() == null ? 0L : me.deptId(),
                now);
        metrics.recordAdminContentRead(caller.tenantId(), RESOURCE_MEMORY_CONTENT);

        return new AuditedMemoryInspectionResultVO(
                auditId,
                row.runId(),
                pseudonymizeOwner(row.tenantId(), row.ownerIssuer(), row.ownerType(), row.ownerId()),
                items);
    }

    public List<ObservabilityAccessAuditVO> listOwnedAuditTrail(TrustedAgentActor owner, int limit) {
        Objects.requireNonNull(owner, "owner");
        int bounded = Math.max(1, Math.min(200, limit));
        String ownerType = owner.subjectType().name();
        if (jdbc == null) {
            return inlineAudits.stream()
                    .filter(a -> a.tenantId() == owner.tenantId()
                            && owner.issuerFingerprint().equals(a.targetOwnerIssuer())
                            && ownerType.equals(a.targetOwnerType())
                            && owner.subjectId().equals(a.targetOwnerId()))
                    .sorted(Comparator.comparing(ObservabilityAccessAuditVO::createdAt).reversed()
                            .thenComparing(Comparator.comparingLong(ObservabilityAccessAuditVO::auditId).reversed()))
                    .limit(bounded)
                    .toList();
        }
        return jdbc.query("""
                        SELECT audit_id, tenant_id, viewer_subject, target_owner_issuer, target_owner_type, target_owner_id,
                               resource_kind, target_run_id, target_scope_id, target_memory_id, reason, created_at
                        FROM tianji_agent.agent_observability_access_audit
                        WHERE tenant_id = ? AND target_owner_issuer = ? AND target_owner_type = ? AND target_owner_id = ?
                        ORDER BY created_at DESC, audit_id DESC
                        LIMIT ?
                        """,
                (rs, idx) -> new ObservabilityAccessAuditVO(
                        rs.getLong("audit_id"),
                        rs.getLong("tenant_id"),
                        rs.getString("viewer_subject"),
                        rs.getString("target_owner_issuer"),
                        rs.getString("target_owner_type"),
                        rs.getString("target_owner_id"),
                        rs.getString("resource_kind"),
                        rs.getString("target_run_id"),
                        rs.getString("target_scope_id"),
                        rs.getString("target_memory_id"),
                        rs.getString("reason"),
                        rs.getTimestamp("created_at").toInstant()),
                owner.tenantId(),
                owner.issuerFingerprint(),
                ownerType,
                owner.subjectId(),
                bounded);
    }

    public static boolean hasExplicitHighPrivilegeAction(@Nullable TianquanMeDataScopeVO me, String actionCode) {
        if (me == null || me.serviceAccount() || actionCode == null || actionCode.isBlank()) {
            return false;
        }
        // Intentionally does NOT fall back to me.hasTenantAdminRole()!
        // High-privilege content/memory inspection must be explicitly granted in tq_role_action_grant
        // (or held by platform SYSTEM_SUPER_ADMIN).
        return me.superAdmin()
                || me.actionCodes().contains(actionCode)
                || me.actionScopes().containsKey(actionCode);
    }

    private static TianquanMeDataScopeVO requireOverviewReadActor(TrustedAgentActor caller) {
        Objects.requireNonNull(caller, "caller");
        TianquanMeDataScopeVO me = TianquanDataScopeContext.currentActor();
        if (me == null || me.serviceAccount() || me.tenantId() != caller.tenantId()) {
            throw denied("Agent observability overview requires an authorized human administrator session");
        }
        boolean hasMenu = me.superAdmin()
                || me.pageCodes().contains(PAGE_OVERVIEW)
                || me.menuScopes().containsKey(PAGE_OVERVIEW)
                || me.actionCodes().contains(ACTION_READ_META)
                || me.actionScopes().containsKey(ACTION_READ_META);
        if (!hasMenu) {
            throw denied("Current identity is not granted tianji.page.agentContextOverview");
        }
        TianquanCompiledScopeVO compiled = me.resolveMenuScope(PAGE_OVERVIEW);
        if (compiled == null || compiled.deny()) {
            throw denied("Current data scope denies access to tianji.page.agentContextOverview");
        }
        return me;
    }

    private static TianquanMeDataScopeVO requireExplicitHighPrivilegeActor(
            TrustedAgentActor caller,
            String requiredAction) {
        TianquanMeDataScopeVO me = requireOverviewReadActor(caller);
        if (!hasExplicitHighPrivilegeAction(me, requiredAction)) {
            throw denied("Missing explicit opt-in RBAC3 action grant: " + requiredAction);
        }
        return me;
    }

    private static void verifyActionScopeCoversRow(
            TianquanMeDataScopeVO me,
            String actionCode,
            TurnContextManifestRecordVO row) {
        if (me.superAdmin()) {
            return;
        }
        TianquanCompiledScopeVO scope = me.actionScopes().get(actionCode);
        if (scope == null) {
            scope = me.resolveMenuScope(PAGE_OVERVIEW);
        }
        if (scope == null || scope.deny()) {
            throw denied("Action data scope denies inspection on target run");
        }
        if (scope.all()) {
            return;
        }
        if (scope.selfOnly()) {
            Set<String> selfIds = me.selfIdentifiers(null);
            if (!selfIds.contains(row.createUserId()) && !selfIds.contains(row.ownerId())) {
                throw denied("Action data scope is SELF-only and does not cover target run");
            }
            return;
        }
        boolean orgAllowed = !scope.orgIds().isEmpty() && scope.orgIds().contains(row.orgId());
        boolean deptAllowed = !scope.deptIds().isEmpty() && scope.deptIds().contains(row.deptId());
        Set<String> selfIds = me.selfIdentifiers(null);
        boolean selfAllowed = selfIds.contains(row.createUserId()) || selfIds.contains(row.ownerId());
        if (!orgAllowed && !deptAllowed && !selfAllowed) {
            throw denied("Target run is outside caller's authorized org/dept data scope");
        }
    }

    private static String validateAuditReason(@Nullable String rawReason) {
        if (rawReason == null) {
            throw new AgentLedgerException(
                    AgentErrorCodeEnum.TIANJI_INVALID_COMMAND,
                    "Audit reason is required (>= 8 characters)");
        }
        String trimmed = rawReason.trim();
        if (trimmed.length() < MIN_AUDIT_REASON_LENGTH || trimmed.length() > 500) {
            throw new AgentLedgerException(
                    AgentErrorCodeEnum.TIANJI_INVALID_COMMAND,
                    "Audit reason must be between 8 and 500 characters");
        }
        return trimmed;
    }

    private long appendImmutableAuditRow(
            long tenantId,
            String viewerSubject,
            @Nullable Long viewerStaffId,
            String targetOwnerIssuer,
            String targetOwnerType,
            String targetOwnerId,
            String resourceKind,
            @Nullable String targetRunId,
            @Nullable String targetScopeId,
            @Nullable String targetMemoryId,
            String reason,
            long viewerOrgId,
            long viewerDeptId,
            Instant createdAt) {
        if (jdbc == null) {
            long id = inlineAuditSeq.getAndIncrement();
            inlineAudits.add(new ObservabilityAccessAuditVO(
                    id,
                    tenantId,
                    viewerSubject,
                    targetOwnerIssuer,
                    targetOwnerType,
                    targetOwnerId,
                    resourceKind,
                    targetRunId,
                    targetScopeId,
                    targetMemoryId,
                    reason,
                    createdAt));
            return id;
        }
        Long id = jdbc.queryForObject("""
                        INSERT INTO tianji_agent.agent_observability_access_audit (
                            tenant_id, viewer_subject, viewer_staff_id,
                            target_owner_issuer, target_owner_type, target_owner_id,
                            resource_kind, target_run_id, target_scope_id, target_memory_id,
                            reason, viewer_org_id, viewer_dept_id, created_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        RETURNING audit_id
                        """,
                Long.class,
                tenantId,
                viewerSubject,
                viewerStaffId,
                targetOwnerIssuer,
                targetOwnerType,
                targetOwnerId,
                resourceKind,
                targetRunId,
                targetScopeId,
                targetMemoryId,
                reason,
                viewerOrgId,
                viewerDeptId,
                Timestamp.from(createdAt));
        return id == null ? 0L : id;
    }

    private static TrustedAgentActor reconstructTargetOwner(TurnContextManifestRecordVO row) {
        TrustedAgentActor.SubjectType subjectType = "SERVICE".equalsIgnoreCase(row.ownerType())
                || "APPLICATION".equalsIgnoreCase(row.ownerType())
                ? TrustedAgentActor.SubjectType.SERVICE
                : TrustedAgentActor.SubjectType.USER;
        return new TrustedAgentActor(row.tenantId(), subjectType, row.ownerId(), row.ownerIssuer());
    }

    private static String resolveViewerSubject(TrustedAgentActor caller, TianquanMeDataScopeVO me) {
        if (me.username() != null && !me.username().isBlank()) {
            return me.username().trim();
        }
        return caller.subjectId();
    }

    static String pseudonymizeOwner(long tenantId, String ownerIssuer, String ownerType, String ownerId) {
        try {
            String raw = tenantId + "|" + ownerIssuer + "|" + ownerType + "|" + ownerId;
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return "u-" + HexFormat.of().formatHex(digest, 0, 4);
        } catch (Exception ex) {
            return "u-redacted";
        }
    }

    private static int percentile95(List<Integer> values) {
        if (values.isEmpty()) {
            return 0;
        }
        List<Integer> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int idx = Math.min(sorted.size() - 1, (int) Math.ceil(sorted.size() * 0.95d) - 1);
        return sorted.get(Math.max(0, idx));
    }

    private static long extractSummaryRevision(Map<String, Object> compaction) {
        if (compaction == null) {
            return 0L;
        }
        Object val = compaction.get("summaryRevision");
        return val instanceof Number n ? n.longValue() : 0L;
    }

    private static int extractInjectedRecallCount(Map<String, Object> memory) {
        if (memory == null || !(memory.get("recalled") instanceof List<?> list)) {
            return 0;
        }
        int cnt = 0;
        for (Object item : list) {
            if (item instanceof Map<?, ?> m && !Boolean.FALSE.equals(m.get("injected"))) {
                cnt++;
            }
        }
        return cnt;
    }

    private static int extractListSize(Map<String, Object> map, String key) {
        if (map == null || !(map.get(key) instanceof List<?> list)) {
            return 0;
        }
        return list.size();
    }

    private static AgentLedgerException denied(String message) {
        return new AgentLedgerException(AgentErrorCodeEnum.TIANJI_PERMISSION_DENIED, message);
    }

    public record AgentContextSummaryRowVO(
            String agentKey,
            long turnCount,
            int distinctUsers,
            int avgInputTokens,
            int p95InputTokens,
            double cachedTokensRatio,
            long trimTurnCount,
            long compactionTurnCount,
            long recalledMemoryHits,
            long autoWrittenCount,
            long gateDropCount,
            Map<String, Integer> avgZones,
            @Nullable Instant lastTurnAt) {
    }

    public record AgentsObservabilitySummaryVO(
            boolean canInspectContextContent,
            boolean canAuditMemories,
            long totalTurns,
            long totalCompactions,
            long totalMemoryRecalls,
            long totalMemoryWrites,
            long totalGateDrops,
            List<AgentContextSummaryRowVO> agents) {
    }

    public record DesensitizedObservedTurnVO(
            String runId,
            String chatId,
            String agentKey,
            long agentVersion,
            String modelAlias,
            String userPseudonym,
            int estimatedInputTokens,
            @Nullable Integer actualInputTokens,
            @Nullable Integer cachedTokens,
            @Nullable Integer outputTokens,
            int windowTokens,
            int trimCount,
            long summaryRevision,
            int recalledCount,
            int autoWrittenCount,
            boolean contentAvailable,
            Map<String, Integer> zones,
            Instant createdAt) {
    }

    public record AuditedMemoryInspectionResultVO(
            long auditId,
            String runId,
            String userPseudonym,
            List<MemoryCenterItemVO> items) {
    }

    public record ObservabilityAccessAuditVO(
            long auditId,
            long tenantId,
            String viewerSubject,
            String targetOwnerIssuer,
            String targetOwnerType,
            String targetOwnerId,
            String resourceKind,
            @Nullable String targetRunId,
            @Nullable String targetScopeId,
            @Nullable String targetMemoryId,
            String reason,
            Instant createdAt) {
    }
}
