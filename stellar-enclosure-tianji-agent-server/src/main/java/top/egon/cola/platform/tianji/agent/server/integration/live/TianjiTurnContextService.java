package top.egon.cola.platform.tianji.agent.server.integration.live;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.domain.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.domain.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiContextContentCryptoService.EncryptedPayloadVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiContextContentCryptoService.TurnContextContentVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextAssembler.AssembledTurnContextVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextAssembler.BudgetExceededAssemblyException;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextAssembler.ContextSourceItemVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextAssembler.ContextTrimStepVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextAssembler.MemoryCandidateSlotVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextAssembler.ZoneMetricsVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextManifestRepository.ExpiredContentRefVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextManifestRepository.PreviousTurnDiffVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextManifestRepository.TurnContextManifestRecordVO;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Persists turn-level context manifests, writes & decrypts 7-day AES-GCM encrypted context payloads in S3,
 * computes previous-turn diffs, records Micrometer metrics, and runs periodic 7-day S3 / 90-day DB retention cleanup (§5.1).
 */
@Slf4j
public class TianjiTurnContextService implements InitializingBean, DisposableBean {

    private static final Duration METADATA_RETENTION = Duration.ofDays(90);

    private final TianjiTurnContextManifestRepository repository;
    @Nullable
    private final TianjiAgentObjectStorageService storageService;
    private final TianjiContextContentCryptoService cryptoService;
    private final TianjiContextObservabilityMetrics metrics;
    private final boolean backgroundCleanupEnabled;
    @Nullable
    private ScheduledExecutorService cleanupExecutor;

    public TianjiTurnContextService(
            TianjiTurnContextManifestRepository repository,
            @Nullable TianjiAgentObjectStorageService storageService,
            TianjiContextContentCryptoService cryptoService,
            TianjiContextObservabilityMetrics metrics,
            boolean backgroundCleanupEnabled) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.storageService = storageService;
        this.cryptoService = Objects.requireNonNull(cryptoService, "cryptoService");
        this.metrics = metrics == null ? TianjiContextObservabilityMetrics.noop() : metrics;
        this.backgroundCleanupEnabled = backgroundCleanupEnabled;
    }

    @Override
    public void afterPropertiesSet() {
        if (!backgroundCleanupEnabled) {
            return;
        }
        cleanupExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "tianji-context-retention");
            t.setDaemon(true);
            return t;
        });
        cleanupExecutor.scheduleWithFixedDelay(this::runRetentionCleanupSafely, 5, 30, TimeUnit.MINUTES);
    }

    @Override
    public void destroy() {
        if (cleanupExecutor != null) {
            cleanupExecutor.shutdownNow();
        }
    }

    public void recordCompletedTurn(
            TrustedAgentActor actor,
            String chatId,
            String runId,
            String turnId,
            String agentKey,
            long agentVersion,
            String agentContentSha256,
            String modelAlias,
            boolean captureContent,
            AssembledTurnContextVO assembled,
            @Nullable Long actualInputTokens,
            @Nullable Long cachedTokens,
            @Nullable Long outputTokens,
            @Nullable String modelAnswer,
            List<Map<String, Object>> autoWrittenMemories) {
        Instant now = Instant.now();
        String safeChatId = (chatId == null || chatId.isBlank()) ? "chat-ephemeral" : chatId.trim();
        String ownerHash = actor.identityFingerprint();

        // Emit Micrometer metrics (no userId tag!)
        assembled.zones().forEach((zoneKey, zoneMetrics) ->
                metrics.recordZoneTokens(actor.tenantId(), agentKey, modelAlias, zoneKey, zoneMetrics.tokens()));
        metrics.recordZoneTokens(actor.tenantId(), agentKey, modelAlias, "TOTAL", assembled.estimatedInputTokens());
        for (ContextTrimStepVO trim : assembled.trims()) {
            metrics.recordTrim(actor.tenantId(), agentKey, modelAlias, trim.reason());
        }
        if (actualInputTokens != null && actualInputTokens > 0L && cachedTokens != null && cachedTokens >= 0L) {
            double ratio = (double) cachedTokens / (double) actualInputTokens;
            metrics.recordCachedTokensRatio(actor.tenantId(), agentKey, modelAlias, ratio);
        }

        String contentRef = null;
        String contentSha256 = null;
        Instant contentExpiresAt = null;
        if (captureContent && storageService != null) {
            try {
                TurnContextContentVO payload = new TurnContextContentVO(
                        1,
                        runId,
                        safeChatId,
                        agentKey,
                        agentVersion,
                        modelAlias,
                        assembled.finalSystemInstruction(),
                        assembled.rollingSummaryBlock(),
                        assembled.userMemoryBlock(),
                        assembled.retrievedEvidenceBlock(),
                        assembled.renderedMessages(),
                        assembled.sortedToolNames(),
                        modelAnswer == null ? "" : modelAnswer,
                        now);
                EncryptedPayloadVO encrypted = cryptoService.encryptPayload(
                        actor.tenantId(), ownerHash, safeChatId, runId, payload, now);
                storageService.putEncryptedContextObject(encrypted.objectKey(), encrypted.ciphertext());
                contentRef = encrypted.objectKey();
                contentSha256 = encrypted.plaintextSha256();
                contentExpiresAt = encrypted.expiresAt();
            } catch (Exception ex) {
                log.warn("Failed to capture encrypted turn context content runId={} errorType={}",
                        runId, ex.getClass().getSimpleName());
            }
        }

        Map<String, Object> compactionMap = new LinkedHashMap<>();
        if (assembled.activeSummary() != null) {
            compactionMap.put("summaryRevision", assembled.activeSummary().summaryRevision());
            compactionMap.put("summarizedThroughTurnId", assembled.activeSummary().summarizedThroughTurnId());
            compactionMap.put("summaryModel", assembled.activeSummary().summaryModel());
            compactionMap.put("summaryPromptRef", assembled.activeSummary().summaryPromptRef());
        } else {
            compactionMap.put("summaryRevision", 0L);
        }
        compactionMap.put("syncCompactionTriggered", assembled.syncCompactionTriggered());
        compactionMap.put("asyncCompactionScheduled", false);

        List<Map<String, Object>> recalledList = new java.util.ArrayList<>();
        for (MemoryCandidateSlotVO m : assembled.injectedMemories()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("scope", m.scopeId());
            item.put("memoryId", m.memoryId());
            item.put("revision", m.revision());
            item.put("kind", m.kind());
            item.put("score", m.score());
            item.put("tokens", m.tokens());
            item.put("injected", true);
            item.put("overriddenByAgent", m.overriddenByAgent());
            recalledList.add(item);
        }
        if (assembled.overriddenMemories() != null) {
            for (MemoryCandidateSlotVO m : assembled.overriddenMemories()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("scope", m.scopeId());
                item.put("memoryId", m.memoryId());
                item.put("revision", m.revision());
                item.put("kind", m.kind());
                item.put("score", m.score());
                item.put("tokens", m.tokens());
                item.put("injected", false);
                item.put("overriddenByAgent", true);
                recalledList.add(item);
            }
        }
        Map<String, Object> memoryMap = new LinkedHashMap<>();
        memoryMap.put("recalled", recalledList);
        memoryMap.put("autoWritten", autoWrittenMemories == null ? List.of() : autoWrittenMemories);

        TurnContextManifestRecordVO record = new TurnContextManifestRecordVO(
                actor.tenantId(),
                actor.issuerFingerprint(),
                actor.subjectType().name(),
                actor.subjectId(),
                safeChatId,
                runId,
                turnId,
                agentKey,
                agentVersion,
                agentContentSha256,
                modelAlias,
                assembled.windowTokens(),
                assembled.outputReserve(),
                assembled.estimatedInputTokens(),
                actualInputTokens != null && actualInputTokens > 0L ? actualInputTokens.intValue() : null,
                cachedTokens != null && cachedTokens >= 0L ? cachedTokens.intValue() : null,
                outputTokens != null && outputTokens > 0L ? outputTokens.intValue() : null,
                assembled.zones(),
                assembled.sources(),
                assembled.trims(),
                compactionMap,
                memoryMap,
                contentRef,
                contentSha256,
                contentExpiresAt,
                0L,
                0L,
                actor.subjectId(),
                now);
        repository.upsert(actor, record);
    }

    public void recordBudgetExceededTurn(
            TrustedAgentActor actor,
            String chatId,
            String runId,
            String turnId,
            String agentKey,
            long agentVersion,
            String agentContentSha256,
            String modelAlias,
            BudgetExceededAssemblyException exceeded) {
        metrics.recordBudgetExceeded(actor.tenantId(), agentKey, modelAlias);
        for (ContextTrimStepVO trim : exceeded.trims()) {
            metrics.recordTrim(actor.tenantId(), agentKey, modelAlias, trim.reason());
        }
        String safeChatId = (chatId == null || chatId.isBlank()) ? "chat-ephemeral" : chatId.trim();
        TurnContextManifestRecordVO record = new TurnContextManifestRecordVO(
                actor.tenantId(),
                actor.issuerFingerprint(),
                actor.subjectType().name(),
                actor.subjectId(),
                safeChatId,
                runId,
                turnId,
                agentKey,
                agentVersion,
                agentContentSha256,
                modelAlias,
                exceeded.windowTokens(),
                exceeded.outputReserve(),
                exceeded.estimatedInputTokens(),
                null,
                null,
                null,
                exceeded.zones(),
                exceeded.sources(),
                exceeded.trims(),
                Map.of("summaryRevision", 0L, "budgetExceeded", true),
                Map.of("recalled", List.of(), "autoWritten", List.of()),
                null,
                null,
                null,
                0L,
                0L,
                actor.subjectId(),
                Instant.now());
        repository.upsert(actor, record);
    }

    public TurnContextManifestViewVO getOwnedManifest(TrustedAgentActor actor, String runId) {
        TurnContextManifestRecordVO current = repository.findOwnedByRunId(actor, runId)
                .orElseThrow(() -> new AgentLedgerException(
                        AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                        "Context manifest not found for run: " + runId));
        TurnContextManifestRecordVO previous = repository.findPreviousOwnedInChat(
                actor, current.chatId(), current.createdAt(), current.runId()).orElse(null);
        PreviousTurnDiffVO diff = TianjiTurnContextManifestRepository.computeDiff(current, previous);
        Instant now = Instant.now();
        boolean contentAvailable = current.contentRef() != null
                && !current.contentRef().isBlank()
                && (current.contentExpiresAt() == null || current.contentExpiresAt().isAfter(now));
        return new TurnContextManifestViewVO(
                current.runId(),
                current.chatId(),
                current.turnId(),
                current.agentKey(),
                current.agentVersion(),
                current.agentContentSha256(),
                current.modelAlias(),
                current.windowTokens(),
                current.outputReserve(),
                current.estimatedInputTokens(),
                current.actualInputTokens(),
                current.cachedTokens(),
                current.outputTokens(),
                current.zones(),
                current.sources(),
                current.trims(),
                current.compaction(),
                current.memory(),
                contentAvailable,
                current.contentSha256(),
                current.contentExpiresAt(),
                current.createdAt(),
                diff);
    }

    public TurnContextContentVO getOwnedContent(TrustedAgentActor actor, String runId) {
        TurnContextManifestRecordVO current = repository.findOwnedByRunId(actor, runId)
                .orElseThrow(() -> new AgentLedgerException(
                        AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                        "Context manifest not found for run: " + runId));
        Instant now = Instant.now();
        if (current.contentRef() == null || current.contentRef().isBlank()
                || (current.contentExpiresAt() != null && !current.contentExpiresAt().isAfter(now))
                || storageService == null) {
            throw new AgentLedgerException(
                    AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                    "Encrypted turn context content is expired or not captured for run: " + runId);
        }
        byte[] encrypted = storageService.getEncryptedContextObject(current.contentRef());
        return cryptoService.decryptPayload(
                actor.tenantId(),
                actor.identityFingerprint(),
                current.chatId(),
                current.runId(),
                encrypted);
    }

    public CleanupReportVO runRetentionCleanup(Instant now) {
        int expiredObjects = 0;
        List<ExpiredContentRefVO> expired = repository.findExpiredContentRefs(now, 200);
        for (ExpiredContentRefVO item : expired) {
            if (storageService != null && item.contentRef() != null && !item.contentRef().isBlank()) {
                storageService.deleteEncryptedContextObject(item.contentRef());
            }
            repository.clearExpiredContentRef(item.tenantId(), item.runId());
            expiredObjects++;
        }
        int purgedMetadata = repository.deleteMetadataOlderThan(now.minus(METADATA_RETENTION));
        return new CleanupReportVO(expiredObjects, purgedMetadata);
    }

    private void runRetentionCleanupSafely() {
        try {
            CleanupReportVO report = runRetentionCleanup(Instant.now());
            if (report.expiredContentCleared() > 0 || report.expiredMetadataDeleted() > 0) {
                log.info("Tianji turn context retention cleanup completed: contentCleared={}, metadataDeleted={}",
                        report.expiredContentCleared(), report.expiredMetadataDeleted());
            }
        } catch (Exception ex) {
            log.warn("Tianji turn context retention cleanup skipped: {}", ex.getMessage());
        }
    }

    public record CleanupReportVO(int expiredContentCleared, int expiredMetadataDeleted) {
    }

    public record TurnContextManifestViewVO(
            String runId,
            String chatId,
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
            boolean contentAvailable,
            @Nullable String contentSha256,
            @Nullable Instant contentExpiresAt,
            Instant createdAt,
            @Nullable PreviousTurnDiffVO previousTurnDiff) {
    }
}
