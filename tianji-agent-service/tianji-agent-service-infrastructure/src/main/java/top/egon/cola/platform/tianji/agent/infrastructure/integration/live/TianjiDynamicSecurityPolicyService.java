package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.infrastructure.integration.live.TianjiIntegratedRuntimeProperties.SecurityGuardProperties;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves live per-tenant Agent security &amp; intent-guard policies from the shared Redis Cluster
 * control plane written by Tianxuan, merged over static {@link SecurityGuardProperties} defaults,
 * with a short local TTL cache (5s) and automatic fail-safe fallback when Redis is unavailable.
 */
@Slf4j
public class TianjiDynamicSecurityPolicyService {

    public static final String POLICY_KEY_PREFIX = "stellar:{agent-sec}:policy:v1:tenant:";
    private static final long DEFAULT_CACHE_TTL_NANOS = Duration.ofSeconds(5).toNanos();

    private final SecurityGuardProperties defaults;
    private final ObjectMapper objectMapper;
    @Nullable
    private final RedissonClient redissonClient;
    private final long cacheTtlNanos;
    private final ConcurrentHashMap<Long, CachedPolicy> cache = new ConcurrentHashMap<>();

    public TianjiDynamicSecurityPolicyService(
            @Nullable SecurityGuardProperties defaults,
            @Nullable ObjectMapper objectMapper,
            @Nullable RedissonClient redissonClient) {
        this(defaults, objectMapper, redissonClient, DEFAULT_CACHE_TTL_NANOS);
    }

    public TianjiDynamicSecurityPolicyService(
            @Nullable SecurityGuardProperties defaults,
            @Nullable ObjectMapper objectMapper,
            @Nullable RedissonClient redissonClient,
            long cacheTtlNanos) {
        this.defaults = defaults != null ? defaults : new SecurityGuardProperties();
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.redissonClient = redissonClient;
        this.cacheTtlNanos = Math.max(0L, cacheTtlNanos);
    }

    public EffectiveSecurityPolicy staticDefaults() {
        return EffectiveSecurityPolicy.fromStatic(defaults);
    }

    public EffectiveSecurityPolicy resolveForTenant(long tenantId) {
        EffectiveSecurityPolicy baseline = staticDefaults();
        if (redissonClient == null || tenantId <= 0) {
            return baseline;
        }
        long now = System.nanoTime();
        CachedPolicy cached = cache.get(tenantId);
        if (cached != null && (now - cached.loadedAtNanos) < cacheTtlNanos) {
            return cached.policy;
        }
        EffectiveSecurityPolicy resolved = fetchAndMerge(tenantId, baseline);
        cache.put(tenantId, new CachedPolicy(resolved, now));
        return resolved;
    }

    public void evictTenant(long tenantId) {
        cache.remove(tenantId);
    }

    private EffectiveSecurityPolicy fetchAndMerge(long tenantId, EffectiveSecurityPolicy baseline) {
        try {
            RBucket<String> bucket = redissonClient.getBucket(POLICY_KEY_PREFIX + tenantId, StringCodec.INSTANCE);
            String raw = bucket.get();
            if (raw == null || raw.isBlank()) {
                return baseline;
            }
            PolicyOverrideDto override = objectMapper.readValue(raw, PolicyOverrideDto.class);
            return baseline.merge(override);
        } catch (Exception ex) {
            log.warn("Failed to load dynamic Agent security policy for tenant={} (using static defaults): {}",
                    tenantId, ex.getMessage());
            return baseline;
        }
    }

    private record CachedPolicy(EffectiveSecurityPolicy policy, long loadedAtNanos) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PolicyOverrideDto(
            @Nullable Boolean enabled,
            @Nullable Boolean inputInjectionGuardEnabled,
            @Nullable Boolean blockOnHighRiskInjection,
            @Nullable Boolean semanticIntentGuardEnabled,
            @Nullable String semanticMode,
            @Nullable Boolean semanticBlockOnHighRisk,
            @Nullable Boolean semanticDowngradeMediumToReadOnly,
            @Nullable Boolean intentToolPruningEnabled,
            @Nullable Integer semanticTimeoutMs,
            @Nullable Boolean indirectInjectionGuardEnabled,
            @Nullable Boolean blockIndirectInjectionOutput,
            @Nullable Boolean toolArgumentGuardEnabled,
            @Nullable Boolean blockSecretExfiltrationInTools,
            @Nullable Boolean outputSecretRedactionEnabled,
            @Nullable Boolean outputPiiRedactionEnabled,
            @Nullable Boolean killSwitchEnabled,
            @Nullable List<String> killSwitchAgents,
            @Nullable List<String> blockedTools,
            @Nullable List<String> customBlockedPatterns,
            @Nullable Integer toolMaxRepeatedCalls,
            @Nullable Integer toolMaxConsecutiveFailures,
            @Nullable Long policyVersion,
            @Nullable String updatedBy,
            @Nullable String updatedAt) {
    }

    public record EffectiveSecurityPolicy(
            boolean enabled,
            boolean inputInjectionGuardEnabled,
            boolean blockOnHighRiskInjection,
            boolean semanticIntentGuardEnabled,
            String semanticMode,
            boolean semanticBlockOnHighRisk,
            boolean semanticDowngradeMediumToReadOnly,
            boolean intentToolPruningEnabled,
            int semanticTimeoutMs,
            boolean indirectInjectionGuardEnabled,
            boolean blockIndirectInjectionOutput,
            boolean toolArgumentGuardEnabled,
            boolean blockSecretExfiltrationInTools,
            boolean outputSecretRedactionEnabled,
            boolean outputPiiRedactionEnabled,
            boolean killSwitchEnabled,
            Set<String> killSwitchAgents,
            Set<String> blockedTools,
            List<String> customBlockedPatterns,
            int toolMaxRepeatedCalls,
            int toolMaxConsecutiveFailures,
            long policyVersion,
            @Nullable String updatedBy,
            @Nullable Instant updatedAt) {

        public static EffectiveSecurityPolicy fromStatic(@Nullable SecurityGuardProperties p) {
            SecurityGuardProperties cfg = p != null ? p : new SecurityGuardProperties();
            return new EffectiveSecurityPolicy(
                    cfg.isEnabled(),
                    cfg.isInputInjectionGuardEnabled(),
                    cfg.isBlockOnHighRiskInjection(),
                    cfg.isSemanticIntentGuardEnabled(),
                    normalizeSemanticMode(cfg.getSemanticMode()),
                    cfg.isSemanticBlockOnHighRisk(),
                    cfg.isSemanticDowngradeMediumToReadOnly(),
                    cfg.isIntentToolPruningEnabled(),
                    clamp(cfg.getSemanticTimeoutMs(), 500, 15_000),
                    cfg.isIndirectInjectionGuardEnabled(),
                    cfg.isBlockIndirectInjectionOutput(),
                    cfg.isToolArgumentGuardEnabled(),
                    cfg.isBlockSecretExfiltrationInTools(),
                    cfg.isOutputSecretRedactionEnabled(),
                    cfg.isOutputPiiRedactionEnabled(),
                    cfg.isKillSwitchEnabled(),
                    cleanSet(cfg.getKillSwitchAgents()),
                    cleanSet(cfg.getBlockedTools()),
                    cleanList(cfg.getCustomBlockedPatterns()),
                    clamp(cfg.getToolMaxRepeatedCalls(), 2, 50),
                    clamp(cfg.getToolMaxConsecutiveFailures(), 2, 50),
                    0L,
                    null,
                    null);
        }

        public EffectiveSecurityPolicy merge(@Nullable PolicyOverrideDto o) {
            if (o == null) {
                return this;
            }
            Instant parsedUpdatedAt = null;
            if (o.updatedAt() != null && !o.updatedAt().isBlank()) {
                try {
                    parsedUpdatedAt = Instant.parse(o.updatedAt().trim());
                } catch (Exception ignored) {
                    parsedUpdatedAt = null;
                }
            }
            return new EffectiveSecurityPolicy(
                    o.enabled() != null ? o.enabled() : this.enabled,
                    o.inputInjectionGuardEnabled() != null ? o.inputInjectionGuardEnabled() : this.inputInjectionGuardEnabled,
                    o.blockOnHighRiskInjection() != null ? o.blockOnHighRiskInjection() : this.blockOnHighRiskInjection,
                    o.semanticIntentGuardEnabled() != null ? o.semanticIntentGuardEnabled() : this.semanticIntentGuardEnabled,
                    o.semanticMode() != null ? normalizeSemanticMode(o.semanticMode()) : this.semanticMode,
                    o.semanticBlockOnHighRisk() != null ? o.semanticBlockOnHighRisk() : this.semanticBlockOnHighRisk,
                    o.semanticDowngradeMediumToReadOnly() != null
                            ? o.semanticDowngradeMediumToReadOnly() : this.semanticDowngradeMediumToReadOnly,
                    o.intentToolPruningEnabled() != null ? o.intentToolPruningEnabled() : this.intentToolPruningEnabled,
                    o.semanticTimeoutMs() != null ? clamp(o.semanticTimeoutMs(), 500, 15_000) : this.semanticTimeoutMs,
                    o.indirectInjectionGuardEnabled() != null
                            ? o.indirectInjectionGuardEnabled() : this.indirectInjectionGuardEnabled,
                    o.blockIndirectInjectionOutput() != null
                            ? o.blockIndirectInjectionOutput() : this.blockIndirectInjectionOutput,
                    o.toolArgumentGuardEnabled() != null ? o.toolArgumentGuardEnabled() : this.toolArgumentGuardEnabled,
                    o.blockSecretExfiltrationInTools() != null
                            ? o.blockSecretExfiltrationInTools() : this.blockSecretExfiltrationInTools,
                    o.outputSecretRedactionEnabled() != null
                            ? o.outputSecretRedactionEnabled() : this.outputSecretRedactionEnabled,
                    o.outputPiiRedactionEnabled() != null ? o.outputPiiRedactionEnabled() : this.outputPiiRedactionEnabled,
                    o.killSwitchEnabled() != null ? o.killSwitchEnabled() : this.killSwitchEnabled,
                    o.killSwitchAgents() != null ? cleanSet(o.killSwitchAgents()) : this.killSwitchAgents,
                    o.blockedTools() != null ? cleanSet(o.blockedTools()) : this.blockedTools,
                    o.customBlockedPatterns() != null ? cleanList(o.customBlockedPatterns()) : this.customBlockedPatterns,
                    o.toolMaxRepeatedCalls() != null ? clamp(o.toolMaxRepeatedCalls(), 2, 50) : this.toolMaxRepeatedCalls,
                    o.toolMaxConsecutiveFailures() != null
                            ? clamp(o.toolMaxConsecutiveFailures(), 2, 50) : this.toolMaxConsecutiveFailures,
                    o.policyVersion() != null ? Math.max(0L, o.policyVersion()) : this.policyVersion,
                    o.updatedBy() != null ? o.updatedBy() : this.updatedBy,
                    parsedUpdatedAt != null ? parsedUpdatedAt : this.updatedAt);
        }

        public boolean isKillSwitchActiveFor(@Nullable String agentKey) {
            if (killSwitchEnabled) {
                return true;
            }
            if (agentKey == null || agentKey.isBlank() || killSwitchAgents.isEmpty()) {
                return false;
            }
            return killSwitchAgents.contains(agentKey.trim()) || killSwitchAgents.contains("*");
        }

        private static String normalizeSemanticMode(@Nullable String raw) {
            if (raw == null || raw.isBlank()) {
                return "ADAPTIVE";
            }
            String upper = raw.trim().toUpperCase(Locale.ROOT);
            return switch (upper) {
                case "OFF", "ADAPTIVE", "ALWAYS" -> upper;
                default -> "ADAPTIVE";
            };
        }

        private static Set<String> cleanSet(@Nullable List<String> items) {
            if (items == null || items.isEmpty()) {
                return Set.of();
            }
            LinkedHashSet<String> result = new LinkedHashSet<>();
            for (String item : items) {
                if (item != null && !item.isBlank()) {
                    result.add(item.trim());
                }
            }
            return Collections.unmodifiableSet(result);
        }

        private static List<String> cleanList(@Nullable List<String> items) {
            if (items == null || items.isEmpty()) {
                return List.of();
            }
            return items.stream()
                    .filter(Objects::nonNull)
                    .map(String::trim)
                    .filter(s -> !s.isEmpty() && s.length() <= 256)
                    .distinct()
                    .limit(64)
                    .toList();
        }

        private static int clamp(int value, int min, int max) {
            return Math.max(min, Math.min(max, value));
        }
    }
}
