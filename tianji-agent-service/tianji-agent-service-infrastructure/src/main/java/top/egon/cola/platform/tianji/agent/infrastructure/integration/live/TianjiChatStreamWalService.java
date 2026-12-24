package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import lombok.extern.slf4j.Slf4j;
import org.redisson.Redisson;
import org.redisson.api.RBucket;
import org.redisson.api.RMap;
import org.redisson.api.RStream;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.api.stream.StreamAddArgs;
import org.redisson.api.stream.StreamMessageId;
import org.redisson.api.stream.StreamRangeArgs;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.ClusterServersConfig;
import org.redisson.config.Config;
import org.redisson.config.SingleServerConfig;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.common.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.application.port.TianjiLiveSharedTypes.ActiveChatRunVO;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;

import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decoupled Write-Ahead Log (WAL) for interactive Agent SSE streaming backed by Redis Stream
 * ({@link RStream} {@code XADD}/{@code XRANGE}) + {@link RTopic} lightweight wakeup notifications on
 * Redis Cluster, with an isomorphic zero-dependency in-memory implementation for local unit tests.
 *
 * <p>Key design properties:
 * <ul>
 *   <li>All Redis keys for a chat session share cluster hash-tag {@code {<chatId>}} so {@code dedup},
 *       {@code active}, {@code runId -> walId}, {@code meta}, and {@code stream} land on one slot.</li>
 *   <li>Consumers NEVER issue blocking {@code XREAD BLOCK} commands that would pin Redisson pool
 *       connections; instead, producers publish a lightweight wakeup on {@link RTopic} after {@code XADD}
 *       and consumers pull missed/live entries via non-blocking exclusive {@code XRANGE (cursor, +)}.</li>
 *   <li>Every stream frame carries its Redis Stream Entry ID ({@code id: <ms>-<seq>}), enabling exact,
 *       idempotent {@code Last-Event-ID} catch-up after mobile/elevator network drops or page refreshes.</li>
 *   <li>Strict {@code OwnerKey} verification prevents cross-user {@code runId} or {@code chatId} snooping.</li>
 * </ul>
 */
@Slf4j
public class TianjiChatStreamWalService implements DisposableBean {

    private static final Pattern STREAM_ID_PATTERN = Pattern.compile("^(\\d+)(?:-(\\d+))?$");
    private static final Set<String> TERMINAL_EVENTS = Set.of("run_finished", "error");
    private static final Set<String> TERMINAL_STATUSES = Set.of("COMPLETED", "FAILED", "CANCELLED");
    private static final int XRANGE_BATCH_SIZE = 256;

    private final TianjiIntegratedRuntimeProperties.StreamWalProperties config;
    private final TianjiContextObservabilityMetrics metrics;
    private final WalBackend backend;
    @Nullable
    private final RedissonClient ownedRedisson;
    @Nullable
    private final RedissonClient sharedRedisson;

    public TianjiChatStreamWalService(
            TianjiIntegratedRuntimeProperties properties,
            @Nullable TianjiContextObservabilityMetrics metrics) {
        Objects.requireNonNull(properties, "properties");
        this.config = properties.getStreamWal();
        this.metrics = metrics == null ? TianjiContextObservabilityMetrics.noop() : metrics;
        if (this.config.isRedisEnabled()) {
            RedissonClient client = createDedicatedRedisson(this.config);
            this.ownedRedisson = client;
            this.sharedRedisson = client;
            this.backend = new RedissonWalBackend(client, this.config.getTtl(), this.config.getMaxEntries());
            log.info("Initialized TianjiChatStreamWalService in REDIS mode (cluster={}, ssl={}, host={}:{}, ttl={})",
                    this.config.isCluster(), this.config.isSsl(), this.config.getHost(),
                    this.config.getPort(), this.config.getTtl());
        } else {
            this.ownedRedisson = null;
            this.sharedRedisson = null;
            this.backend = new InMemoryWalBackend(this.config.getTtl(), this.config.getMaxEntries());
            log.info("Initialized TianjiChatStreamWalService in IN_MEMORY mode (ttl={})", this.config.getTtl());
        }
    }

    public TianjiChatStreamWalService(
            TianjiIntegratedRuntimeProperties.StreamWalProperties config,
            @Nullable TianjiContextObservabilityMetrics metrics,
            RedissonClient externalRedisson) {
        this.config = Objects.requireNonNull(config, "config");
        this.metrics = metrics == null ? TianjiContextObservabilityMetrics.noop() : metrics;
        this.ownedRedisson = null;
        this.sharedRedisson = Objects.requireNonNull(externalRedisson, "externalRedisson");
        this.backend = new RedissonWalBackend(
                this.sharedRedisson,
                config.getTtl(),
                config.getMaxEntries());
    }

    @Nullable
    RedissonClient sharedRedissonClient() {
        return sharedRedisson;
    }

    @Override
    public void destroy() {
        if (ownedRedisson != null) {
            try {
                ownedRedisson.shutdown(1, 5, TimeUnit.SECONDS);
            } catch (Exception ex) {
                log.debug("Shutting down TianjiChatStreamWalService Redisson client failed: {}", ex.getMessage());
            }
        }
    }

    public TianjiIntegratedRuntimeProperties.StreamWalProperties config() {
        return config;
    }

    /**
     * Atomically claims a new WAL session for {@code (ownerKey, chatId, clientMessageId)} or attaches
     * to an already in-flight/recent WAL session with the same {@code clientMessageId}.
     */
    public AcquireOutcomeVO acquireOrAttach(
            TrustedAgentActor actor,
            String chatId,
            String clientMessageId,
            String agentKey,
            @Nullable String agentDisplayName,
            String userMessageId,
            String userMessageContent,
            @Nullable String activeSkillKey,
            Instant startedAt) {
        Objects.requireNonNull(actor, "actor");
        String normChatId = requireNonBlank(chatId, "chatId");
        String normClientMsgId = requireNonBlank(clientMessageId, "clientMessageId");
        String ownerHash = computeOwnerHash(actor);
        String candidateWalId = "wal-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        String dedupVal = ownerHash + "|" + candidateWalId;

        String existing = backend.putDedupIfAbsent(normChatId, normClientMsgId, dedupVal);
        if (existing != null) {
            ParsedDedup parsed = parseDedupValue(existing);
            if (!ownerHash.equals(parsed.ownerHash())) {
                throw notFound(normChatId);
            }
            Map<String, String> meta = backend.getMeta(normChatId, parsed.walId());
            if (!meta.isEmpty() && ownerHash.equals(meta.get("ownerHash"))) {
                metrics.recordSseProducerRun(actor.tenantId(), "dedup_attached");
                return new AcquireOutcomeVO(parsed.walId(), true);
            }
            // Previous dedup entry pointed to an evicted WAL; overwrite cleanly
            backend.forcePutDedup(normChatId, normClientMsgId, dedupVal);
        }

        Map<String, String> initialMeta = new LinkedHashMap<>();
        initialMeta.put("walId", candidateWalId);
        initialMeta.put("ownerHash", ownerHash);
        initialMeta.put("tenantId", Long.toString(actor.tenantId()));
        initialMeta.put("chatId", normChatId);
        initialMeta.put("clientMessageId", normClientMsgId);
        initialMeta.put("runId", "");
        initialMeta.put("agentKey", agentKey == null ? "" : agentKey.trim());
        initialMeta.put("agentDisplayName", agentDisplayName == null ? "" : agentDisplayName.trim());
        initialMeta.put("userMessageId", userMessageId == null ? "" : userMessageId.trim());
        initialMeta.put("userMessageContent", truncate(userMessageContent, 4_000));
        initialMeta.put("activeSkillKey", activeSkillKey == null ? "" : activeSkillKey.trim());
        initialMeta.put("status", "RUNNING");
        initialMeta.put("cancelRequested", "false");
        initialMeta.put("startedAt", (startedAt == null ? Instant.now() : startedAt).toString());

        backend.saveMeta(normChatId, candidateWalId, initialMeta);
        backend.setActiveWal(normChatId, candidateWalId);
        return new AcquireOutcomeVO(candidateWalId, false);
    }

    /**
     * Rolls back an acquisition if synchronous pre-flight validation fails before the producer starts.
     */
    public void abortAcquisition(String chatId, String clientMessageId, String walId) {
        backend.abortWal(chatId.trim(), clientMessageId.trim(), walId.trim());
    }

    public void bindRunId(
            String chatId,
            String walId,
            String runId,
            String agentKey,
            @Nullable String agentDisplayName) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        backend.bindRunId(
                chatId.trim(),
                walId.trim(),
                runId.trim(),
                agentKey == null ? "" : agentKey.trim(),
                agentDisplayName == null ? "" : agentDisplayName.trim());
    }

    public String appendFrame(
            String chatId,
            String walId,
            String eventName,
            String jsonData,
            @Nullable String terminalStatus) {
        String normChatId = chatId.trim();
        String normWalId = walId.trim();
        boolean terminal = TERMINAL_EVENTS.contains(eventName) || terminalStatus != null;
        String entryId = backend.appendEntry(normChatId, normWalId, eventName, jsonData, terminalStatus);
        backend.publishSignal(normChatId, normWalId, terminal ? "done" : "frame");
        return entryId;
    }

    public AutoCloseable subscribeCancelSignal(String chatId, String walId, Runnable onCancel) {
        return backend.subscribeSignal(chatId.trim(), walId.trim(), signal -> {
            if ("cancel".equals(signal)) {
                onCancel.run();
            }
        });
    }

    public boolean isCancelRequested(String chatId, String walId) {
        Map<String, String> meta = backend.getMeta(chatId.trim(), walId.trim());
        return "true".equalsIgnoreCase(meta.get("cancelRequested"));
    }

    public boolean requestCancel(TrustedAgentActor actor, String chatId, String runIdOrWalId) {
        Objects.requireNonNull(actor, "actor");
        if (chatId == null || chatId.isBlank() || runIdOrWalId == null || runIdOrWalId.isBlank()) {
            return false;
        }
        String normChatId = chatId.trim();
        String walId = resolveWalId(normChatId, runIdOrWalId.trim());
        if (walId == null) {
            return false;
        }
        Map<String, String> meta = backend.getMeta(normChatId, walId);
        if (meta.isEmpty() || !computeOwnerHash(actor).equals(meta.get("ownerHash"))) {
            return false;
        }
        String status = meta.getOrDefault("status", "");
        if (TERMINAL_STATUSES.contains(status)) {
            return false;
        }
        backend.markCancelRequested(normChatId, walId);
        backend.publishSignal(normChatId, walId, "cancel");
        return true;
    }

    public Optional<ActiveChatRunVO> findActiveRun(TrustedAgentActor actor, String chatId) {
        Objects.requireNonNull(actor, "actor");
        if (chatId == null || chatId.isBlank()) {
            return Optional.empty();
        }
        String normChatId = chatId.trim();
        String activeWalId = backend.getActiveWal(normChatId);
        if (activeWalId == null || activeWalId.isBlank()) {
            return Optional.empty();
        }
        Map<String, String> meta = backend.getMeta(normChatId, activeWalId);
        if (meta.isEmpty() || !computeOwnerHash(actor).equals(meta.get("ownerHash"))) {
            return Optional.empty();
        }
        String status = meta.getOrDefault("status", "");
        if (TERMINAL_STATUSES.contains(status)) {
            return Optional.empty();
        }
        String runId = meta.get("runId");
        String effectiveRunId = (runId != null && !runId.isBlank()) ? runId : activeWalId;
        String agentDisplayName = emptyToNull(meta.get("agentDisplayName"));
        String activeSkillKey = emptyToNull(meta.get("activeSkillKey"));
        Instant startedAt;
        try {
            String rawStarted = meta.get("startedAt");
            startedAt = (rawStarted == null || rawStarted.isBlank()) ? Instant.now() : Instant.parse(rawStarted);
        } catch (Exception ignored) {
            startedAt = Instant.now();
        }
        return Optional.of(new ActiveChatRunVO(
                effectiveRunId,
                meta.getOrDefault("clientMessageId", ""),
                meta.getOrDefault("agentKey", ""),
                agentDisplayName,
                emptyToNull(meta.get("userMessageId")),
                meta.getOrDefault("userMessageContent", ""),
                activeSkillKey,
                "RUNNING",
                startedAt));
    }

    /**
     * Checks whether an active or recently completed WAL exists for {@code (chatId, runIdOrWalId)}
     * and belongs to {@code actor}. Throws 404 if owned by another actor.
     */
    public boolean hasAccessibleWal(TrustedAgentActor actor, String chatId, String runIdOrWalId) {
        Objects.requireNonNull(actor, "actor");
        String normChatId = requireNonBlank(chatId, "chatId");
        String normTarget = requireNonBlank(runIdOrWalId, "runId");
        String walId = resolveWalId(normChatId, normTarget);
        if (walId == null) {
            return false;
        }
        Map<String, String> meta = backend.getMeta(normChatId, walId);
        if (meta.isEmpty()) {
            return false;
        }
        if (!computeOwnerHash(actor).equals(meta.get("ownerHash"))) {
            throw notFound(normTarget);
        }
        return true;
    }

    /**
     * Evicts a WAL entry from storage (used in tests to verify seamless post-TTL PostgreSQL fallback).
     */
    void evictWalForTest(String chatId, String runIdOrWalId) {
        String normChatId = chatId.trim();
        String walId = resolveWalId(normChatId, runIdOrWalId.trim());
        if (walId != null) {
            backend.evictWal(normChatId, walId, runIdOrWalId.trim());
        }
    }

    /**
     * Tails a live or recently completed WAL stream starting exclusively after {@code lastEventId}.
     *
     * @return {@code true} if the WAL existed in Redis/memory and was streamed (or client disconnected);
     *         {@code false} if the WAL was not found / already expired beyond TTL so caller may consult PG.
     */
    public boolean tailStream(
            TrustedAgentActor actor,
            String chatId,
            String runIdOrWalId,
            @Nullable String lastEventId,
            OutputStream outputStream,
            Duration maxWait) throws IOException {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(outputStream, "outputStream");
        String normChatId = requireNonBlank(chatId, "chatId");
        String normTarget = requireNonBlank(runIdOrWalId, "runId");
        StreamCursor cursor = parseCursor(lastEventId);

        String walId = resolveWalId(normChatId, normTarget);
        if (walId == null) {
            return false;
        }
        Map<String, String> meta = backend.getMeta(normChatId, walId);
        if (meta.isEmpty()) {
            return false;
        }
        if (!computeOwnerHash(actor).equals(meta.get("ownerHash"))) {
            throw notFound(normTarget);
        }
        if (lastEventId != null && !lastEventId.isBlank() && !cursor.isOrigin()) {
            metrics.recordSseResume(actor.tenantId(), "wal_hit");
        }

        ReentrantLock waitLock = new ReentrantLock();
        Condition wakeCondition = waitLock.newCondition();
        long deadlineNanos = System.nanoTime() + Math.max(Duration.ofSeconds(5).toNanos(), maxWait.toNanos());
        long heartbeatIntervalNanos = Duration.ofSeconds(Math.max(3, config.getHeartbeatIntervalSeconds())).toNanos();
        long nextHeartbeatNanos = System.nanoTime() + heartbeatIntervalNanos;

        try (AutoCloseable ignored = backend.subscribeSignal(normChatId, walId, sig -> {
            waitLock.lock();
            try {
                wakeCondition.signalAll();
            } finally {
                waitLock.unlock();
            }
        })) {
            while (System.nanoTime() < deadlineNanos) {
                List<WalStreamEntryVO> batch = backend.readAfter(normChatId, walId, cursor, XRANGE_BATCH_SIZE);
                if (!batch.isEmpty()) {
                    for (WalStreamEntryVO entry : batch) {
                        try {
                            writeSseEntry(outputStream, entry.id().format(), entry.event(), entry.data());
                        } catch (IOException clientDisconnected) {
                            log.debug("SSE consumer disconnected while tailing chatId={} walId={} at id={}",
                                    normChatId, walId, entry.id().format());
                            return true;
                        }
                        cursor = entry.id();
                        nextHeartbeatNanos = System.nanoTime() + heartbeatIntervalNanos;
                        if (TERMINAL_EVENTS.contains(entry.event())) {
                            return true;
                        }
                    }
                    if (batch.size() >= XRANGE_BATCH_SIZE) {
                        continue;
                    }
                }

                Map<String, String> latestMeta = backend.getMeta(normChatId, walId);
                String status = latestMeta.getOrDefault("status", "");
                if (TERMINAL_STATUSES.contains(status)) {
                    List<WalStreamEntryVO> tail = backend.readAfter(normChatId, walId, cursor, XRANGE_BATCH_SIZE);
                    for (WalStreamEntryVO entry : tail) {
                        try {
                            writeSseEntry(outputStream, entry.id().format(), entry.event(), entry.data());
                        } catch (IOException clientDisconnected) {
                            return true;
                        }
                        cursor = entry.id();
                    }
                    return true;
                }

                long nowNanos = System.nanoTime();
                if (nowNanos >= nextHeartbeatNanos) {
                    try {
                        outputStream.write(": heartbeat\n\n".getBytes(StandardCharsets.UTF_8));
                        outputStream.flush();
                    } catch (IOException clientDisconnected) {
                        log.debug("SSE consumer disconnected on heartbeat chatId={} walId={}", normChatId, walId);
                        return true;
                    }
                    nextHeartbeatNanos = System.nanoTime() + heartbeatIntervalNanos;
                }

                long waitNanos = Math.min(
                        Duration.ofMillis(1_500).toNanos(),
                        Math.min(deadlineNanos - nowNanos, Math.max(10_000_000L, nextHeartbeatNanos - nowNanos)));
                if (waitNanos <= 0L) {
                    break;
                }
                waitLock.lock();
                try {
                    wakeCondition.awaitNanos(waitNanos);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return true;
                } finally {
                    waitLock.unlock();
                }
            }
            return true;
        } catch (IOException ioEx) {
            throw ioEx;
        } catch (Exception closeEx) {
            log.debug("Closing WAL signal subscription failed: {}", closeEx.getMessage());
            return true;
        }
    }

    public static void writeSseEntry(OutputStream out, String entryId, String eventName, String jsonData)
            throws IOException {
        StringBuilder frame = new StringBuilder(jsonData.length() + 64);
        if (entryId != null && !entryId.isBlank()) {
            frame.append("id: ").append(entryId).append('\n');
        }
        frame.append("event: ").append(eventName).append('\n');
        frame.append("data: ").append(jsonData).append("\n\n");
        out.write(frame.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    @Nullable
    private String resolveWalId(String chatId, String runIdOrWalId) {
        if (runIdOrWalId.startsWith("wal-")) {
            Map<String, String> direct = backend.getMeta(chatId, runIdOrWalId);
            if (!direct.isEmpty()) {
                return runIdOrWalId;
            }
        }
        String mapped = backend.resolveWalByRunId(chatId, runIdOrWalId);
        if (mapped != null && !mapped.isBlank()) {
            return mapped;
        }
        Map<String, String> fallback = backend.getMeta(chatId, runIdOrWalId);
        return fallback.isEmpty() ? null : runIdOrWalId;
    }

    static StreamCursor parseCursor(@Nullable String rawLastEventId) {
        if (rawLastEventId == null || rawLastEventId.isBlank()) {
            return StreamCursor.ORIGIN;
        }
        String trimmed = rawLastEventId.trim();
        if ("0".equals(trimmed) || "0-0".equals(trimmed)) {
            return StreamCursor.ORIGIN;
        }
        Matcher matcher = STREAM_ID_PATTERN.matcher(trimmed);
        if (!matcher.matches()) {
            throw new AgentLedgerException(
                    AgentErrorCodeEnum.TIANJI_INVALID_COMMAND,
                    "Invalid Last-Event-ID format: expected <millis>-<seq>");
        }
        try {
            long ms = Long.parseLong(matcher.group(1));
            long seq = matcher.group(2) == null ? 0L : Long.parseLong(matcher.group(2));
            return new StreamCursor(ms, seq);
        } catch (NumberFormatException ex) {
            throw new AgentLedgerException(
                    AgentErrorCodeEnum.TIANJI_INVALID_COMMAND,
                    "Invalid Last-Event-ID numeric value");
        }
    }

    static String computeOwnerHash(TrustedAgentActor actor) {
        try {
            String raw = actor.tenantId() + "|" + actor.issuerFingerprint() + "|"
                    + actor.subjectType().name() + "|" + actor.subjectId();
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static ParsedDedup parseDedupValue(String raw) {
        int sep = raw.indexOf('|');
        if (sep <= 0 || sep >= raw.length() - 1) {
            return new ParsedDedup("", raw);
        }
        return new ParsedDedup(raw.substring(0, sep), raw.substring(sep + 1));
    }

    private static String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value.trim();
    }

    @Nullable
    private static String emptyToNull(@Nullable String val) {
        return (val == null || val.isBlank()) ? null : val;
    }

    private static String truncate(@Nullable String val, int max) {
        if (val == null) {
            return "";
        }
        return val.length() <= max ? val : val.substring(0, max);
    }

    private static AgentLedgerException notFound(String id) {
        return new AgentLedgerException(AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND, "Agent stream not found: " + id);
    }

    private static RedissonClient createDedicatedRedisson(
            TianjiIntegratedRuntimeProperties.StreamWalProperties redis) {
        Config cfg = new Config();
        String scheme = redis.isSsl() ? "rediss://" : "redis://";
        String address = scheme + redis.getHost().trim() + ":" + redis.getPort();
        TrustManagerFactory tmf = redis.isSsl() ? loadTrustManagerFactory(redis.getTrustCertPath()) : null;

        if (redis.isCluster()) {
            ClusterServersConfig cluster = cfg.useClusterServers()
                    .addNodeAddress(address)
                    .setScanInterval(5000)
                    .setMasterConnectionPoolSize(Math.max(2, redis.getPoolSize()))
                    .setMasterConnectionMinimumIdleSize(Math.max(1, redis.getMinIdleSize()))
                    .setSlaveConnectionPoolSize(Math.max(2, redis.getPoolSize()))
                    .setSlaveConnectionMinimumIdleSize(Math.max(1, redis.getMinIdleSize()))
                    .setConnectTimeout(5000)
                    .setTimeout(3000);
            if (redis.getUsername() != null && !redis.getUsername().isBlank()) {
                cluster.setUsername(redis.getUsername().trim());
            }
            if (redis.getPassword() != null && !redis.getPassword().isBlank()) {
                cluster.setPassword(redis.getPassword());
            }
            if (tmf != null) {
                cfg.setSslTrustManagerFactory(tmf);
            }
        } else {
            SingleServerConfig single = cfg.useSingleServer()
                    .setAddress(address)
                    .setConnectionPoolSize(Math.max(2, redis.getPoolSize()))
                    .setConnectionMinimumIdleSize(Math.max(1, redis.getMinIdleSize()))
                    .setConnectTimeout(5000)
                    .setTimeout(3000);
            if (redis.getUsername() != null && !redis.getUsername().isBlank()) {
                single.setUsername(redis.getUsername().trim());
            }
            if (redis.getPassword() != null && !redis.getPassword().isBlank()) {
                single.setPassword(redis.getPassword());
            }
            if (tmf != null) {
                cfg.setSslTrustManagerFactory(tmf);
            }
        }
        return Redisson.create(cfg);
    }

    @Nullable
    private static TrustManagerFactory loadTrustManagerFactory(@Nullable String certPath) {
        if (certPath == null || certPath.isBlank()) {
            return null;
        }
        Path path = Path.of(certPath.trim());
        if (!Files.isReadable(path)) {
            return null;
        }
        try (InputStream is = Files.newInputStream(path)) {
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            int idx = 0;
            for (Certificate cert : CertificateFactory.getInstance("X.509").generateCertificates(is)) {
                ks.setCertificateEntry("ca-" + (idx++), cert);
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            return tmf;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to load Redis CA certificate from " + path, ex);
        }
    }

    public record AcquireOutcomeVO(String walId, boolean attachedExisting) {
    }

    private record ParsedDedup(String ownerHash, String walId) {
    }

    public record StreamCursor(long millis, long sequence) implements Comparable<StreamCursor> {
        public static final StreamCursor ORIGIN = new StreamCursor(0L, 0L);

        boolean isOrigin() {
            return millis == 0L && sequence == 0L;
        }

        String format() {
            return millis + "-" + sequence;
        }

        @Override
        public int compareTo(StreamCursor other) {
            int cmp = Long.compare(this.millis, other.millis);
            return cmp != 0 ? cmp : Long.compare(this.sequence, other.sequence);
        }
    }

    public record WalStreamEntryVO(StreamCursor id, String event, String data) {
    }

    public interface WalBackend {
        @Nullable
        String putDedupIfAbsent(String chatId, String clientMessageId, String value);

        void forcePutDedup(String chatId, String clientMessageId, String value);

        void saveMeta(String chatId, String walId, Map<String, String> meta);

        Map<String, String> getMeta(String chatId, String walId);

        void setActiveWal(String chatId, String walId);

        @Nullable
        String getActiveWal(String chatId);

        void bindRunId(String chatId, String walId, String runId, String agentKey, String agentDisplayName);

        @Nullable
        String resolveWalByRunId(String chatId, String runId);

        String appendEntry(String chatId, String walId, String event, String data, @Nullable String terminalStatus);

        List<WalStreamEntryVO> readAfter(String chatId, String walId, StreamCursor afterExclusive, int limit);

        void markCancelRequested(String chatId, String walId);

        void publishSignal(String chatId, String walId, String signal);

        AutoCloseable subscribeSignal(String chatId, String walId, Consumer<String> listener);

        void abortWal(String chatId, String clientMessageId, String walId);

        void evictWal(String chatId, String walId, String runId);
    }

    /**
     * Redis Cluster-compatible implementation using {@code {<chatId>}} hash tags, {@link RStream}, and {@link RTopic}.
     */
    public static final class RedissonWalBackend implements WalBackend {
        private final RedissonClient redisson;
        private final Duration ttl;
        private final int maxEntries;

        RedissonWalBackend(RedissonClient redisson, Duration ttl, int maxEntries) {
            this.redisson = redisson;
            this.ttl = ttl;
            this.maxEntries = Math.max(128, maxEntries);
        }

        private static String slotPrefix(String chatId) {
            return "stellar:tianji:chat:{" + chatId + "}:";
        }

        private static String dedupKey(String chatId, String clientMessageId) {
            return slotPrefix(chatId) + "dedup:" + clientMessageId;
        }

        private static String activeKey(String chatId) {
            return slotPrefix(chatId) + "active";
        }

        private static String runRefKey(String chatId, String runId) {
            return slotPrefix(chatId) + "run:" + runId;
        }

        private static String metaKey(String chatId, String walId) {
            return slotPrefix(chatId) + "wal:" + walId + ":meta";
        }

        private static String streamKey(String chatId, String walId) {
            return slotPrefix(chatId) + "wal:" + walId + ":stream";
        }

        private static String wakeupKey(String chatId, String walId) {
            return slotPrefix(chatId) + "wal:" + walId + ":wakeup";
        }

        @Override
        public String putDedupIfAbsent(String chatId, String clientMessageId, String value) {
            RBucket<String> bucket = redisson.getBucket(dedupKey(chatId, clientMessageId), StringCodec.INSTANCE);
            boolean acquired = bucket.setIfAbsent(value, ttl);
            return acquired ? null : bucket.get();
        }

        @Override
        public void forcePutDedup(String chatId, String clientMessageId, String value) {
            RBucket<String> bucket = redisson.getBucket(dedupKey(chatId, clientMessageId), StringCodec.INSTANCE);
            bucket.set(value, ttl);
        }

        @Override
        public void saveMeta(String chatId, String walId, Map<String, String> meta) {
            RMap<String, String> map = redisson.getMap(metaKey(chatId, walId), StringCodec.INSTANCE);
            map.putAll(meta);
            map.expire(ttl);
        }

        @Override
        public Map<String, String> getMeta(String chatId, String walId) {
            RMap<String, String> map = redisson.getMap(metaKey(chatId, walId), StringCodec.INSTANCE);
            return map.readAllMap();
        }

        @Override
        public void setActiveWal(String chatId, String walId) {
            RBucket<String> bucket = redisson.getBucket(activeKey(chatId), StringCodec.INSTANCE);
            bucket.set(walId, ttl);
        }

        @Override
        public String getActiveWal(String chatId) {
            RBucket<String> bucket = redisson.getBucket(activeKey(chatId), StringCodec.INSTANCE);
            return bucket.get();
        }

        @Override
        public void bindRunId(String chatId, String walId, String runId, String agentKey, String agentDisplayName) {
            RBucket<String> runRef = redisson.getBucket(runRefKey(chatId, runId), StringCodec.INSTANCE);
            runRef.set(walId, ttl);
            RMap<String, String> map = redisson.getMap(metaKey(chatId, walId), StringCodec.INSTANCE);
            Map<String, String> updates = new LinkedHashMap<>();
            updates.put("runId", runId);
            if (!agentKey.isEmpty()) {
                updates.put("agentKey", agentKey);
            }
            if (!agentDisplayName.isEmpty()) {
                updates.put("agentDisplayName", agentDisplayName);
            }
            map.putAll(updates);
            map.expire(ttl);
        }

        @Override
        public String resolveWalByRunId(String chatId, String runId) {
            RBucket<String> runRef = redisson.getBucket(runRefKey(chatId, runId), StringCodec.INSTANCE);
            return runRef.get();
        }

        @Override
        public String appendEntry(
                String chatId,
                String walId,
                String event,
                String data,
                @Nullable String terminalStatus) {
            RStream<String, String> stream = redisson.getStream(streamKey(chatId, walId), StringCodec.INSTANCE);
            StreamMessageId msgId = stream.add(
                    StreamAddArgs.entries("event", event, "data", data)
                            .trimNonStrict()
                            .maxLen(maxEntries)
                            .noLimit());
            if (msgId.getId1() == 0L || terminalStatus != null || TERMINAL_EVENTS.contains(event)) {
                stream.expire(ttl);
            }
            if (terminalStatus != null) {
                RMap<String, String> map = redisson.getMap(metaKey(chatId, walId), StringCodec.INSTANCE);
                map.put("status", terminalStatus);
                map.expire(ttl);
                RBucket<String> active = redisson.getBucket(activeKey(chatId), StringCodec.INSTANCE);
                if (walId.equals(active.get())) {
                    active.delete();
                }
            }
            return msgId.getId0() + "-" + msgId.getId1();
        }

        @Override
        public List<WalStreamEntryVO> readAfter(String chatId, String walId, StreamCursor afterExclusive, int limit) {
            RStream<String, String> stream = redisson.getStream(streamKey(chatId, walId), StringCodec.INSTANCE);
            StreamMessageId start = new StreamMessageId(afterExclusive.millis(), afterExclusive.sequence());
            Map<StreamMessageId, Map<String, String>> raw = stream.range(
                    StreamRangeArgs.startIdExclusive(start)
                            .endId(StreamMessageId.MAX)
                            .count(Math.max(1, limit)));
            if (raw == null || raw.isEmpty()) {
                return List.of();
            }
            List<WalStreamEntryVO> list = new ArrayList<>(raw.size());
            for (Map.Entry<StreamMessageId, Map<String, String>> e : raw.entrySet()) {
                StreamMessageId id = e.getKey();
                Map<String, String> fields = e.getValue();
                if (fields == null) {
                    continue;
                }
                String event = fields.get("event");
                String data = fields.get("data");
                if (event != null && data != null) {
                    list.add(new WalStreamEntryVO(new StreamCursor(id.getId0(), id.getId1()), event, data));
                }
            }
            return list;
        }

        @Override
        public void markCancelRequested(String chatId, String walId) {
            RMap<String, String> map = redisson.getMap(metaKey(chatId, walId), StringCodec.INSTANCE);
            map.put("cancelRequested", "true");
            map.expire(ttl);
        }

        @Override
        public void publishSignal(String chatId, String walId, String signal) {
            RTopic topic = redisson.getTopic(wakeupKey(chatId, walId), StringCodec.INSTANCE);
            topic.publish(signal);
        }

        @Override
        public AutoCloseable subscribeSignal(String chatId, String walId, Consumer<String> listener) {
            RTopic topic = redisson.getTopic(wakeupKey(chatId, walId), StringCodec.INSTANCE);
            int listenerId = topic.addListener(String.class, (channel, msg) -> {
                if (msg != null) {
                    listener.accept(msg);
                }
            });
            return () -> topic.removeListener(listenerId);
        }

        @Override
        public void abortWal(String chatId, String clientMessageId, String walId) {
            redisson.getBucket(dedupKey(chatId, clientMessageId), StringCodec.INSTANCE).delete();
            redisson.getMap(metaKey(chatId, walId), StringCodec.INSTANCE).delete();
            redisson.getStream(streamKey(chatId, walId), StringCodec.INSTANCE).delete();
            RBucket<String> active = redisson.getBucket(activeKey(chatId), StringCodec.INSTANCE);
            if (walId.equals(active.get())) {
                active.delete();
            }
        }

        @Override
        public void evictWal(String chatId, String walId, String runId) {
            redisson.getMap(metaKey(chatId, walId), StringCodec.INSTANCE).delete();
            redisson.getStream(streamKey(chatId, walId), StringCodec.INSTANCE).delete();
            redisson.getBucket(runRefKey(chatId, runId), StringCodec.INSTANCE).delete();
            RBucket<String> active = redisson.getBucket(activeKey(chatId), StringCodec.INSTANCE);
            if (walId.equals(active.get())) {
                active.delete();
            }
        }
    }

    /**
     * Isomorphic in-memory WAL backend preserving exact Redis Stream {@code <millis>-<seq>} ID monotonicity,
     * exclusive range reads, bounded {@code MAXLEN}, and TTL expiry for deterministic local tests.
     */
    public static final class InMemoryWalBackend implements WalBackend {
        private final Duration ttl;
        private final int maxEntries;
        private final ConcurrentHashMap<String, ExpiringValue<String>> dedups = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, ExpiringValue<String>> activeWals = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, ExpiringValue<String>> runRefs = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, InMemoryWalBucket> buckets = new ConcurrentHashMap<>();

        InMemoryWalBackend(Duration ttl, int maxEntries) {
            this.ttl = ttl;
            this.maxEntries = Math.max(128, maxEntries);
        }

        @Override
        public String putDedupIfAbsent(String chatId, String clientMessageId, String value) {
            String key = chatId + "|" + clientMessageId;
            Instant now = Instant.now();
            ExpiringValue<String> fresh = new ExpiringValue<>(value, now.plus(ttl));
            var existingRef = new java.util.concurrent.atomic.AtomicReference<String>();
            dedups.compute(key, (k, prev) -> {
                if (prev == null || prev.isExpired(now)) {
                    return fresh;
                }
                existingRef.set(prev.value());
                return prev;
            });
            return existingRef.get();
        }

        @Override
        public void forcePutDedup(String chatId, String clientMessageId, String value) {
            dedups.put(chatId + "|" + clientMessageId, new ExpiringValue<>(value, Instant.now().plus(ttl)));
        }

        @Override
        public void saveMeta(String chatId, String walId, Map<String, String> meta) {
            InMemoryWalBucket bucket = buckets.computeIfAbsent(chatId + "|" + walId, k -> new InMemoryWalBucket(maxEntries));
            bucket.putMeta(meta, Instant.now().plus(ttl));
        }

        @Override
        public Map<String, String> getMeta(String chatId, String walId) {
            InMemoryWalBucket bucket = buckets.get(chatId + "|" + walId);
            if (bucket == null || bucket.isExpired(Instant.now())) {
                return Map.of();
            }
            return bucket.snapshotMeta();
        }

        @Override
        public void setActiveWal(String chatId, String walId) {
            activeWals.put(chatId, new ExpiringValue<>(walId, Instant.now().plus(ttl)));
        }

        @Override
        public String getActiveWal(String chatId) {
            ExpiringValue<String> val = activeWals.get(chatId);
            return (val == null || val.isExpired(Instant.now())) ? null : val.value();
        }

        @Override
        public void bindRunId(String chatId, String walId, String runId, String agentKey, String agentDisplayName) {
            Instant exp = Instant.now().plus(ttl);
            runRefs.put(chatId + "|" + runId, new ExpiringValue<>(walId, exp));
            InMemoryWalBucket bucket = buckets.get(chatId + "|" + walId);
            if (bucket != null) {
                Map<String, String> updates = new LinkedHashMap<>();
                updates.put("runId", runId);
                if (!agentKey.isEmpty()) {
                    updates.put("agentKey", agentKey);
                }
                if (!agentDisplayName.isEmpty()) {
                    updates.put("agentDisplayName", agentDisplayName);
                }
                bucket.putMeta(updates, exp);
            }
        }

        @Override
        public String resolveWalByRunId(String chatId, String runId) {
            ExpiringValue<String> val = runRefs.get(chatId + "|" + runId);
            return (val == null || val.isExpired(Instant.now())) ? null : val.value();
        }

        @Override
        public String appendEntry(
                String chatId,
                String walId,
                String event,
                String data,
                @Nullable String terminalStatus) {
            InMemoryWalBucket bucket = buckets.computeIfAbsent(chatId + "|" + walId, k -> new InMemoryWalBucket(maxEntries));
            Instant exp = Instant.now().plus(ttl);
            String id = bucket.append(event, data, terminalStatus, exp);
            if (terminalStatus != null) {
                activeWals.computeIfPresent(chatId, (k, prev) -> walId.equals(prev.value()) ? null : prev);
            }
            return id;
        }

        @Override
        public List<WalStreamEntryVO> readAfter(String chatId, String walId, StreamCursor afterExclusive, int limit) {
            InMemoryWalBucket bucket = buckets.get(chatId + "|" + walId);
            if (bucket == null || bucket.isExpired(Instant.now())) {
                return List.of();
            }
            return bucket.readAfter(afterExclusive, limit);
        }

        @Override
        public void markCancelRequested(String chatId, String walId) {
            InMemoryWalBucket bucket = buckets.get(chatId + "|" + walId);
            if (bucket != null) {
                bucket.putMeta(Map.of("cancelRequested", "true"), Instant.now().plus(ttl));
            }
        }

        @Override
        public void publishSignal(String chatId, String walId, String signal) {
            InMemoryWalBucket bucket = buckets.get(chatId + "|" + walId);
            if (bucket != null) {
                bucket.notifyListeners(signal);
            }
        }

        @Override
        public AutoCloseable subscribeSignal(String chatId, String walId, Consumer<String> listener) {
            InMemoryWalBucket bucket = buckets.computeIfAbsent(chatId + "|" + walId, k -> new InMemoryWalBucket(maxEntries));
            bucket.listeners.add(listener);
            return () -> bucket.listeners.remove(listener);
        }

        @Override
        public void abortWal(String chatId, String clientMessageId, String walId) {
            dedups.remove(chatId + "|" + clientMessageId);
            buckets.remove(chatId + "|" + walId);
            activeWals.computeIfPresent(chatId, (k, prev) -> walId.equals(prev.value()) ? null : prev);
        }

        @Override
        public void evictWal(String chatId, String walId, String runId) {
            buckets.remove(chatId + "|" + walId);
            runRefs.remove(chatId + "|" + runId);
            activeWals.computeIfPresent(chatId, (k, prev) -> walId.equals(prev.value()) ? null : prev);
        }

        private record ExpiringValue<T>(T value, Instant expiresAt) {
            boolean isExpired(Instant now) {
                return now.isAfter(expiresAt);
            }
        }

        private static final class InMemoryWalBucket {
            private final int maxEntries;
            private final Map<String, String> meta = new LinkedHashMap<>();
            private final List<WalStreamEntryVO> entries = new ArrayList<>();
            private final CopyOnWriteArrayList<Consumer<String>> listeners = new CopyOnWriteArrayList<>();
            private long lastMillis = 0L;
            private long lastSeq = 0L;
            private volatile Instant expiresAt = Instant.now().plus(Duration.ofMinutes(15));

            InMemoryWalBucket(int maxEntries) {
                this.maxEntries = maxEntries;
            }

            boolean isExpired(Instant now) {
                return now.isAfter(expiresAt);
            }

            synchronized void putMeta(Map<String, String> updates, Instant nextExpiry) {
                meta.putAll(updates);
                expiresAt = nextExpiry;
            }

            synchronized Map<String, String> snapshotMeta() {
                return Map.copyOf(meta);
            }

            synchronized String append(String event, String data, @Nullable String terminalStatus, Instant nextExpiry) {
                long nowMs = Math.max(System.currentTimeMillis(), lastMillis);
                long seq = (nowMs == lastMillis) ? (lastSeq + 1L) : 0L;
                lastMillis = nowMs;
                lastSeq = seq;
                StreamCursor cursor = new StreamCursor(nowMs, seq);
                entries.add(new WalStreamEntryVO(cursor, event, data));
                if (entries.size() > maxEntries) {
                    entries.removeFirst();
                }
                if (terminalStatus != null) {
                    meta.put("status", terminalStatus);
                }
                expiresAt = nextExpiry;
                return cursor.format();
            }

            synchronized List<WalStreamEntryVO> readAfter(StreamCursor afterExclusive, int limit) {
                List<WalStreamEntryVO> out = new ArrayList<>();
                for (WalStreamEntryVO entry : entries) {
                    if (entry.id().compareTo(afterExclusive) > 0) {
                        out.add(entry);
                        if (out.size() >= limit) {
                            break;
                        }
                    }
                }
                return out;
            }

            void notifyListeners(String signal) {
                for (Consumer<String> listener : listeners) {
                    try {
                        listener.accept(signal);
                    } catch (Exception ignored) {
                        // Listener error must never break producer
                    }
                }
            }
        }
    }
}
