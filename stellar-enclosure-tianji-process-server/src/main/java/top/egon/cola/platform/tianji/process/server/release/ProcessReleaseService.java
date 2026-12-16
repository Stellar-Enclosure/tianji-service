package top.egon.cola.platform.tianji.process.server.release;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.extern.slf4j.Slf4j;
import org.flowable.cmmn.spring.SpringCmmnEngineConfiguration;
import org.flowable.dmn.api.DmnDecision;
import org.flowable.dmn.spring.SpringDmnEngineConfiguration;
import org.flowable.engine.repository.ProcessDefinition;
import org.flowable.spring.SpringProcessEngineConfiguration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import top.egon.cola.platform.tianji.process.server.identity.ProcessActor;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeSqlHelper;
import top.egon.cola.platform.tianji.process.server.decision.PinnedDecisionActivityBehaviorFactory;
import top.egon.cola.platform.tianji.process.server.ProcessApiSchemaVerifier;
import top.egon.cola.platform.tianji.process.server.worker.WorkerTopicRegistry;
import top.egon.cola.platform.tianji.process.server.worker.WorkerNativeAvailability;
import top.egon.cola.platform.tianji.process.server.bridge.FlowableAgentWaitInspector;
import top.egon.cola.platform.tianji.process.server.bridge.CaseSourceRegistry;
import top.egon.cola.platform.tianji.process.server.task.HumanTaskStorageVerifier;
import top.egon.cola.platform.tianji.process.server.task.PinnedCaseActivityBehaviorFactory;
import top.egon.cola.platform.tianji.process.server.task.HumanTaskTimerAvailability;
import top.egon.cola.platform.tianji.process.server.error.ProcessConflictException;
import top.egon.cola.platform.tianji.process.server.error.ProcessResourceNotFoundException;
import top.egon.cola.platform.tianji.process.server.release.AutomationReleaseStore.ImmutableReleaseVO;
import top.egon.cola.platform.tianji.process.server.release.AutomationReleaseStore.PreparedDescriptorVO;
import top.egon.cola.platform.tianji.process.server.release.PlatformReleaseActivationService.ProcessLink;
import top.egon.cola.platform.tianji.process.server.release.ValidatedProcessModel.Type;
import top.egon.cola.platform.tianji.process.server.release.ValidatedProcessModel.ValueType;

import javax.sql.DataSource;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;

/** Internal release transaction; callers must authorize the trusted actor before invoking it. */
@Slf4j
public final class ProcessReleaseService {
    public static final String AUTOMATION_BINDING_REF = "automationBindingRef";
    private static final Map<String, ValueType> AUTOMATION_ROOT_INPUT = Map.of(AUTOMATION_BINDING_REF, ValueType.STRING);
    private static final int MAX_AUTOMATION_MODELS = 64;
    private static final int MAX_MODELS = 16;
    private static final int MAX_BUNDLE_BYTES = 4 * 1024 * 1024;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, String>> SCHEMA = new TypeReference<>() { };
    private final SpringProcessEngineConfiguration process;
    private final SpringDmnEngineConfiguration dmn;
    private final SpringCmmnEngineConfiguration cmmn;
    private final boolean casesEnabled;
    private final CaseSourceRegistry caseSources;
    private final BooleanSupplier caseCompletionReady;
    private final boolean newCaseStartsEnabled;
    private final ProcessModelValidator validator;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate write;
    private final TransactionTemplate read;
    private final String schema;
    private final boolean decisionTasksEnabled;
    private final WorkerTopicRegistry workerTopics;
    private final boolean agentMessageWaitsEnabled;
    private final BooleanSupplier agentMaintenanceReady;
    private final boolean humanTasksEnabled;

    public ProcessReleaseService(SpringProcessEngineConfiguration process, SpringDmnEngineConfiguration dmn,
                                 ProcessModelValidator validator) {
        this(process, dmn, validator, false);
    }

    public ProcessReleaseService(SpringProcessEngineConfiguration process, SpringDmnEngineConfiguration dmn,
                                 ProcessModelValidator validator, boolean decisionTasksEnabled) {
        this(process, dmn, validator, decisionTasksEnabled, null);
    }

    public ProcessReleaseService(SpringProcessEngineConfiguration process, SpringDmnEngineConfiguration dmn,
                                 ProcessModelValidator validator, boolean decisionTasksEnabled, WorkerTopicRegistry workerTopics) {
        this(process, dmn, validator, decisionTasksEnabled, workerTopics, false);
    }

    public ProcessReleaseService(SpringProcessEngineConfiguration process, SpringDmnEngineConfiguration dmn,
                                 ProcessModelValidator validator, boolean decisionTasksEnabled, WorkerTopicRegistry workerTopics,
                                 boolean agentMessageWaitsEnabled) {
        this(process, dmn, validator, decisionTasksEnabled, workerTopics, agentMessageWaitsEnabled, () -> true);
    }

    public ProcessReleaseService(SpringProcessEngineConfiguration process, SpringDmnEngineConfiguration dmn,
                                 ProcessModelValidator validator, boolean decisionTasksEnabled, WorkerTopicRegistry workerTopics,
                                 boolean agentMessageWaitsEnabled, BooleanSupplier agentMaintenanceReady) {
        this(process, dmn, validator, decisionTasksEnabled, workerTopics, agentMessageWaitsEnabled, agentMaintenanceReady, false);
    }

    public ProcessReleaseService(SpringProcessEngineConfiguration process, SpringDmnEngineConfiguration dmn,
                                 ProcessModelValidator validator, boolean decisionTasksEnabled, WorkerTopicRegistry workerTopics,
                                 boolean agentMessageWaitsEnabled, BooleanSupplier agentMaintenanceReady, boolean humanTasksEnabled) {
        this(process, null, dmn, validator, decisionTasksEnabled, workerTopics, agentMessageWaitsEnabled, agentMaintenanceReady, humanTasksEnabled, false);
    }

    public ProcessReleaseService(SpringProcessEngineConfiguration process, SpringCmmnEngineConfiguration cmmn,
                                 SpringDmnEngineConfiguration dmn, ProcessModelValidator validator) {
        this(process, cmmn, dmn, validator, false, null, false, () -> true, false, false);
    }

    public ProcessReleaseService(SpringProcessEngineConfiguration process, SpringCmmnEngineConfiguration cmmn,
                                 SpringDmnEngineConfiguration dmn, ProcessModelValidator validator, boolean decisionTasksEnabled,
                                 WorkerTopicRegistry workerTopics, boolean agentMessageWaitsEnabled, BooleanSupplier agentMaintenanceReady,
                                 boolean humanTasksEnabled, boolean casesEnabled) {
        this(process, cmmn, dmn, validator, decisionTasksEnabled, workerTopics, agentMessageWaitsEnabled, agentMaintenanceReady,
                humanTasksEnabled, casesEnabled, null, () -> false, false);
    }

    public ProcessReleaseService(SpringProcessEngineConfiguration process, SpringCmmnEngineConfiguration cmmn,
                                 SpringDmnEngineConfiguration dmn, ProcessModelValidator validator, boolean decisionTasksEnabled,
                                 WorkerTopicRegistry workerTopics, boolean agentMessageWaitsEnabled, BooleanSupplier agentMaintenanceReady,
                                 boolean humanTasksEnabled, boolean casesEnabled, CaseSourceRegistry caseSources,
                                 BooleanSupplier caseCompletionReady, boolean newCaseStartsEnabled) {
        this.caseSources = caseSources; this.caseCompletionReady = Objects.requireNonNull(caseCompletionReady, "caseCompletionReady"); this.newCaseStartsEnabled = newCaseStartsEnabled;
        this.cmmn = cmmn; this.casesEnabled = casesEnabled;
        this.process = Objects.requireNonNull(process, "process");
        this.dmn = Objects.requireNonNull(dmn, "dmn");
        this.validator = Objects.requireNonNull(validator, "validator");
        if (!(process.getTransactionManager() instanceof DataSourceTransactionManager manager)
                || dmn.getTransactionManager() != manager || manager.getDataSource() == null
                || unwrap(process.getDataSource()) != manager.getDataSource() || unwrap(dmn.getDataSource()) != manager.getDataSource()
                || process.getRepositoryService() == null || dmn.getDmnRepositoryService() == null
                || process.getBeans() == null || !process.getBeans().isEmpty() || dmn.getBeans() == null || !dmn.getBeans().isEmpty()
                || process.getDatabaseSchema() == null || !process.getDatabaseSchema().matches("[a-z_][a-z0-9_]{0,62}")
                || !process.getDatabaseSchema().equals(dmn.getDatabaseSchema())
                || agentMessageWaitsEnabled && workerTopics == null
                || humanTasksEnabled && !(process.getActivityBehaviorFactory() instanceof PinnedDecisionActivityBehaviorFactory)
                || decisionTasksEnabled && (!(process.getActivityBehaviorFactory() instanceof PinnedDecisionActivityBehaviorFactory)
                || !dmn.isHistoryEnabled() || dmn.getDmnHistoryService() == null)) throw invalidConfiguration();
        if (casesEnabled && cmmn == null || cmmn != null && (cmmn.getTransactionManager() != manager
                || unwrap(cmmn.getDataSource()) != manager.getDataSource() || !process.getDatabaseSchema().equals(cmmn.getDatabaseSchema())
                || cmmn.getBeans() == null || !cmmn.getBeans().isEmpty() || cmmn.getCmmnRepositoryService() == null)) throw invalidConfiguration();
        if (casesEnabled) PinnedCaseActivityBehaviorFactory.requireConfigured(cmmn);
        this.decisionTasksEnabled = decisionTasksEnabled;
        this.workerTopics = workerTopics;
        this.agentMessageWaitsEnabled = agentMessageWaitsEnabled;
        this.humanTasksEnabled = humanTasksEnabled;
        this.agentMaintenanceReady = Objects.requireNonNull(agentMaintenanceReady, "agentMaintenanceReady");
        this.schema = process.getDatabaseSchema();
        if (workerTopics != null) new ProcessApiSchemaVerifier(manager.getDataSource(), schema).verifyWorker();
        if (agentMessageWaitsEnabled) new ProcessApiSchemaVerifier(manager.getDataSource(), schema).verifyAgentDispatch();
        if (agentMessageWaitsEnabled) FlowableAgentWaitInspector.requireHistory(process);
        if (humanTasksEnabled) new HumanTaskStorageVerifier(manager.getDataSource(), schema).verify();
        if (casesEnabled) new ProcessApiSchemaVerifier(manager.getDataSource(), schema).verifyCase();
        this.jdbc = new JdbcTemplate(manager.getDataSource());
        this.write = new TransactionTemplate(manager);
        this.read = new TransactionTemplate(manager);
        this.read.setReadOnly(true);
        this.read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public Release publish(ProcessActor actor, String releaseKey, List<ModelResource> resources) {
        Objects.requireNonNull(actor, "actor");
        requireReleaseKey(releaseKey);
        List<PreparedModel> models = prepare(resources, actor.tenantId());
        validateCaseSources(actor.tenantId(), releaseKey, models);
        String manifestHash = manifestHash(models.stream().map(item ->
                new ModelResource(item.type(), item.definitionKey(), item.xml(), item.inputs())).toList());
        return Objects.requireNonNull(write.execute(status -> publishInTransaction(actor, releaseKey, manifestHash, models, false)));
    }

    public Release get(ProcessActor actor, String releaseKey) {
        Objects.requireNonNull(actor, "actor");
        requireReleaseKey(releaseKey);
        return Objects.requireNonNull(read.execute(status -> loadLegacy(actor.tenantId(), releaseKey)));
    }

    /** Observe the published bundle and deployed model bytes in one owning ProcessDB snapshot. */
    Release getForActivation(ProcessActor actor, String releaseKey, ProcessLink link) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(link, "link");
        requireReleaseKey(releaseKey);
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) throw unavailable();
        return Objects.requireNonNull(read.execute(status -> {
            if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT NOT pg_catalog.pg_is_in_recovery()", Boolean.class))) {
                throw unavailable();
            }
            var release = loadLegacy(actor.tenantId(), releaseKey);
            verifyActivationBundle(actor.tenantId(), release, link);
            return release;
        }));
    }

    private void verifyActivationBundle(long tenantId, Release release, ProcessLink link) {
        var verifier = new VerifiedProcessModels(process, cmmn, dmn, validator);
        var resources = new ArrayList<ModelResource>(release.definitions().size());
        int messageWaits = 0;
        boolean exactLink = false;
        int bundleBytes = 0;
        for (var definition : release.definitions()) {
            byte[] xml;
            switch (definition.type()) {
                case BPMN -> {
                    var model = verifier.process(tenantId, definition);
                    messageWaits += model.messageWaits().size();
                    if (definition.definitionKey().equals(link.processDefinitionKey())) {
                        var worker = model.workerTasks().get(link.workerElementId());
                        exactLink = worker != null && link.topic().equals(worker.topic())
                                && link.schemaVersion().equals(worker.schemaVersion())
                                && worker.effectSafety() == ValidatedProcessModel.WorkerEffect.EXTERNAL_IDEMPOTENT
                                && model.messageWaits().values().stream().anyMatch(wait -> wait.workerElementId().equals(link.workerElementId()));
                    }
                    xml = model.xml();
                }
                case DMN -> xml = verifier.decision(tenantId, definition).xml();
                case CMMN -> xml = verifier.caseModel(tenantId, definition).xml();
                default -> throw unavailable();
            }
            bundleBytes += xml.length;
            if (bundleBytes > MAX_BUNDLE_BYTES) throw unavailable();
            resources.add(new ModelResource(definition.type(), definition.definitionKey(), xml, definition.inputs()));
        }
        if (messageWaits != 1 || !exactLink || !release.manifestSha256().equals(manifestHash(resources))) throw unavailable();
    }

    /** Read within an existing owner snapshot without marking it rollback-only for an absent release. */
    public Optional<Release> readMigrationRelease(ProcessActor actor, String releaseKey) {
        Objects.requireNonNull(actor, "actor");
        requireReleaseKey(releaseKey);
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())) {
            throw new IllegalStateException("Process migration release requires the owning snapshot");
        }
        try {
            return Optional.of(loadLegacy(actor.tenantId(), releaseKey));
        } catch (ProcessResourceNotFoundException missing) {
            return Optional.empty();
        }
    }

    public boolean usesStorage(SpringProcessEngineConfiguration engine, DataSource source,
                               DataSourceTransactionManager manager) {
        return engine == process && source != null && jdbc.getDataSource() == source && manager != null
                && read.getTransactionManager() == manager && write.getTransactionManager() == manager
                && schema.equals(engine.getDatabaseSchema());
    }

    public boolean verifiesSingleBpmnManifest(Release release, Definition binding, ValidatedProcessModel model) {
        if (release == null || binding == null || model == null || binding.type() != Type.BPMN
                || model.type() != Type.BPMN || !binding.definitionKey().equals(model.definitionKey())
                || !binding.inputs().isEmpty() || release.definitions().size() != 1
                || !release.definitions().getFirst().equals(binding)) return false;
        String digest = manifestHash(List.of(new ModelResource(Type.BPMN, binding.definitionKey(), model.xml(), binding.inputs())));
        return digest.equals(release.manifestSha256());
    }

    /** Internal lookup for an already-running Flowable instance, not a caller authorization check. */
    public Release getForProcessDefinition(long tenantId, String definitionId) {
        if (tenantId <= 0 || definitionId == null || definitionId.isBlank() || definitionId.length() > 255) throw unavailable();
        return Objects.requireNonNull(read.execute(status -> {
            List<String> keys = jdbc.query("SELECT d.release_key FROM " + table("tianji_process_release_definition")
                            + " d JOIN " + table("tianji_process_release") + " r ON r.tenant_id=d.tenant_id AND r.release_key=d.release_key "
                            + "WHERE d.tenant_id=? AND d.model_type='BPMN' AND d.engine_definition_id=? AND r.state='ACTIVE'",
                    (rs, row) -> rs.getString("release_key"), tenantId, definitionId);
            if (keys.size() != 1) throw unavailable();
            return load(tenantId, keys.getFirst(), false);
        }));
    }

    /** Use the Process database transaction that also seals the draft and stores the original receipt. */
    public void publishCompiled(@NotNull ProcessActor actor, @NotNull String releaseKey,
                                @NotNull @Valid PreparedDescriptorVO descriptor) {
        requireAutomationTransaction(true);
        requireReleaseKey(releaseKey);
        var compiled = descriptor.compiled();
        if (compiled.evidence().tenantId() != actor.tenantId()
                || !AutomationModelValidator.PROFILE.equals(compiled.evidence().profile())) throw invalid();
        List<PreparedModel> models = compiled.artifacts().values().stream().map(artifact -> {
            byte[] xml = artifact.xml();
            return switch (artifact.type()) {
                case BPMN -> new PreparedModel(Type.BPMN, artifact.definitionKey(), xml, artifact.sha256(),
                        AUTOMATION_ROOT_INPUT, null, null);
                case DMN -> new PreparedModel(Type.DMN, artifact.definitionKey(), xml, artifact.sha256(),
                        descriptor.decisionInputs(artifact.definitionKey()), null, null);
                case CMMN -> throw invalid();
            };
        }).sorted(Comparator.comparing((PreparedModel model) -> model.type().name())
                .thenComparing(PreparedModel::definitionKey)).toList();
        Release release = publishInTransaction(actor, releaseKey, compiled.compiledSha256(), models, true);
        try {
            new VerifiedProcessModels(process, cmmn, dmn, validator).automation(actor.tenantId(), compiled.evidence(),
                    compiled.source(), compiled.dependencyManifest(), release);
        } catch (ProcessResourceNotFoundException inconsistent) {
            throw invalidDeployment();
        }
    }

    /** Verify an immutable descriptor against the exact original native deployment in the owning snapshot. */
    public void requireVerifiedAutomation(@NotNull @Valid ImmutableReleaseVO descriptor) {
        verifiedAutomation(descriptor);
    }

    /** Returns the engine definitions verified against the immutable V2 release in the owning snapshot. */
    public VerifiedProcessModels.VerifiedAutomationModelsVO verifiedAutomation(@NotNull @Valid ImmutableReleaseVO descriptor) {
        requireAutomationTransaction(false);
        try {
            var release = load(descriptor.tenantId(), descriptor.releaseVersion(), false, MAX_AUTOMATION_MODELS);
            var verified = new VerifiedProcessModels(process, cmmn, dmn, validator).automation(descriptor.tenantId(),
                    descriptor.compilerVersion(), descriptor.sourceSha256(), descriptor.compiledSha256(),
                    descriptor.dependencySha256(), descriptor.source(), descriptor.dependencies(), release);
            if (!AUTOMATION_ROOT_INPUT.equals(verified.root().inputs())) throw unavailable();
            return verified;
        } catch (ProcessResourceNotFoundException inconsistent) {
            throw new IllegalStateException("Stored automation deployment evidence is unavailable");
        }
    }

    public void lockAutomationPublication(long tenantId) {
        requireAutomationTransaction(true);
        if (tenantId <= 0) throw invalid();
        PlatformReleaseTenantFence.acquireShared(jdbc, tenantId);
    }

    private void requireAutomationTransaction(boolean writing) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())
                || writing && TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalStateException("Automation release requires its owning Process transaction");
        }
    }

    private Release publishInTransaction(ProcessActor actor, String releaseKey, String manifestHash,
                                         List<PreparedModel> models, boolean automation) {
        int inserted = jdbc.update("INSERT INTO " + table("tianji_process_release") + " "
                        + "(tenant_id, release_key, state, manifest_sha256, publisher_type, publisher_id, publisher_issuer, "
                        + "org_id, dept_id, create_user_id, created_at) "
                        + "VALUES (?, ?, 'PREPARING', ?, ?, ?, ?, ?, ?, ?, clock_timestamp()) ON CONFLICT DO NOTHING",
                actor.tenantId(), releaseKey, manifestHash, actor.subjectType().name(), actor.subjectId(), actor.issuerFingerprint(),
                TianquanDataScopeContext.currentOrgId(), TianquanDataScopeContext.currentDeptId(),
                TianquanDataScopeSqlHelper.currentCreateUserId(actor.subjectId()));
        if (inserted == 0) {
            if (automation) throw conflict();
            Release existing = load(actor.tenantId(), releaseKey, true);
            if (!existing.manifestSha256().equals(manifestHash) || isAutomationRelease(actor.tenantId(), existing)) throw conflict();
            return existing;
        }
        for (PreparedModel model : models) {
            jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> { },
                    "tianji:release:" + schema + ":" + actor.tenantId() + ":" + model.type() + ":" + model.definitionKey());
        }
        for (PreparedModel model : models) {
            Definition definition = deploy(actor.tenantId(), releaseKey, model);
            jdbc.update("INSERT INTO " + table("tianji_process_release_definition") + " "
                            + "(tenant_id, release_key, model_type, definition_key, engine_definition_id, engine_deployment_id, "
                            + "engine_version, model_sha256, input_schema) VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))",
                    actor.tenantId(), releaseKey, definition.type().name(), definition.definitionKey(), definition.engineDefinitionId(),
                    definition.engineDeploymentId(), definition.engineVersion(), definition.modelSha256(), encodeSchema(definition.inputs()));
        }
        if (jdbc.update("UPDATE " + table("tianji_process_release") + " SET state='ACTIVE' "
                + "WHERE tenant_id=? AND release_key=? AND state='PREPARING'", actor.tenantId(), releaseKey) != 1) {
            throw new IllegalStateException("Process release could not be activated");
        }
        return load(actor.tenantId(), releaseKey, false, automation ? MAX_AUTOMATION_MODELS : MAX_MODELS);
    }

    private Definition deploy(long tenantId, String releaseKey, PreparedModel prepared) {
        String tenant = Long.toString(tenantId), resource = prepared.definitionKey();
        return switch (prepared.type()) {
            case BPMN -> {
                var deployment = process.getRepositoryService().createDeployment().tenantId(tenant).name("tianji:" + releaseKey)
                        .addBytes(resource + ".bpmn20.xml", prepared.xml()).deploy();
                List<ProcessDefinition> definitions = process.getRepositoryService().createProcessDefinitionQuery()
                        .deploymentId(deployment.getId()).processDefinitionTenantId(tenant).list();
                if (definitions.size() != 1 || !resource.equals(definitions.getFirst().getKey())) throw invalidDeployment();
                ProcessDefinition definition = definitions.getFirst();
                yield new Definition(Type.BPMN, resource, definition.getId(), deployment.getId(), definition.getVersion(), prepared.modelHash(), prepared.inputs());
            }
            case CMMN -> {
                requireCasePublication();
                var repository = cmmn.getCmmnRepositoryService();
                var deployment = repository.createDeployment().tenantId(tenant).name("tianji:" + releaseKey).addBytes(resource + ".cmmn", prepared.xml()).deploy();
                if (deployment == null || !nativeId(deployment.getId())) throw invalidDeployment();
                var definitions = repository.createCaseDefinitionQuery().deploymentId(deployment.getId()).caseDefinitionTenantId(tenant).listPage(0, 2);
                if (definitions.size() != 1) throw invalidDeployment();
                var definition = definitions.getFirst();
                if (!resource.equals(definition.getKey()) || !tenant.equals(definition.getTenantId()) || !deployment.getId().equals(definition.getDeploymentId())
                        || !nativeId(definition.getId()) || definition.getVersion() < 1 || !(resource + ".cmmn").equals(definition.getResourceName())) throw invalidDeployment();
                var binding = new Definition(Type.CMMN, resource, definition.getId(), deployment.getId(), definition.getVersion(), prepared.modelHash(), prepared.inputs());
                try { new VerifiedProcessModels(process, cmmn, dmn, validator).caseModel(tenantId, binding); }
                catch (ProcessResourceNotFoundException inconsistent) { throw invalidDeployment(); }
                yield binding;
            }
            case DMN -> {
                var deployment = dmn.getDmnRepositoryService().createDeployment().tenantId(tenant).name("tianji:" + releaseKey)
                        .addDmnBytes(resource + ".dmn", prepared.xml()).deploy();
                List<DmnDecision> definitions = dmn.getDmnRepositoryService().createDecisionQuery()
                        .deploymentId(deployment.getId()).decisionTenantId(tenant).list();
                if (definitions.size() != 1 || !resource.equals(definitions.getFirst().getKey())) throw invalidDeployment();
                DmnDecision definition = definitions.getFirst();
                yield new Definition(Type.DMN, resource, definition.getId(), deployment.getId(), definition.getVersion(), prepared.modelHash(), prepared.inputs());
            }
        };
    }

    private Release loadLegacy(long tenantId, String releaseKey) {
        Release release = load(tenantId, releaseKey, false, MAX_MODELS, true);
        if (isAutomationRelease(tenantId, release)) throw unavailable();
        return release;
    }

    private boolean isAutomationRelease(long tenantId, Release release) {
        var internalRoot = release.definitions().stream().filter(definition ->
                definition.type() == Type.BPMN && AUTOMATION_ROOT_INPUT.equals(definition.inputs())).findFirst();
        if (internalRoot.isEmpty()) return false;

        String extensions = AutomationReleaseStore.releaseTable(schema);
        boolean canRead = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT pg_catalog.has_table_privilege(pg_catalog.to_regclass(?)::oid,'SELECT')
                """, Boolean.class, extensions));
        if (canRead && Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM " + extensions
                + " WHERE tenant_id=? AND release_key=?)", Boolean.class, tenantId, release.releaseKey()))) return true;

        // Validate ambiguous legacy single-input definitions even during a staged migration.
        try {
            new VerifiedProcessModels(process, cmmn, dmn, validator).runningProcess(tenantId, internalRoot.get());
            return false;
        } catch (IllegalStateException | ProcessResourceNotFoundException inconsistent) {
            return true;
        }
    }

    private Release load(long tenantId, String releaseKey, boolean lock) {
        return load(tenantId, releaseKey, lock, MAX_MODELS);
    }

    private Release load(long tenantId, String releaseKey, boolean lock, int maxModels) {
        return load(tenantId, releaseKey, lock, maxModels, false);
    }

    private Release load(long tenantId, String releaseKey, boolean lock, int maxModels, boolean applyDataScope) {
        var sql = new StringBuilder("SELECT manifest_sha256, state, created_at FROM ")
                .append(table("tianji_process_release"))
                .append(" WHERE tenant_id=? AND release_key=?");
        var params = new ArrayList<Object>(List.of(tenantId, releaseKey));
        if (applyDataScope) {
            TianquanDataScopeSqlHelper.appendReadPredicate(
                    sql, params, TianquanDataScopeSqlHelper.SqlColumns.standard(""));
        }
        if (lock) {
            sql.append(" FOR UPDATE");
        }
        List<ReleaseRow> rows = jdbc.query(sql.toString(),
                (rs, row) -> new ReleaseRow(rs.getString("manifest_sha256"), rs.getString("state"),
                        rs.getTimestamp("created_at").toInstant()), params.toArray());
        if (rows.size() != 1 || !"ACTIVE".equals(rows.getFirst().state())) throw unavailable();
        List<Definition> definitions = jdbc.query("SELECT model_type, definition_key, engine_definition_id, "
                        + "engine_deployment_id, engine_version, model_sha256, input_schema::text AS input_schema FROM "
                        + table("tianji_process_release_definition")
                        + " WHERE tenant_id=? AND release_key=? ORDER BY model_type, definition_key COLLATE \"C\"",
                (rs, row) -> new Definition(Type.valueOf(rs.getString("model_type")), rs.getString("definition_key"),
                        rs.getString("engine_definition_id"), rs.getString("engine_deployment_id"), rs.getInt("engine_version"),
                        rs.getString("model_sha256"), decodeSchema(rs.getString("input_schema"))), tenantId, releaseKey);
        if (definitions.isEmpty() || definitions.size() > maxModels) throw unavailable();
        ReleaseRow row = rows.getFirst();
        return new Release(releaseKey, row.hash(), row.createdAt(), definitions);
    }

    private List<PreparedModel> prepare(List<ModelResource> resources, long tenantId) {
        if (resources == null || resources.isEmpty() || resources.size() > MAX_MODELS) throw invalid();
        List<PreparedModel> prepared = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        int size = 0;
        for (ModelResource resource : resources) {
            if (resource == null || resource.type() == null) throw invalid();
            byte[] xml = resource.xml();
            size += xml.length;
            if (size > MAX_BUNDLE_BYTES || !keys.add(resource.type().name() + ":" + resource.definitionKey())) throw invalid();
            Map<String, ValueType> inputs = checkedSchema(resource.inputs());
            ValidatedProcessModel model = null; ValidatedCaseModel caseModel = null;
            switch (resource.type()) {
                case BPMN -> model = validator.validateBpmn(xml, resource.definitionKey());
                case CMMN -> {
                    requireCasePublication();
                    if (!inputs.isEmpty()) throw invalid();
                    caseModel = validator.validateCmmn(xml, resource.definitionKey());
                }
                case DMN -> {
                    model = validator.validateDmn(xml, resource.definitionKey());
                    if (!inputs.isEmpty() && !inputs.equals(model.inputs())) throw invalid();
                    inputs = model.inputs();
                }
            }
            byte[] validated = caseModel == null ? model.xml() : caseModel.xml();
            prepared.add(new PreparedModel(resource.type(), resource.definitionKey(), validated, hash(validated), inputs, model, caseModel));
        }
        for (PreparedModel processModel : prepared) {
            if (processModel.type() != Type.BPMN) continue;
            if (!processModel.model().humanTasks().isEmpty() && !humanTasksEnabled) throw invalid();
            if (!processModel.model().humanTaskTimers().isEmpty()) HumanTaskTimerAvailability.require(process);
            PreparedModel decision = null;
            if (!processModel.model().decisionTasks().isEmpty()) {
                if (!decisionTasksEnabled) throw invalid();
                String decisionKey = processModel.model().decisionTasks().values().iterator().next();
                decision = prepared.stream().filter(item -> item.type() == Type.DMN
                        && item.definitionKey().equals(decisionKey)).findFirst().orElseThrow(ProcessReleaseService::invalid);
                validator.validateDecisionBinding(processModel.model(), processModel.inputs(), decision.model());
            }
            validator.validateHumanTaskBindings(processModel.model(), processModel.inputs(), decision == null ? null : decision.model());
            if (!processModel.model().workerTasks().isEmpty()) {
                if (workerTopics == null) throw invalid();
                WorkerNativeAvailability.require(process);
                validator.validateWorkerBindings(processModel.model(), processModel.inputs(), decision == null ? null : decision.model());
                if (processModel.model().workerTasks().values().stream().anyMatch(worker -> !workerTopics.acceptsModel(tenantId, worker))) throw invalid();
            }
            var waits = processModel.model().messageWaits();
            if (!waits.isEmpty() && !agentMessageWaitsEnabled) throw invalid();
            if (!waits.isEmpty() && !agentMaintenanceReady.getAsBoolean()) {
                throw new IllegalStateException("Agent wait publication requires running bridge maintenance");
            }
            for (var wait : waits.values()) {
                if (wait.statusVariable() == null || workerTopics == null || !workerTopics.isInternalAgentDispatch(tenantId,
                        processModel.model().workerTasks().get(wait.workerElementId()))) throw invalid();
            }
            for (var entry : processModel.model().workerTasks().entrySet()) {
                if (workerTopics.isInternalAgentDispatch(tenantId, entry.getValue())
                        && (!agentMessageWaitsEnabled || waits.values().stream().noneMatch(wait -> wait.workerElementId().equals(entry.getKey())))) throw invalid();
            }
        }
        prepared.sort(Comparator.comparing((PreparedModel item) -> item.type().name())
                .thenComparing(item -> item.definitionKey()));
        return List.copyOf(prepared);
    }

    private void validateCaseSources(long tenantId, String releaseKey, List<PreparedModel> models) {
        if (models.stream().noneMatch(value -> value.type() == Type.BPMN && !value.model().caseSources().isEmpty())) return;
        if (!casesEnabled || !newCaseStartsEnabled || caseSources == null || !caseCompletionReady.getAsBoolean()) throw invalid();
        PinnedDecisionActivityBehaviorFactory.requireCaseSourcesConfigured(process);
        FlowableAgentWaitInspector.requireHistory(process);
        for (var parent : models) {
            if (parent.type() != Type.BPMN) continue;
            for (var source : parent.model().caseSources().entrySet()) {
                var child = models.stream().filter(value -> value.type() == Type.CMMN && value.definitionKey().equals(source.getValue().caseDefinitionKey()))
                        .findFirst().orElseThrow(ProcessReleaseService::invalid);
                var binding = new CaseSourceRegistry.BindingKey(tenantId, releaseKey, parent.definitionKey(), parent.modelHash(), source.getKey(), child.definitionKey(), child.modelHash());
                var registration = caseSources.require(binding);
                if (registration == null || !caseSources.current(registration)) throw invalid();
            }
        }
    }

    private void requireCasePublication() {
        if (!casesEnabled || !humanTasksEnabled || cmmn == null) throw invalid();
        PinnedCaseActivityBehaviorFactory.requireConfigured(cmmn);
    }

    /** Frames validated model bytes and effective schemas identically for publication and offline verification. */
    static String manifestHash(List<ModelResource> models) {
        var ordered = models.stream().sorted(Comparator.comparing((ModelResource item) -> item.type().name())
                .thenComparing(ModelResource::definitionKey)).toList();
        MessageDigest digest = sha256();
        try (DataOutputStream output = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
            output.writeInt(ordered.size());
            for (ModelResource item : ordered) {
                writeField(output, item.type().name().getBytes(StandardCharsets.UTF_8));
                writeField(output, item.definitionKey().getBytes(StandardCharsets.UTF_8));
                writeField(output, item.xml());
                Map<String, ValueType> sorted = new TreeMap<>(item.inputs());
                output.writeInt(sorted.size());
                for (var entry : sorted.entrySet()) {
                    writeField(output, entry.getKey().getBytes(StandardCharsets.UTF_8));
                    writeField(output, entry.getValue().name().getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Process release digest could not be calculated");
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void writeField(DataOutputStream output, byte[] bytes) throws IOException {
        output.writeInt(bytes.length);
        output.write(bytes);
    }

    private static String hash(byte[] value) { return HexFormat.of().formatHex(sha256().digest(value)); }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException("SHA-256 is unavailable"); }
    }

    private static Map<String, ValueType> checkedSchema(Map<String, ValueType> schema) {
        if (schema == null || schema.size() > 16) throw invalid();
        Map<String, ValueType> checked = new TreeMap<>();
        schema.forEach((key, value) -> {
            ProcessModelValidator.validateVariable(key);
            if (value == null) throw invalid();
            checked.put(key, value);
        });
        return Map.copyOf(checked);
    }

    private static String encodeSchema(Map<String, ValueType> schema) {
        try { return MAPPER.writeValueAsString(new TreeMap<>(schema)); }
        catch (JsonProcessingException failure) { throw invalid(); }
    }

    private static Map<String, ValueType> decodeSchema(String json) {
        try {
            Map<String, String> raw = MAPPER.readValue(json, SCHEMA);
            Map<String, ValueType> result = new TreeMap<>();
            raw.forEach((key, value) -> result.put(key, ValueType.valueOf(value)));
            return checkedSchema(result);
        } catch (JsonProcessingException | RuntimeException failure) {
            throw unavailable();
        }
    }

    private String table(String name) { return '"' + schema + "\"." + name; }
    private static DataSource unwrap(DataSource source) {
        return source instanceof TransactionAwareDataSourceProxy proxy ? proxy.getTargetDataSource() : source;
    }
    private static void requireReleaseKey(String value) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")) throw invalid();
    }
    private static boolean nativeId(String value) {
        if (value == null || value.isBlank() || value.length() > 255 || !value.equals(value.trim())) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 32 || c == 127 || Character.isLowSurrogate(c) || Character.isHighSurrogate(c)
                    && (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(++i)))) return false;
        }
        return true;
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Process release request is invalid"); }
    private static ProcessResourceNotFoundException unavailable() { return new ProcessResourceNotFoundException(); }
    private static ProcessConflictException conflict() { return new ProcessConflictException(); }
    private static IllegalStateException invalidDeployment() { return new IllegalStateException("Process model deployment is inconsistent"); }
    private static IllegalArgumentException invalidConfiguration() {
        return new IllegalArgumentException("Process release requires isolated engines and a shared JDBC transaction manager");
    }

    public record ModelResource(Type type, String definitionKey, byte[] xml, Map<String, ValueType> inputs) {
        public ModelResource {
            if (type == null || definitionKey == null || xml == null || xml.length == 0
                    || xml.length > SafeModelXml.MAX_BYTES || inputs == null) throw invalid();
            xml = xml.clone();
            inputs = checkedSchema(inputs);
        }
        @Override public byte[] xml() { return xml.clone(); }
    }

    public record Definition(Type type, String definitionKey, String engineDefinitionId, String engineDeploymentId,
                             int engineVersion, String modelSha256, Map<String, ValueType> inputs) {
        public Definition { inputs = Map.copyOf(inputs); }
    }

    public record Release(String releaseKey, String manifestSha256, Instant createdAt, List<Definition> definitions) {
        public Release { definitions = List.copyOf(definitions); }
    }

    private record PreparedModel(Type type, String definitionKey, byte[] xml, String modelHash, Map<String, ValueType> inputs,
                                 ValidatedProcessModel model, ValidatedCaseModel caseModel) {
        private PreparedModel {
            xml = xml.clone(); inputs = Map.copyOf(inputs);
            boolean valid = switch (type) {
                case CMMN -> caseModel != null && model == null;
                case DMN -> caseModel == null;
                case BPMN -> caseModel == null && (model != null || AUTOMATION_ROOT_INPUT.equals(inputs));
            };
            if (!valid) throw invalid();
        }
        @Override public byte[] xml() { return xml.clone(); }
    }
    private record ReleaseRow(String hash, String state, Instant createdAt) { }
}
