package top.egon.cola.platform.tianji.process.infrastructure.execution;


import top.egon.cola.platform.tianji.process.domain.execution.CaseQueryService;
import org.flowable.cmmn.spring.SpringCmmnEngineConfiguration;
import org.flowable.dmn.spring.SpringDmnEngineConfiguration;
import org.flowable.spring.SpringProcessEngineConfiguration;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import top.egon.cola.platform.tianji.contract.orchestration.CaseInstanceDTO;
import top.egon.cola.platform.tianji.contract.orchestration.CaseInstanceQuery;
import top.egon.cola.platform.tianji.process.common.error.ProcessResourceNotFoundException;
import top.egon.cola.platform.tianji.process.common.identity.CaseContext;
import top.egon.cola.platform.tianji.process.infrastructure.release.ProcessModelValidator;
import top.egon.cola.platform.tianji.process.infrastructure.release.ProcessReleaseService;
import top.egon.cola.platform.tianji.process.domain.release.ValidatedCaseModel;
import top.egon.cola.platform.tianji.process.domain.release.ValidatedProcessModel.Type;
import top.egon.cola.platform.tianji.process.infrastructure.release.VerifiedProcessModels;

import java.util.Objects;

/** A bounded repeatable-read Case projection; the independent query mode never advertises write actions. */
public final class FlowableCaseQueryService implements CaseQueryService {
    private final CaseStartProvenanceStore provenance;
    private final ProcessReleaseService releases;
    private final VerifiedProcessModels models;
    private final CaseNativeAccess nativeAccess;
    private final TransactionTemplate read;
    private final boolean advertiseActions;

    public FlowableCaseQueryService(SpringProcessEngineConfiguration process, SpringCmmnEngineConfiguration cmmn,
            SpringDmnEngineConfiguration dmn, ProcessModelValidator validator, CaseStartProvenanceStore provenance) {
        this(manager(cmmn), provenance, new ProcessReleaseService(process, cmmn, dmn, validator),
                new VerifiedProcessModels(process, cmmn, dmn, validator),
                new CaseNativeAccess(manager(cmmn).getDataSource(), cmmn), false);
    }

    public FlowableCaseQueryService(DataSourceTransactionManager manager, CaseStartProvenanceStore provenance,
            ProcessReleaseService releases, VerifiedProcessModels models, CaseNativeAccess nativeAccess,
            boolean advertiseActions) {
        this.provenance = Objects.requireNonNull(provenance, "provenance");
        if (!provenance.usesDataSource(manager.getDataSource())) {
            throw new IllegalStateException("Case query requires the owning JDBC data source");
        }
        this.releases = Objects.requireNonNull(releases, "releases");
        this.models = Objects.requireNonNull(models, "models");
        this.nativeAccess = Objects.requireNonNull(nativeAccess, "nativeAccess");
        this.advertiseActions = advertiseActions;
        this.read = new TransactionTemplate(manager);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        read.setTimeout(10);
    }

    @Override
    public CaseInstanceDTO get(CaseContext context, CaseInstanceQuery query) {
        context.requireResource("tianji.api.process.case.get");
        Objects.requireNonNull(query, "query");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Case service must own its short transaction");
        }
        return Objects.requireNonNull(read.execute(status -> {
            nativeAccess.current(context);
            var origin = provenance.find(context.actor().tenantId(), query.caseInstanceId())
                    .orElseThrow(ProcessResourceNotFoundException::new);
            var model = model(origin);
            CaseSnapshot.requireRead(context, origin, model);
            var result = new CaseSnapshot(origin, model, nativeAccess.observe(origin)).projection(context, advertiseActions);
            nativeAccess.current(context);
            return result;
        }));
    }

    ValidatedCaseModel model(CaseStartProvenanceStore.Entry origin) {
        var seed = origin.seed();
        var binding = releases.get(seed.owner(), seed.releaseKey()).definitions().stream()
                .filter(value -> value.type() == Type.CMMN && value.definitionKey().equals(seed.caseDefinitionKey()))
                .findFirst().orElseThrow(FlowableCaseQueryService::unavailable);
        if (!binding.engineDefinitionId().equals(seed.caseEngineDefinitionId())
                || !binding.modelSha256().equals(seed.caseModelSha256())) throw unavailable();
        var model = models.caseModel(seed.owner().tenantId(), binding);
        if (model == null) throw unavailable();
        return model;
    }

    private static DataSourceTransactionManager manager(SpringCmmnEngineConfiguration cmmn) {
        if (cmmn == null || !(cmmn.getTransactionManager() instanceof DataSourceTransactionManager manager)
                || manager.getDataSource() == null) throw unavailable();
        return manager;
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("Case state or released source is unavailable");
    }
}
