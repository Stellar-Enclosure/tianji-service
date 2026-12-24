package top.egon.cola.platform.tianji.process.infrastructure.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.flowable.engine.ProcessEngine;
import org.flowable.eventsubscription.api.EventSubscription;
import org.flowable.job.api.AcquiredExternalWorkerJob;
import org.flowable.spring.SpringProcessEngineConfiguration;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import top.egon.cola.platform.tianji.contract.agent.AgentRunStatusEnum;
import top.egon.cola.platform.tianji.contract.orchestration.AgentProcessLink;
import top.egon.cola.platform.tianji.contract.orchestration.WorkerScopeTypeEnum;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AgentTerminalEventV2;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AgentTerminalEventV2.SideEffectOutcomeEnum;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AutomationNodeBindingVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.ProcessSchemaVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.ProcessTypedJson;
import top.egon.cola.platform.tianji.process.domain.execution.AutomationInstanceBindingBO;
import top.egon.cola.platform.tianji.process.infrastructure.execution.AutomationInstanceGuardCommandInterceptor;
import top.egon.cola.platform.tianji.process.infrastructure.execution.ProcessInstanceBindingStore;
import top.egon.cola.platform.tianji.process.domain.execution.ProcessNodeExecutionBO;
import top.egon.cola.platform.tianji.process.infrastructure.execution.ProcessNodeExecutionStore;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationReleaseStore;
import top.egon.cola.platform.tianji.process.infrastructure.worker.FlowableWorkerService;
import top.egon.cola.platform.tianquan.auth.starter.TianquanClientCredentialsClient;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanMeDataScopeVO;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bridges Flowable BPMN {@code AGENT} tasks in {@code tianji-process-server} directly to
 * {@code tianji-agent-api} ({@code /api/tianji/v1/agent-runs/execute-si}) using unified Tianquan M2M JWTs,
 * preserving Flowable's native {@code GuardedAgentDispatch} and {@code GuardedEventWait} state transitions.
 */
@Slf4j
public class TianjiLiveAgentNodeBridge implements SmartLifecycle, AutoCloseable {

    private static final String PRODUCER_ID = "tianji-live-agent-bridge";
    private static final String OWNER_SUBJECT = "client:tianji-process-m2m";
    private static final String OWNER_ISSUER_SHA256 = ProcessTypedJson.sha256(
            "tianji-live-agent-bridge-issuer", "https://tianquan.stellar.internal".getBytes(StandardCharsets.UTF_8));

    private final SpringProcessEngineConfiguration process;
    private final AutomationInstanceGuardCommandInterceptor guard;
    private final ProcessInstanceBindingStore bindings;
    private final AutomationReleaseStore releases;
    private final ProcessNodeExecutionStore nodes;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final RestClient restClient;
    private final TianquanClientCredentialsClient tokenClient;
    private final TianjiLiveAgentNodeBridgeProperties properties;
    private final ObjectMapper objectMapper;
    private final String workerId = "tianji-live-agent-bridge-" + UUID.randomUUID().toString().substring(0, 8);
    private final Map<String, RemoteExecutionOutcome> outcomeCache = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean tickActive = new AtomicBoolean(false);
    private volatile ScheduledExecutorService scheduler;

    public TianjiLiveAgentNodeBridge(
            ProcessEngine processEngine,
            AutomationInstanceGuardCommandInterceptor guard,
            ProcessInstanceBindingStore bindings,
            AutomationReleaseStore releases,
            ProcessNodeExecutionStore nodes,
            RestClient restClient,
            TianquanClientCredentialsClient tokenClient,
            TianjiLiveAgentNodeBridgeProperties properties,
            ObjectMapper objectMapper) {
        if (!(processEngine.getProcessEngineConfiguration() instanceof SpringProcessEngineConfiguration cfg)
                || !(cfg.getTransactionManager() instanceof DataSourceTransactionManager txManager)
                || txManager.getDataSource() == null) {
            throw new IllegalStateException("TianjiLiveAgentNodeBridge requires SpringProcessEngineConfiguration with DataSource");
        }
        this.process = cfg;
        this.guard = Objects.requireNonNull(guard, "guard");
        this.bindings = Objects.requireNonNull(bindings, "bindings");
        this.releases = Objects.requireNonNull(releases, "releases");
        this.nodes = Objects.requireNonNull(nodes, "nodes");
        this.jdbc = new JdbcTemplate(txManager.getDataSource());
        this.transaction = new TransactionTemplate(txManager);
        this.restClient = Objects.requireNonNull(restClient, "restClient");
        this.tokenClient = tokenClient;
        this.properties = Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        long periodMs = Math.max(500L, properties.getPollInterval().toMillis());
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread t = new Thread(runnable, "tianji-live-agent-bridge");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::pollOnce, periodMs, periodMs, TimeUnit.MILLISECONDS);
        log.info("Started TianjiLiveAgentNodeBridge workerId={} pollIntervalMs={} agentApi={}",
                workerId, periodMs, properties.getAgentApiBaseUrl());
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        ScheduledExecutorService exec = scheduler;
        scheduler = null;
        if (exec != null) {
            exec.shutdownNow();
        }
        log.info("Stopped TianjiLiveAgentNodeBridge workerId={}", workerId);
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 50;
    }

    @Override
    public void close() {
        stop();
    }

    void pollOnce() {
        if (!running.get() || !tickActive.compareAndSet(false, true)) {
            return;
        }
        try {
            dispatchPendingAgentJobs();
            correlateWaitingAgentNodes();
        } catch (Exception ex) {
            log.warn("TianjiLiveAgentNodeBridge poll cycle failed: errorType={} msg={}",
                    ex.getClass().getSimpleName(), ex.getMessage());
        } finally {
            tickActive.set(false);
        }
    }

    private void dispatchPendingAgentJobs() {
        String topic = FlowableWorkerService.nativeTypedAgentTopic();
        List<AcquiredExternalWorkerJob> acquired = process.getManagementService()
                .createExternalWorkerJobAcquireBuilder()
                .topic(topic, properties.getLeaseDuration())
                .onlyBpmn()
                .acquireAndLock(Math.max(1, properties.getMaxBatchSize()), workerId, 1);
        if (acquired == null || acquired.isEmpty()) {
            return;
        }
        for (AcquiredExternalWorkerJob job : acquired) {
            handleAcquiredAgentJob(job);
        }
    }

    private void handleAcquiredAgentJob(AcquiredExternalWorkerJob job) {
        long tenantId = parseTenantId(job.getTenantId());
        String instanceId = job.getProcessInstanceId();
        String jobId = job.getId();
        if (tenantId <= 0L || instanceId == null || jobId == null) {
            return;
        }
        try (var ignored = TianquanDataScopeContext.openActor(
                TianquanMeDataScopeVO.serviceAll(tenantId, "", "tianji-process-m2m"))) {
            DispatchContext ctx = transaction.execute(status -> loadDispatchContext(tenantId, instanceId, jobId));
            if (ctx == null) {
                return;
            }
            RemoteExecutionOutcome outcome = invokeSiAgent(tenantId, instanceId, ctx);
            if (outcomeCache.size() > 512) {
                outcomeCache.clear();
            }
            outcomeCache.put(outcome.runId(), outcome);

            transaction.executeWithoutResult(status -> {
                guard.lockKnownRoot(tenantId, instanceId);
                ProcessNodeExecutionBO currentNode = nodes.findAgentAttempt(tenantId, instanceId, jobId).orElse(null);
                if (currentNode == null || currentNode.getAgentRunId() != null) {
                    return;
                }
                nodes.bindAgentDispatch(currentNode, jobId, outcome.runId());
                process.getManagementService().executeCommand(commandContext -> {
                    var jobCfg = process.getJobServiceConfiguration();
                    var entity = jobCfg.getExternalWorkerJobEntityManager().findById(jobId);
                    if (entity == null || !workerId.equals(entity.getLockOwner())
                            || !"external-worker-complete".equals(entity.getJobHandlerType())) {
                        return null;
                    }
                    entity.setJobHandlerConfiguration(null);
                    jobCfg.getJobManager().moveExternalWorkerJobToExecutableJob(entity);
                    return null;
                });
            });
            log.info("Dispatched Flowable AGENT node tenant={} instanceId={} nodeId={} agentKey={} runId={} status={}",
                    tenantId, instanceId, ctx.node().getNodeId(), ctx.agentKey(), outcome.runId(), outcome.status());
        } catch (Exception ex) {
            log.warn("Failed dispatching Flowable AGENT jobId={} instanceId={}: errorType={} msg={}",
                    jobId, instanceId, ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    private DispatchContext loadDispatchContext(long tenantId, String instanceId, String jobId) {
        AutomationInstanceBindingBO binding = bindings.find(tenantId, instanceId).orElse(null);
        if (binding == null) {
            return null;
        }
        AutomationReleaseStore.ImmutableReleaseVO release = releases.find(tenantId, binding.getReleaseKey()).orElse(null);
        ProcessNodeExecutionBO node = nodes.findAgentAttempt(tenantId, instanceId, jobId).orElse(null);
        if (release == null || node == null || node.getAgentRunId() != null) {
            return null;
        }
        AutomationNodeBindingVO nodeBinding = findNodeBinding(release, node.getNodeId()).orElse(null);
        if (nodeBinding == null || nodeBinding.agent() == null) {
            return null;
        }
        var tpl = nodeBinding.agent().defaultTemplate();
        return new DispatchContext(binding, release, node, nodeBinding, tpl.key(), tpl.version(), tpl.contentSha256());
    }

    private void correlateWaitingAgentNodes() {
        String schema = process.getDatabaseSchema();
        if (schema == null || !schema.matches("[a-z_][a-z0-9_]{0,62}")) {
            return;
        }
        String sql = "SELECT tenant_id, instance_id, node_execution_ref, agent_run_id "
                + "FROM " + schema + ".tianji_process_node_execution "
                + "WHERE kind='AGENT' AND state='WAITING' AND NOT excluded "
                + "AND native_job_id IS NOT NULL AND agent_run_id IS NOT NULL AND native_subscription_id IS NOT NULL "
                + "ORDER BY started_at ASC LIMIT 10";
        List<WaitingAgentRow> waiting = jdbc.query(sql, (rs, idx) -> new WaitingAgentRow(
                rs.getLong("tenant_id"),
                rs.getString("instance_id"),
                rs.getString("node_execution_ref"),
                rs.getString("agent_run_id")
        ));
        for (WaitingAgentRow row : waiting) {
            correlateSingleWaitingNode(row);
        }
    }

    private void correlateSingleWaitingNode(WaitingAgentRow target) {
        try (var ignored = TianquanDataScopeContext.openActor(
                TianquanMeDataScopeVO.serviceAll(target.tenantId(), "", "tianji-process-m2m"))) {
            RemoteExecutionOutcome outcome = outcomeCache.get(target.agentRunId());
            if (outcome == null) {
                outcome = fetchRunResult(target.tenantId(), target.agentRunId());
            }
            if (outcome == null) {
                return;
            }
            final RemoteExecutionOutcome resolved = outcome;
            boolean applied = Boolean.TRUE.equals(transaction.execute(status -> {
                guard.lockKnownRoot(target.tenantId(), target.instanceId());
                AutomationInstanceBindingBO binding = bindings.find(target.tenantId(), target.instanceId()).orElse(null);
                if (binding == null) {
                    return false;
                }
                AutomationReleaseStore.ImmutableReleaseVO release = releases.find(target.tenantId(), binding.getReleaseKey()).orElse(null);
                ProcessNodeExecutionBO node = nodes.find(target.tenantId(), target.instanceId(), target.nodeExecutionRef()).orElse(null);
                if (release == null || node == null || node.getNativeSubscriptionId() == null
                        || node.getNativeJobId() == null || !target.agentRunId().equals(node.getAgentRunId())) {
                    return false;
                }
                AutomationNodeBindingVO nodeBinding = findNodeBinding(release, node.getNodeId()).orElse(null);
                if (nodeBinding == null || nodeBinding.agent() == null) {
                    return false;
                }
                EventSubscription subscription = process.getRuntimeService()
                        .createEventSubscriptionQuery()
                        .id(node.getNativeSubscriptionId())
                        .singleResult();
                if (subscription == null) {
                    return false;
                }

                Map<String, Object> normalizedOutput = null;
                AgentRunStatusEnum terminalStatus = resolved.status();
                String errorCode = null;
                if (terminalStatus == AgentRunStatusEnum.COMPLETED) {
                    normalizedOutput = mapOutputToSchema(nodeBinding.outputSchema(), resolved.answer(), resolved.rawOutput(), objectMapper);
                } else {
                    errorCode = resolved.errorCode() != null && resolved.errorCode().matches("[A-Z][A-Z0-9_]{0,63}")
                            ? resolved.errorCode() : "TIANJI_AGENT_EXECUTION_FAILED";
                }

                var tpl = nodeBinding.agent().defaultTemplate();
                AgentTerminalEventV2 terminalEvent = buildTerminalEvent(
                        node, tpl.key(), tpl.version(), tpl.contentSha256(),
                        terminalStatus, normalizedOutput, errorCode);

                boolean accepted = nodes.acceptAgentResult(node, subscription.getId(), terminalEvent, normalizedOutput);
                if (accepted) {
                    process.getRuntimeService().messageEventReceived(subscription.getEventName(), subscription.getExecutionId());
                }
                return accepted;
            }));
            if (applied) {
                outcomeCache.remove(target.agentRunId());
                log.info("Correlated Flowable AGENT result tenant={} instanceId={} nodeRef={} runId={} status={}",
                        target.tenantId(), target.instanceId(), target.nodeExecutionRef(), target.agentRunId(), resolved.status());
            }
        } catch (Exception ex) {
            log.warn("Failed correlating waiting AGENT node instanceId={} runId={}: errorType={} msg={}",
                    target.instanceId(), target.agentRunId(), ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    private RemoteExecutionOutcome invokeSiAgent(long tenantId, String instanceId, DispatchContext ctx) {
        URI uri = URI.create(normalizeBaseUrl(properties.getAgentApiBaseUrl()) + "/api/tianji/v1/agent-runs/execute-si");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agentKey", ctx.agentKey());
        body.put("version", ctx.agentVersion());
        body.put("input", ctx.node().getInput() == null ? Map.of() : ctx.node().getInput());
        body.put("enableRag", properties.isEnableRagByDefault());
        body.put("correlationId", instanceId);
        try {
            String raw = restClient.post()
                    .uri(uri)
                    .headers(headers -> applyAuthHeaders(headers, tenantId))
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(String.class);
            JsonNode root = objectMapper.readTree(raw);
            String runId = root.path("runId").asText(UUID.randomUUID().toString());
            String statusStr = root.path("status").asText("COMPLETED");
            AgentRunStatusEnum status = parseTerminalStatus(statusStr);
            String answer = root.path("answer").asText("");
            Map<String, Object> rawOutput = new LinkedHashMap<>();
            rawOutput.put("answer", answer);
            rawOutput.put("agentKey", root.path("agentKey").asText(ctx.agentKey()));
            rawOutput.put("modelName", root.path("modelName").asText(""));
            if (root.has("citations") && root.path("citations").isArray()) {
                rawOutput.put("citations", objectMapper.convertValue(root.path("citations"), List.class));
            }
            if (root.has("toolCalls") && root.path("toolCalls").isArray()) {
                rawOutput.put("toolCalls", objectMapper.convertValue(root.path("toolCalls"), List.class));
            }
            return new RemoteExecutionOutcome(runId, status, answer, rawOutput, null);
        } catch (Exception ex) {
            log.warn("Remote SI Agent invocation failed tenant={} agentKey={} err={}",
                    tenantId, ctx.agentKey(), ex.getMessage());
            return new RemoteExecutionOutcome(
                    UUID.randomUUID().toString(),
                    AgentRunStatusEnum.FAILED,
                    "",
                    Map.of(),
                    "TIANJI_AGENT_EXECUTION_FAILED"
            );
        }
    }

    @SuppressWarnings("unchecked")
    private RemoteExecutionOutcome fetchRunResult(long tenantId, String runId) {
        URI uri = URI.create(normalizeBaseUrl(properties.getAgentApiBaseUrl())
                + "/api/tianji/v1/agent-runs/" + runId + "/result");
        try {
            String raw = restClient.get()
                    .uri(uri)
                    .headers(headers -> applyAuthHeaders(headers, tenantId))
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(String.class);
            if (raw == null || raw.isBlank()) {
                return null;
            }
            JsonNode root = objectMapper.readTree(raw);
            AgentRunStatusEnum status = parseTerminalStatus(root.path("status").asText(""));
            if (status == null) {
                return null;
            }
            Map<String, Object> output = root.path("output").isObject()
                    ? objectMapper.convertValue(root.path("output"), Map.class) : Map.of();
            String answer = output.get("answer") instanceof String s ? s : "";
            String errorCode = root.path("errorCode").isTextual() ? root.path("errorCode").asText() : null;
            return new RemoteExecutionOutcome(runId, status, answer, output, errorCode);
        } catch (Exception ex) {
            return null;
        }
    }

    static AgentTerminalEventV2 buildTerminalEvent(
            ProcessNodeExecutionBO node,
            String definitionKey,
            long definitionVersion,
            String definitionSha256,
            AgentRunStatusEnum status,
            Map<String, Object> normalizedOutput,
            String errorCode) {
        String runId = node.getAgentRunId();
        long terminalRevision = 1L;
        Instant finishedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant dispatchNotAfter = node.getAttemptDeadlineAt() != null
                ? node.getAttemptDeadlineAt().truncatedTo(ChronoUnit.MICROS)
                : finishedAt.plusSeconds(60);
        String safeSha = definitionSha256 != null && definitionSha256.matches("[0-9a-f]{64}")
                ? definitionSha256 : "0".repeat(64);
        AgentProcessLink link = new AgentProcessLink(
                PRODUCER_ID,
                WorkerScopeTypeEnum.BPMN,
                node.getInstanceId(),
                node.getNativeJobId(),
                safeSha,
                dispatchNotAfter
        );
        String eventId = AgentTerminalEventV2.eventIdFor(
                PRODUCER_ID, node.getTenantId(), OWNER_ISSUER_SHA256, OWNER_SUBJECT, runId, terminalRevision);
        String resultSha = AgentTerminalEventV2.resultSha256(
                status, normalizedOutput, null, errorCode, SideEffectOutcomeEnum.NONE);
        return new AgentTerminalEventV2(
                2,
                PRODUCER_ID,
                eventId,
                node.getTenantId(),
                OWNER_ISSUER_SHA256,
                OWNER_SUBJECT,
                "live-" + runId,
                link,
                definitionKey,
                Math.max(1L, definitionVersion),
                runId,
                terminalRevision,
                node.getNodeExecutionRef(),
                node.getConfigurationSha256(),
                node.getInputSha256(),
                node.getOutputSchemaSha256(),
                status,
                finishedAt,
                resultSha,
                normalizedOutput,
                null,
                errorCode,
                SideEffectOutcomeEnum.NONE
        );
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> mapOutputToSchema(
            ProcessSchemaVO outputSchema,
            String answer,
            Map<String, Object> rawOutput,
            ObjectMapper objectMapper) {
        if (outputSchema == null || outputSchema.properties() == null || outputSchema.properties().isEmpty()) {
            return Map.of();
        }
        Map<String, Object> parsedFromAnswer = tryParseJsonObject(answer, objectMapper);
        Map<String, Object> mapped = new LinkedHashMap<>();
        for (Map.Entry<String, ProcessSchemaVO> entry : outputSchema.properties().entrySet()) {
            String field = entry.getKey();
            ProcessSchemaVO fieldSchema = entry.getValue();
            Object candidate = parsedFromAnswer.containsKey(field)
                    ? parsedFromAnswer.get(field)
                    : (rawOutput != null ? rawOutput.get(field) : null);
            mapped.put(field, coerceValue(fieldSchema, candidate, answer));
        }
        Object normalized = outputSchema.normalizeValue(mapped);
        return normalized instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static Object coerceValue(ProcessSchemaVO schema, Object candidate, String fallbackAnswer) {
        if (schema == null) {
            return candidate == null ? "" : candidate;
        }
        return switch (schema.type()) {
            case "string" -> {
                String text = candidate != null ? String.valueOf(candidate)
                        : (fallbackAnswer == null ? "" : fallbackAnswer);
                if (schema.enumValues() != null && !schema.enumValues().isEmpty() && !schema.enumValues().contains(text)) {
                    text = schema.enumValues().getFirst();
                }
                int limit = schema.maxLength() != null ? schema.maxLength() : 4096;
                yield text.length() <= limit ? text : text.substring(0, limit);
            }
            case "boolean" -> {
                if (candidate instanceof Boolean b) yield b;
                if (candidate instanceof String s) yield Boolean.parseBoolean(s.trim());
                yield Boolean.TRUE;
            }
            case "integer" -> {
                long value = 0L;
                if (candidate instanceof Number n) {
                    value = n.longValue();
                } else if (candidate instanceof String s) {
                    try { value = Long.parseLong(s.trim()); } catch (NumberFormatException ignored) { value = 0L; }
                }
                if (schema.minimum() != null && value < schema.minimum()) value = schema.minimum();
                if (schema.maximum() != null && value > schema.maximum()) value = schema.maximum();
                yield value;
            }
            case "array" -> candidate instanceof List<?> list ? list : List.of();
            case "object" -> candidate instanceof Map<?, ?> map ? map : Map.of();
            default -> candidate == null ? "" : candidate;
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> tryParseJsonObject(String text, ObjectMapper mapper) {
        if (text == null || text.isBlank()) {
            return Map.of();
        }
        String trimmed = text.trim();
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start >= 0 && end > start) {
            try {
                JsonNode node = mapper.readTree(trimmed.substring(start, end + 1));
                if (node != null && node.isObject()) {
                    return mapper.convertValue(node, Map.class);
                }
            } catch (Exception ignored) {
                return Map.of();
            }
        }
        return Map.of();
    }

    private void applyAuthHeaders(HttpHeaders headers, long tenantId) {
        if (tokenClient != null) {
            String token = tokenClient.getAccessToken(properties.getAgentAudience(), properties.getAgentScopes());
            if (token != null && !token.isBlank()) {
                headers.setBearerAuth(token);
            }
        }
        headers.set(TianquanClientCredentialsClient.HEADER_TENANT_ID, Long.toString(tenantId));
    }

    private static Optional<AutomationNodeBindingVO> findNodeBinding(
            AutomationReleaseStore.ImmutableReleaseVO release, String nodeId) {
        if (release == null || release.source() == null || release.source().nodeBindings() == null) {
            return Optional.empty();
        }
        return release.source().nodeBindings().stream()
                .filter(b -> nodeId.equals(b.nodeId()))
                .findFirst();
    }

    private static AgentRunStatusEnum parseTerminalStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            AgentRunStatusEnum status = AgentRunStatusEnum.valueOf(raw.trim().toUpperCase());
            return switch (status) {
                case COMPLETED, FAILED, TIMED_OUT, CANCELLED -> status;
                default -> null;
            };
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static long parseTenantId(String raw) {
        if (raw == null || raw.isBlank()) {
            return -1L;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return -1L;
        }
    }

    private static String normalizeBaseUrl(String baseUrl) {
        String trimmed = baseUrl == null ? "" : baseUrl.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    private record DispatchContext(
            AutomationInstanceBindingBO binding,
            AutomationReleaseStore.ImmutableReleaseVO release,
            ProcessNodeExecutionBO node,
            AutomationNodeBindingVO nodeBinding,
            String agentKey,
            long agentVersion,
            String agentSha256) {
    }

    private record WaitingAgentRow(long tenantId, String instanceId, String nodeExecutionRef, String agentRunId) {
    }

    private record RemoteExecutionOutcome(
            String runId,
            AgentRunStatusEnum status,
            String answer,
            Map<String, Object> rawOutput,
            String errorCode) {
    }
}
