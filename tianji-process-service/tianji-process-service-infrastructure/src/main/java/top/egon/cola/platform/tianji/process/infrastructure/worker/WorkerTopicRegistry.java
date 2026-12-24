package top.egon.cola.platform.tianji.process.infrastructure.worker;

import jakarta.validation.Valid;
import top.egon.cola.platform.tianji.contract.orchestration.WorkerEffectSafetyEnum;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AutomationNodeBindingVO.CapabilityRefVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.ProcessTypedJson;
import top.egon.cola.platform.tianji.process.common.error.ProcessResourceNotFoundException;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;
import top.egon.cola.platform.tianji.process.infrastructure.release.ProcessModelValidator;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationModelCompiler;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationModelValidator.VersionedRefVO;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationModelValidator.WorkerRegistrationVO;

import java.util.Arrays;
import top.egon.cola.platform.tianji.process.domain.release.ValidatedProcessModel.ValueType;
import top.egon.cola.platform.tianji.process.domain.release.ValidatedProcessModel.WorkerTask;
import top.egon.cola.platform.tianji.process.domain.release.ValidatedProcessModel.WorkerEffect;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Operator-provided grants and schemas; a worker's own capability declaration grants nothing. */
public final class WorkerTopicRegistry {
    private final Map<Key, Registration> registrations;
    private final Map<TopicKey, Schema> schemas;
    private final Map<AutomationActorKeyVO, AutomationRegistrationVO> automationGrants;
    private final Map<AutomationTopicKeyVO, AutomationRegistrationVO> automationTopics;

    public WorkerTopicRegistry(List<Registration> registrations) {
        this(registrations, List.of());
    }

    public WorkerTopicRegistry(List<Registration> registrations, List<@Valid AutomationRegistrationVO> automation) {
        if (registrations == null || automation == null || (long) registrations.size() + automation.size() < 1
                || (long) registrations.size() + automation.size() > 1_000) throw invalid();
        Map<Key, Registration> entries = new HashMap<>();
        Map<TopicKey, Schema> topics = new HashMap<>();
        for (Registration registration : registrations) {
            if (registration == null) throw invalid();
            ProcessActor actor = registration.actor();
            var key = new Key(actor.tenantId(), actor.issuerFingerprint(), actor.subjectId(), registration.topic(), registration.schemaVersion());
            if (entries.putIfAbsent(key, registration) != null) throw invalid();
            var topic = new TopicKey(actor.tenantId(), registration.topic(), registration.schemaVersion());
            var schema = new Schema(registration.inputs(), registration.outputs(), registration.inputSources(),
                    registration.outputTargets(), registration.effectSafety(), registration.internalAgentDispatch());
            Schema previous = topics.putIfAbsent(topic, schema);
            if (previous != null && !previous.equals(schema)) throw invalid();
        }
        this.registrations = Map.copyOf(entries);
        this.schemas = Map.copyOf(topics);
        var grants = new HashMap<AutomationActorKeyVO, AutomationRegistrationVO>();
        var capabilities = new HashMap<AutomationTopicKeyVO, AutomationRegistrationVO>();
        for (var registration : automation) {
            if (registration == null) throw invalid();
            var actor = registration.actor();
            var key = new AutomationTopicKeyVO(actor.tenantId(), registration.capabilityKey(), registration.capabilityVersion());
            if (grants.putIfAbsent(new AutomationActorKeyVO(actor, key), registration) != null) throw invalid();
            var previous = capabilities.putIfAbsent(key, registration);
            if (previous != null && !previous.contractSha256().equals(registration.contractSha256())) throw invalid();
        }
        automationGrants = Map.copyOf(grants);
        automationTopics = Map.copyOf(capabilities);
    }

    public Registration require(ProcessActor actor, String topic, String schemaVersion) {
        if (actor == null || actor.subjectType() != ProcessActor.SubjectType.SERVICE || "LEGACY".equals(actor.issuerFingerprint())) throw unavailable();
        ProcessModelValidator.nativeWorkerTopic(topic, schemaVersion);
        Registration result = findRegistration(actor.tenantId(), actor.issuerFingerprint(), actor.subjectId(), topic, schemaVersion);
        if (result == null) throw unavailable();
        return result;
    }

    Optional<Registration> findRecoveryRegistration(long tenantId, String issuerFingerprint, String subjectId,
                                                    String topic, String schemaVersion) {
        if (tenantId <= 0 || issuerFingerprint == null || !issuerFingerprint.matches("[0-9a-f]{64}") || subjectId == null) {
            return Optional.empty();
        }
        try {
            ProcessModelValidator.nativeWorkerTopic(topic, schemaVersion);
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
        return Optional.ofNullable(findRegistration(tenantId, issuerFingerprint, subjectId, topic, schemaVersion));
    }

    private Registration findRegistration(long tenantId, String issuerFingerprint, String subjectId,
                                          String topic, String schemaVersion) {
        return registrations.get(new Key(tenantId, issuerFingerprint, subjectId, topic, schemaVersion));
    }

    public List<Registration> registrations() { return List.copyOf(registrations.values()); }

    public boolean hasAutomationRegistrations() { return !automationTopics.isEmpty(); }

    public AutomationRegistrationVO requireAutomation(ProcessActor actor, String capabilityKey, long capabilityVersion) {
        if (actor == null || actor.subjectType() != ProcessActor.SubjectType.SERVICE || "LEGACY".equals(actor.issuerFingerprint())) {
            throw unavailable();
        }
        var capability = new AutomationTopicKeyVO(actor.tenantId(), capabilityKey, capabilityVersion);
        var registration = automationGrants.get(new AutomationActorKeyVO(actor, capability));
        if (registration == null) throw unavailable();
        return registration;
    }

    public Map<VersionedRefVO, WorkerRegistrationVO> automationReleaseRegistrations(long tenantId) {
        var result = new HashMap<VersionedRefVO, WorkerRegistrationVO>();
        automationTopics.forEach((key, registration) -> {
            if (key.tenantId() == tenantId) {
                result.put(new VersionedRefVO(key.capabilityKey(), key.version()),
                        new WorkerRegistrationVO(registration.capability(), registration.contractSha256()));
            }
        });
        return Map.copyOf(result);
    }

    /** Resolves a sealed physical Worker contract without substituting any execution principal. */
    public Optional<FrozenWorkerContractVO> findFrozenContract(long tenantId, String capabilityKey, long capabilityVersion, String expectedSha) {
        var registration = automationTopics.get(new AutomationTopicKeyVO(tenantId, capabilityKey, capabilityVersion));
        if (registration == null || !registration.contractSha256().equals(expectedSha)) return Optional.empty();
        return Optional.of(new FrozenWorkerContractVO(registration.sourceId(), registration.capability(), registration.handlerVersion(),
                registration.targetId(), expectedSha));
    }

    public record FrozenWorkerContractVO(String sourceId, CapabilityRefVO capability, String handlerVersion,
                                         String targetId, String contractSha256) { }

    public boolean acceptsModel(long tenantId, WorkerTask worker) {
        if (tenantId <= 0 || worker == null) return false;
        Schema expected = schemas.get(new TopicKey(tenantId, worker.topic(), worker.schemaVersion()));
        if (expected == null) return false;
        Map<String, ValueType> inputs = worker.inputs().stream().collect(Collectors.toUnmodifiableMap(
                item -> item.target(), item -> item.type()));
        Map<String, ValueType> outputs = worker.outputs().stream().collect(Collectors.toUnmodifiableMap(
                item -> item.source(), item -> item.type()));
        return expected.effectSafety() == worker.effectSafety() && expected.inputs().equals(inputs) && expected.outputs().equals(outputs)
                && worker.inputs().stream().allMatch(item -> expected.inputSources().get(item.target()).contains(item.source()))
                && worker.outputs().stream().allMatch(item -> expected.outputTargets().get(item.source()).contains(item.target()));
    }

    public boolean isInternalAgentDispatch(long tenantId, WorkerTask worker) {
        if (worker == null || !acceptsModel(tenantId, worker)) return false;
        Schema schema = schemas.get(new TopicKey(tenantId, worker.topic(), worker.schemaVersion()));
        return schema != null && schema.internalAgentDispatch();
    }

    private static Map<String, ValueType> schema(Map<String, ValueType> values) {
        if (values == null || values.size() > 16) throw invalid();
        Map<String, ValueType> copy = new HashMap<>();
        values.forEach((name, type) -> {
            ProcessModelValidator.validateVariable(name);
            if (type == null) throw invalid();
            copy.put(name, type);
        });
        return Map.copyOf(copy);
    }

    private static Map<String, Set<String>> mappings(Map<String, Set<String>> values, Map<String, ValueType> schema) {
        if (values == null || !values.keySet().equals(schema.keySet())) throw invalid();
        Map<String, Set<String>> copy = new HashMap<>();
        values.forEach((name, allowed) -> {
            if (allowed == null || allowed.isEmpty() || allowed.size() > 16) throw invalid();
            allowed.forEach(ProcessModelValidator::validateVariable);
            copy.put(name, Set.copyOf(allowed));
        });
        return Map.copyOf(copy);
    }

    private static boolean wholeMillis(Duration value) {
        return value != null && value.toMillis() * 1_000_000L == value.toNanos();
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Worker topic registration is invalid"); }
    private static ProcessResourceNotFoundException unavailable() { return new ProcessResourceNotFoundException(); }

    public record Registration(long tenantId, String issuer, String subjectId, String topic, String schemaVersion,
                               Map<String, ValueType> inputs, Map<String, ValueType> outputs,
                               Map<String, Set<String>> inputSources, Map<String, Set<String>> outputTargets, int maxConcurrent,
                               Duration leaseDuration, Duration retryDelay, WorkerEffect effectSafety, boolean internalAgentDispatch) {
        public Registration(long tenantId, String issuer, String subjectId, String topic, String schemaVersion,
                            Map<String, ValueType> inputs, Map<String, ValueType> outputs,
                            Map<String, Set<String>> inputSources, Map<String, Set<String>> outputTargets, int maxConcurrent,
                            Duration leaseDuration, Duration retryDelay, WorkerEffect effectSafety) {
            this(tenantId, issuer, subjectId, topic, schemaVersion, inputs, outputs, inputSources, outputTargets, maxConcurrent,
                    leaseDuration, retryDelay, effectSafety, false);
        }

        public Registration {
            ProcessActor.verified(tenantId, ProcessActor.SubjectType.SERVICE, subjectId, issuer);
            ProcessModelValidator.nativeWorkerTopic(topic, schemaVersion);
            inputs = schema(inputs);
            outputs = schema(outputs);
            inputSources = mappings(inputSources, inputs);
            outputTargets = mappings(outputTargets, outputs);
            if (maxConcurrent < 1 || maxConcurrent > 32 || leaseDuration == null
                    || leaseDuration.compareTo(Duration.ofSeconds(1)) < 0 || leaseDuration.compareTo(Duration.ofMinutes(15)) > 0
                    || retryDelay == null || retryDelay.isNegative() || retryDelay.compareTo(Duration.ofHours(1)) > 0
                    || !wholeMillis(leaseDuration) || !wholeMillis(retryDelay) || effectSafety == null) throw invalid();
            if (internalAgentDispatch && (effectSafety != WorkerEffect.EXTERNAL_IDEMPOTENT
                    || !outputs.equals(Map.of("runId", ValueType.STRING)))) throw invalid();
        }

        public ProcessActor actor() { return ProcessActor.verified(tenantId, ProcessActor.SubjectType.SERVICE, subjectId, issuer); }
    }

    private record Key(long tenantId, String issuer, String subject, String topic, String version) { }
    private record TopicKey(long tenantId, String topic, String version) { }
    private record AutomationTopicKeyVO(long tenantId, String capabilityKey, long version) { }
    private record AutomationActorKeyVO(ProcessActor actor, AutomationTopicKeyVO capability) { }

    public record AutomationRegistrationVO(long tenantId, String issuer, String subjectId, String sourceId,
            String capabilityKey, long capabilityVersion, String inputSchemaSha256, String outputSchemaSha256,
            WorkerEffectSafetyEnum effectMode, String handlerVersion, String targetId, int maxConcurrent, Duration leaseDuration) {
        public AutomationRegistrationVO {
            ProcessActor.verified(tenantId, ProcessActor.SubjectType.SERVICE, subjectId, issuer);
            new CapabilityRefVO(capabilityKey, capabilityVersion, inputSchemaSha256, outputSchemaSha256, effectMode);
            if (!registeredId(sourceId) || handlerVersion == null || handlerVersion.isBlank() || handlerVersion.length() > 128
                    || handlerVersion.chars().anyMatch(Character::isISOControl)
                    || (effectMode == WorkerEffectSafetyEnum.TRANSACTIONAL_RECEIPT ? targetId != null : !registeredId(targetId))
                    || maxConcurrent < 1 || maxConcurrent > 32 || leaseDuration == null || !wholeMillis(leaseDuration)
                    || leaseDuration.compareTo(Duration.ofSeconds(1)) < 0 || leaseDuration.compareTo(Duration.ofMinutes(15)) > 0) {
                throw invalid();
            }
            ProcessTypedJson.canonicalBytes(handlerVersion);
        }

        public ProcessActor actor() { return ProcessActor.verified(tenantId, ProcessActor.SubjectType.SERVICE, subjectId, issuer); }

        public CapabilityRefVO capability() {
            return new CapabilityRefVO(capabilityKey, capabilityVersion, inputSchemaSha256, outputSchemaSha256, effectMode);
        }

        public String contractSha256() {
            return ProcessTypedJson.sha256("AUTOMATION_WORKER_REGISTRATION_V2", ProcessTypedJson.canonicalBytes(Arrays.asList(
                    tenantId, sourceId, capabilityKey, capabilityVersion, inputSchemaSha256, outputSchemaSha256,
                    effectMode.name(), handlerVersion, targetId)));
        }

        public String physicalTopic() {
            return AutomationModelCompiler.physicalWorkerTopic(tenantId, capabilityKey, capabilityVersion, contractSha256());
        }
    }

    private static boolean registeredId(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}");
    }

    private record Schema(Map<String, ValueType> inputs, Map<String, ValueType> outputs,
                          Map<String, Set<String>> inputSources, Map<String, Set<String>> outputTargets, WorkerEffect effectSafety,
                          boolean internalAgentDispatch) {
        private Schema {
            inputs = Map.copyOf(inputs);
            outputs = Map.copyOf(outputs);
            inputSources = Map.copyOf(inputSources);
            outputTargets = Map.copyOf(outputTargets);
        }
    }
}
