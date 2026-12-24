package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.lang.Nullable;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Micrometer metrics and OpenTelemetry span recorder for Tianji context engineering, compaction,
 * memory recall/extraction, and audited content reads (§5.4).
 * Never attaches {@code userId} or high-cardinality user identifiers to metric tags.
 */
public class TianjiContextObservabilityMetrics {

    @Nullable
    private final MeterRegistry meterRegistry;
    @Nullable
    private final Tracer tracer;

    public TianjiContextObservabilityMetrics(
            @Nullable MeterRegistry meterRegistry,
            @Nullable Tracer tracer) {
        this.meterRegistry = meterRegistry;
        this.tracer = tracer;
    }

    public static TianjiContextObservabilityMetrics noop() {
        return new TianjiContextObservabilityMetrics(null, null);
    }

    public <T> T inSpan(String spanName, Map<String, String> attributes, Supplier<T> action) {
        if (tracer == null) {
            return action.get();
        }
        Span span = tracer.nextSpan().name(spanName);
        if (attributes != null) {
            attributes.forEach((k, v) -> {
                if (k != null && v != null) {
                    span.tag(k, v);
                }
            });
        }
        span.start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            return action.get();
        } catch (RuntimeException ex) {
            span.error(ex);
            throw ex;
        } finally {
            span.end();
        }
    }

    public void recordZoneTokens(long tenantId, String agentKey, String modelAlias, String zone, int tokens) {
        if (meterRegistry == null || tokens < 0) {
            return;
        }
        DistributionSummary.builder("tianji_context_tokens")
                .description("Assembled turn context token count by zone")
                .tag("tenant", Long.toString(tenantId))
                .tag("agent_key", safeTag(agentKey))
                .tag("model_alias", safeTag(modelAlias))
                .tag("zone", safeTag(zone))
                .publishPercentileHistogram()
                .register(meterRegistry)
                .record(tokens);
    }

    public void recordTrim(long tenantId, String agentKey, String modelAlias, String reason) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("tianji_context_trim_total")
                .description("Total context trimming steps executed before model invocation")
                .tag("tenant", Long.toString(tenantId))
                .tag("agent_key", safeTag(agentKey))
                .tag("model_alias", safeTag(modelAlias))
                .tag("reason", safeTag(reason))
                .register(meterRegistry)
                .increment();
    }

    public void recordBudgetExceeded(long tenantId, String agentKey, String modelAlias) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("tianji_context_budget_exceeded_total")
                .description("Total turns rejected due to context window budget exhaustion")
                .tag("tenant", Long.toString(tenantId))
                .tag("agent_key", safeTag(agentKey))
                .tag("model_alias", safeTag(modelAlias))
                .register(meterRegistry)
                .increment();
    }

    public void recordCachedTokensRatio(long tenantId, String agentKey, String modelAlias, double ratio) {
        if (meterRegistry == null || !Double.isFinite(ratio) || ratio < 0.0d) {
            return;
        }
        DistributionSummary.builder("tianji_llm_cached_tokens_ratio")
                .description("Upstream prompt cache hit ratio per model invocation")
                .tag("tenant", Long.toString(tenantId))
                .tag("agent_key", safeTag(agentKey))
                .tag("model_alias", safeTag(modelAlias))
                .register(meterRegistry)
                .record(Math.min(1.0d, ratio));
    }

    public void recordCompaction(long tenantId, String agentKey, String modelAlias, String mode, Duration elapsed) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("tianji_context_compaction_total")
                .description("Total conversation rolling summary compactions")
                .tag("tenant", Long.toString(tenantId))
                .tag("agent_key", safeTag(agentKey))
                .tag("model_alias", safeTag(modelAlias))
                .tag("mode", safeTag(mode))
                .register(meterRegistry)
                .increment();
        if (elapsed != null && !elapsed.isNegative()) {
            meterRegistry.timer("tianji_context_compaction_seconds",
                            "tenant", Long.toString(tenantId),
                            "agent_key", safeTag(agentKey),
                            "model_alias", safeTag(modelAlias),
                            "mode", safeTag(mode))
                    .record(elapsed.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    public void recordMemoryRecall(
            long tenantId,
            String agentKey,
            String scopeKind,
            int hits,
            Duration elapsed) {
        if (meterRegistry == null) {
            return;
        }
        DistributionSummary.builder("tianji_memory_recall_hits")
                .description("Recalled long-term memory hits per turn and scope kind")
                .tag("tenant", Long.toString(tenantId))
                .tag("agent_key", safeTag(agentKey))
                .tag("scope_kind", safeTag(scopeKind))
                .register(meterRegistry)
                .record(Math.max(0, hits));
        if (elapsed != null && !elapsed.isNegative()) {
            meterRegistry.timer("tianji_memory_recall_latency_seconds",
                            "tenant", Long.toString(tenantId),
                            "agent_key", safeTag(agentKey),
                            "scope_kind", safeTag(scopeKind))
                    .record(elapsed.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    public void recordMemoryWrite(
            long tenantId,
            String agentKey,
            String scopeKind,
            String action,
            String reasonCode) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("tianji_memory_write_total")
                .description("Total long-term memory mutations by scope kind, action, and reason")
                .tag("tenant", Long.toString(tenantId))
                .tag("agent_key", safeTag(agentKey))
                .tag("scope_kind", safeTag(scopeKind))
                .tag("action", safeTag(action))
                .tag("reason_code", safeTag(reasonCode))
                .register(meterRegistry)
                .increment();
    }

    public void recordMemoryGateReject(long tenantId, String agentKey, String gate) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("tianji_memory_gate_reject_total")
                .description("Total candidate memories dropped by safety and quota gates")
                .tag("tenant", Long.toString(tenantId))
                .tag("agent_key", safeTag(agentKey))
                .tag("gate", safeTag(gate))
                .register(meterRegistry)
                .increment();
    }

    public void recordAdminContentRead(long tenantId, String resourceKind) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("tianji_context_admin_content_read_total")
                .description("Total audited high-privilege admin content inspections")
                .tag("tenant", Long.toString(tenantId))
                .tag("resource_kind", safeTag(resourceKind))
                .register(meterRegistry)
                .increment();
    }

    public void recordSseResume(long tenantId, String outcome) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("tianji_sse_resume_total")
                .description("Total Agent SSE stream resume requests by outcome")
                .tag("tenant", Long.toString(tenantId))
                .tag("outcome", safeTag(outcome))
                .register(meterRegistry)
                .increment();
    }

    public void recordSseProducerRun(long tenantId, String status) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("tianji_sse_producer_runs_total")
                .description("Total decoupled Virtual Thread Agent SSE producer lifecycle transitions")
                .tag("tenant", Long.toString(tenantId))
                .tag("status", safeTag(status))
                .register(meterRegistry)
                .increment();
    }

    public void recordIntentClassification(
            long tenantId,
            String agentKey,
            String intent,
            String riskLevel,
            String action,
            String stage,
            long latencyMs) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("tianji_agent_intent_total")
                .description("Total Agent user-intent and semantic risk classifications")
                .tag("tenant", Long.toString(tenantId))
                .tag("agent_key", safeTag(agentKey))
                .tag("intent", safeTag(intent))
                .tag("risk_level", safeTag(riskLevel))
                .tag("action", safeTag(action))
                .tag("stage", safeTag(stage))
                .register(meterRegistry)
                .increment();
        if (latencyMs >= 0) {
            meterRegistry.timer("tianji_agent_intent_latency_seconds",
                            "tenant", Long.toString(tenantId),
                            "agent_key", safeTag(agentKey),
                            "stage", safeTag(stage))
                    .record(latencyMs, TimeUnit.MILLISECONDS);
        }
    }

    public void recordSecurityGuard(
            long tenantId,
            String agentKey,
            String guardName,
            String category,
            String ruleId,
            String action) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("tianji_agent_security_guard_total")
                .description("Total Agent runtime security guard triggers by layer, category, rule, and action")
                .tag("tenant", Long.toString(tenantId))
                .tag("agent_key", safeTag(agentKey))
                .tag("guard_name", safeTag(guardName))
                .tag("category", safeTag(category))
                .tag("rule_id", safeTag(ruleId))
                .tag("action", safeTag(action))
                .register(meterRegistry)
                .increment();
    }

    public void recordCircuitBreakerTrip(
            long tenantId,
            String agentKey,
            String breakerName,
            String ruleId) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("tianji_agent_circuit_breaker_total")
                .description("Total Agent tool-loop, failure, and compaction circuit-breaker trips")
                .tag("tenant", Long.toString(tenantId))
                .tag("agent_key", safeTag(agentKey))
                .tag("breaker_name", safeTag(breakerName))
                .tag("rule_id", safeTag(ruleId))
                .register(meterRegistry)
                .increment();
    }

    public void recordAgentRunOutcome(long tenantId, String agentKey, String status, long durationMs) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("tianji_agent_run_total")
                .description("Total Agent executions by final status")
                .tag("tenant", Long.toString(tenantId))
                .tag("agent_key", safeTag(agentKey))
                .tag("status", safeTag(status))
                .register(meterRegistry)
                .increment();
        if (durationMs >= 0) {
            meterRegistry.timer("tianji_agent_run_duration_seconds",
                            "tenant", Long.toString(tenantId),
                            "agent_key", safeTag(agentKey),
                            "status", safeTag(status))
                    .record(durationMs, TimeUnit.MILLISECONDS);
        }
    }

    public void recordModelTtft(long tenantId, String agentKey, String modelAlias, long ttftMs) {
        if (meterRegistry == null || ttftMs < 0) {
            return;
        }
        meterRegistry.timer("tianji_agent_model_ttft_seconds",
                        "tenant", Long.toString(tenantId),
                        "agent_key", safeTag(agentKey),
                        "model_alias", safeTag(modelAlias))
                .record(ttftMs, TimeUnit.MILLISECONDS);
    }

    private static String safeTag(@Nullable String raw) {
        return (raw == null || raw.isBlank()) ? "unknown" : raw.trim();
    }
}
