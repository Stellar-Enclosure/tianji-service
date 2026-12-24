package top.egon.cola.platform.tianji.process.infrastructure.release;



import top.egon.cola.platform.tianji.process.domain.release.AutomationAdmissionQuery;
import top.egon.cola.platform.tianji.process.domain.release.AutomationAdmissionProofVO;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AgentTaskBindingVO.TemplateRefVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AutomationModelSourceVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AutomationNodeBindingVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.EventRouteVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.ProcessTypedJson;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationModelValidator.DependencySnapshotVO;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationModelValidator.EventRegistrationVO;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationModelValidator.TemplateRegistrationVO;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationModelValidator.VersionedRefVO;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationModelValidator.WorkerRegistrationVO;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationReleaseStore.ImmutableReleaseVO;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationReleaseTrustVerifier.SignedEnvelopeVO;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationReleaseTrustVerifier.TrustObservationVO;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationReleaseTrustVerifier.TrustedKeyVO;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static top.egon.cola.platform.tianji.process.infrastructure.release.AutomationModelValidator.utf8;

/**
 * Self-contained dependency and release-trust fallback for visual automation design environments
 * when external Tianshu/Agent template registries are not wired into process-server.
 */
public final class SelfDeclaredAutomationDependencies {
    public static final String PROPERTY = "stellar.tianji.process.automation.self-declared-dependencies.enabled";

    private final KeyPair keyPair;
    private final String encodedPublicKey;
    private final String keyId;
    private final AutomationModelValidator validator = new AutomationModelValidator();
    private final AutomationModelCompiler compiler = new AutomationModelCompiler();

    public SelfDeclaredAutomationDependencies() {
        try {
            var generator = KeyPairGenerator.getInstance("Ed25519");
            this.keyPair = generator.generateKeyPair();
            byte[] encoded = this.keyPair.getPublic().getEncoded();
            this.encodedPublicKey = Base64.getEncoder().encodeToString(encoded);
            this.keyId = PlatformReleaseArtifactValidator.hash(encoded);
        } catch (Exception failure) {
            throw new IllegalStateException("Unable to initialize self-declared Ed25519 release signer", failure);
        }
    }

    public static DependencySnapshotVO resolveSnapshot(
            ProcessActor actor,
            AutomationModelSourceVO source,
            Map<VersionedRefVO, WorkerRegistrationVO> registeredWorkers,
            boolean selfDeclaredEnabled) {
        if (!selfDeclaredEnabled) {
            return new DependencySnapshotVO(
                    actor.tenantId(),
                    registeredWorkers != null ? registeredWorkers : Map.of(),
                    Map.of(),
                    java.util.Set.of(),
                    Map.of(),
                    Map.of());
        }
        var workers = new LinkedHashMap<VersionedRefVO, WorkerRegistrationVO>();
        if (registeredWorkers != null) {
            workers.putAll(registeredWorkers);
        }
        var templates = new LinkedHashMap<VersionedRefVO, TemplateRegistrationVO>();
        var agentConfigs = new LinkedHashSet<TemplateRefVO>();
        var humanDigests = new LinkedHashMap<String, String>();
        var routes = new LinkedHashMap<VersionedRefVO, EventRegistrationVO>();

        if (source != null) {
            for (AutomationNodeBindingVO binding : source.nodeBindings()) {
                if (binding.service() != null) {
                    var ref = binding.service();
                    var key = new VersionedRefVO(ref.capabilityKey(), ref.version());
                    workers.putIfAbsent(key, new WorkerRegistrationVO(
                            ref,
                            ProcessTypedJson.sha256(
                                    "AUTOMATION_SELF_WORKER_V2",
                                    utf8(ref.capabilityKey()),
                                    utf8(Long.toString(ref.version())),
                                    utf8(ref.inputSchemaSha256()),
                                    utf8(ref.outputSchemaSha256()))));
                }
                if (binding.agent() != null) {
                    var agent = binding.agent();
                    String inSha = AutomationModelValidator.schemaSha256(binding.inputSchema());
                    String outSha = AutomationModelValidator.schemaSha256(binding.outputSchema());
                    String paramSha = AutomationModelValidator.schemaSha256(agent.parameterSchema());
                    for (TemplateRefVO tpl : agent.allowedTemplates()) {
                        templates.putIfAbsent(
                                new VersionedRefVO(tpl.key(), tpl.version()),
                                new TemplateRegistrationVO(tpl, inSha, outSha, paramSha));
                    }
                    if (agent.configurationRef() != null) {
                        agentConfigs.add(agent.configurationRef());
                    }
                }
                if (binding.human() != null) {
                    String candidateRef = binding.human().candidateBindingRef();
                    humanDigests.putIfAbsent(
                            candidateRef,
                            ProcessTypedJson.sha256("AUTOMATION_SELF_HUMAN_V2", utf8(candidateRef)));
                }
            }
            for (EventRouteVO route : source.eventRoutes()) {
                routes.putIfAbsent(
                        new VersionedRefVO(route.routeKey(), route.version()),
                        new EventRegistrationVO(
                                route,
                                ProcessTypedJson.sha256(
                                        "AUTOMATION_SELF_ROUTE_V2",
                                        utf8(route.routeKey()),
                                        utf8(Long.toString(route.version())),
                                        utf8(route.sourceRef()))));
            }
        }

        return new DependencySnapshotVO(actor.tenantId(), workers, templates, agentConfigs, humanDigests, routes);
    }

    public TrustObservationVO observeTrust(
            AutomationAdmissionQuery query,
            ImmutableReleaseVO release,
            AutomationReleaseStore.DependencyResolver dependencyResolver,
            JdbcTemplate jdbc) {
        return observeTrustAt(query, release, dependencyResolver);
    }

    TrustObservationVO observeTrustAt(
            AutomationAdmissionQuery query,
            ImmutableReleaseVO release,
            AutomationReleaseStore.DependencyResolver dependencyResolver) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Release trust observation must run outside transactions");
        }
        if (query.getActor().tenantId() != release.tenantId()
                || !query.getDefinitionKey().equals(release.rootDefinitionKey())
                || !query.getReleaseVersion().equals(release.releaseVersion())
                || !query.getSourceManifestSha256().equals(release.sourceSha256())
                || !query.getCompiledManifestSha256().equals(release.compiledSha256())
                || !query.getDependencyManifestSha256().equals(release.dependencySha256())) {
            throw new IllegalStateException("Automation release binding mismatch");
        }
        var snapshot = dependencyResolver.resolve(query.getActor(), release.source());
        var exact = compiler.compile(validator.validate(release.source(), snapshot));
        if (!exact.dependencySha256().equals(release.dependencySha256())
                || !exact.compiledSha256().equals(release.compiledSha256())) {
            throw new IllegalStateException("Automation release dependency digest mismatch");
        }
        Instant issued = release.createdAt().truncatedTo(ChronoUnit.MICROS);
        Instant expires = issued.plus(Duration.ofDays(3650));
        Instant keyNotBefore = issued.minusSeconds(5);
        Instant keyNotAfter = expires.plus(Duration.ofDays(1));
        try {
            var key = new TrustedKeyVO(keyId, release.tenantId(), 1L, encodedPublicKey, keyNotBefore, keyNotAfter);
            var sig = Signature.getInstance("Ed25519");
            sig.initSign(keyPair.getPrivate());
            sig.update(AutomationReleaseTrustVerifier.signingPayload(release, keyId, issued, expires));
            var envelope = new SignedEnvelopeVO(keyId, issued, expires, Base64.getEncoder().encodeToString(sig.sign()));
            return new TrustObservationVO(
                    key,
                    1L,
                    envelope,
                    exact.dependencyManifest(),
                    AutomationReleaseTrustVerifier.payloadSha256(AutomationReleaseTrustVerifier.canonicalPayload(release)));
        } catch (Exception failure) {
            throw new IllegalStateException("Automation release signing failed", failure);
        }
    }

    public AutomationAdmissionProofVO observeAdmission(
            AutomationAdmissionQuery query,
            AutomationReleaseStore releases,
            AutomationReleaseStore.DependencyResolver dependencyResolver,
            JdbcTemplate jdbc) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Admission observation must run outside transactions");
        }
        var actor = query.getActor();
        var released = releases.find(actor.tenantId(), query.getReleaseVersion())
                .orElseThrow(() -> new IllegalStateException("Published automation release not found"));
        return buildAdmissionProof(query, released, dependencyResolver, databaseMicrosNow(jdbc));
    }

    AutomationAdmissionProofVO buildAdmissionProof(
            AutomationAdmissionQuery query,
            ImmutableReleaseVO released,
            AutomationReleaseStore.DependencyResolver dependencyResolver,
            Instant databaseNow) {
        var actor = query.getActor();
        var observation = observeTrustAt(query, released, dependencyResolver);
        Instant now = databaseNow.truncatedTo(ChronoUnit.MICROS);
        if (now.isBefore(observation.envelope().issuedAt())) {
            now = observation.envelope().issuedAt();
        }
        Instant until = now.plusSeconds(25);
        if (until.isAfter(observation.envelope().expiresAt())) {
            until = observation.envelope().expiresAt();
        }
        String querySha256 = query.sha256();
        String authorizationSha256 = ProcessTypedJson.sha256(
                "AUTOMATION_SELF_AUTHORIZATION_V2",
                ProcessTypedJson.canonicalBytes(List.of(actor.tenantId(), actor.subjectId(), querySha256)));
        return new AutomationAdmissionProofVO(
                querySha256,
                "self-" + querySha256,
                authorizationSha256,
                now,
                until,
                observation.currentGeneration(),
                observation.envelopeSha256(),
                observation.payloadSha256(),
                observation.dependencyEvidenceSha256(query),
                Map.of(
                        "authorizationSourceRef", "tianji-self-declared-policy",
                        "authorizationVersion", "1",
                        "dependencySourceRef", "tianji-self-declared-dependencies",
                        "trustSourceRef", "tianji-self-declared-signing-key"));
    }

    private static Instant databaseMicrosNow(JdbcTemplate jdbc) {
        OffsetDateTime ts = Objects.requireNonNull(jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class));
        return ts.toInstant().truncatedTo(ChronoUnit.MICROS);
    }
}
