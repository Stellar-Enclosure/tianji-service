package top.egon.cola.platform.tianji.process.infrastructure.decision;

import org.flowable.bpmn.model.ImplementationType;
import org.flowable.bpmn.model.SendTask;
import org.flowable.bpmn.model.ServiceTask;
import org.flowable.bpmn.model.Task;
import org.flowable.bpmn.model.UserTask;
import org.flowable.dmn.spring.SpringDmnEngineConfiguration;
import org.flowable.engine.delegate.DelegateExecution;
import org.flowable.engine.impl.bpmn.behavior.DmnActivityBehavior;
import org.flowable.engine.impl.bpmn.behavior.TaskActivityBehavior;
import org.flowable.engine.impl.bpmn.behavior.UserTaskActivityBehavior;
import org.flowable.engine.impl.bpmn.parser.factory.DefaultActivityBehaviorFactory;
import org.flowable.engine.impl.delegate.ActivityBehavior;
import org.flowable.engine.impl.util.CommandContextUtil;
import org.flowable.spring.SpringProcessEngineConfiguration;
import top.egon.cola.platform.tianji.process.common.error.ProcessDecisionFailedException;
import top.egon.cola.platform.tianji.process.common.error.ProcessResourceNotFoundException;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationModelCompiler;
import top.egon.cola.platform.tianji.process.infrastructure.release.ProcessModelValidator;
import top.egon.cola.platform.tianji.process.infrastructure.release.ProcessReleaseService;
import top.egon.cola.platform.tianji.process.application.port.ProcessReleaseUseCase.Definition;
import top.egon.cola.platform.tianji.process.domain.release.ValidatedProcessModel.Type;
import top.egon.cola.platform.tianji.process.infrastructure.release.VerifiedProcessModels;
import top.egon.cola.platform.tianji.process.infrastructure.task.PinnedHumanTaskActivityBehavior;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/** Binds native decision execution and governed user-task assignment to the immutable process release. */
public final class PinnedDecisionActivityBehaviorFactory extends DefaultActivityBehaviorFactory {
    private static final String AUTOMATION_NAMESPACE = "urn:stellar-enclosure:tianji:automation:2";
    private static final String RULE_EXPRESSION = "${" + AutomationModelCompiler.DECISION_DELEGATE + "}";
    private final java.util.function.Supplier<top.egon.cola.platform.tianji.process.infrastructure.execution.FlowableCaseService> sourceServices;
    private final java.util.function.Supplier<top.egon.cola.platform.tianji.process.infrastructure.bridge.CaseSourceRegistry> sourceRegistries;

    public PinnedDecisionActivityBehaviorFactory() { sourceServices = null; sourceRegistries = null; }
    public PinnedDecisionActivityBehaviorFactory(java.util.function.Supplier<top.egon.cola.platform.tianji.process.infrastructure.execution.FlowableCaseService> services,
            java.util.function.Supplier<top.egon.cola.platform.tianji.process.infrastructure.bridge.CaseSourceRegistry> registries) {
        sourceServices = java.util.Objects.requireNonNull(services, "services"); sourceRegistries = java.util.Objects.requireNonNull(registries, "registries");
    }
    /** Source admission requires the installed parser factory and actual lazy collaborators, not merely this class name. */
    public static void requireCaseSourcesConfigured(SpringProcessEngineConfiguration process) {
        if (process == null || !(process.getActivityBehaviorFactory() instanceof PinnedDecisionActivityBehaviorFactory factory)
                || factory.sourceServices == null || factory.sourceRegistries == null || process.getBpmnParser() == null
                || process.getBpmnParser().getActivityBehaviorFactory() != factory) throw new IllegalStateException("Linked Case sources are not configured");
    }
    @Override public org.flowable.engine.impl.bpmn.behavior.CaseTaskActivityBehavior createCaseTaskBehavior(org.flowable.bpmn.model.CaseServiceTask task) {
        return new top.egon.cola.platform.tianji.process.infrastructure.bridge.PinnedCaseSourceActivityBehavior(task,
                sourceServices == null ? () -> null : sourceServices, sourceRegistries == null ? () -> null : sourceRegistries);
    }

    @Override
    public UserTaskActivityBehavior createUserTaskActivityBehavior(UserTask task) {
        return task.getAttributeValue("urn:stellar-enclosure:tianji:task:1", "kind") == null
                ? super.createUserTaskActivityBehavior(task) : new PinnedHumanTaskActivityBehavior(task);
    }

    @Override
    public DmnActivityBehavior createDmnActivityBehavior(ServiceTask task) {
        return new PinnedDecisionActivityBehavior(task);
    }

    @Override
    public DmnActivityBehavior createDmnActivityBehavior(SendTask task) {
        return new PinnedDecisionActivityBehavior(task);
    }

    /** Called by the automation parse hook for the compiler-owned RULE service task. */
    public static ActivityBehavior createAutomationRuleBehavior(ServiceTask task, Consumer<DelegateExecution> evaluate) {
        if (!ImplementationType.IMPLEMENTATION_TYPE_DELEGATEEXPRESSION.equals(task.getImplementationType())
                || !RULE_EXPRESSION.equals(task.getImplementation()) || !task.getId().startsWith("ta_")
                || task.getAttributeValue(AUTOMATION_NAMESPACE, "decisionKey") == null) {
            throw new IllegalArgumentException("Invalid compiled automation rule task");
        }
        return new AutomationRuleActivityBehavior(task.getId(), Objects.requireNonNull(evaluate, "evaluate"));
    }

    private static final class AutomationRuleActivityBehavior extends TaskActivityBehavior {
        private static final long serialVersionUID = 1L;
        private final String activityId;
        private final Consumer<DelegateExecution> evaluate;

        private AutomationRuleActivityBehavior(String activityId, Consumer<DelegateExecution> evaluate) {
            this.activityId = Objects.requireNonNull(activityId, "activityId");
            this.evaluate = evaluate;
        }

        @Override
        public void execute(DelegateExecution execution) {
            if (!activityId.equals(execution.getCurrentActivityId())) throw new ProcessResourceNotFoundException();
            evaluate.accept(execution);
            leave(execution);
        }
    }

    private static final class PinnedDecisionActivityBehavior extends DmnActivityBehavior {
        private static final long serialVersionUID = 1L;

        private PinnedDecisionActivityBehavior(Task task) { super(task); }

        @Override
        public void execute(DelegateExecution execution) {
            if (!(CommandContextUtil.getProcessEngineConfiguration() instanceof SpringProcessEngineConfiguration process)
                    || !(CommandContextUtil.getDmnEngineConfiguration() instanceof SpringDmnEngineConfiguration dmn)
                    || !dmn.isHistoryEnabled() || dmn.getDmnHistoryService() == null
                    || execution.getTenantId() == null || !execution.getTenantId().matches("[1-9][0-9]{0,18}")) throw unavailable();
            long tenant;
            try { tenant = Long.parseLong(execution.getTenantId()); }
            catch (NumberFormatException invalid) { throw unavailable(); }
            if (tenant <= 0 || !task.getId().equals(execution.getCurrentActivityId())) throw unavailable();

            var validator = new ProcessModelValidator();
            var release = new ProcessReleaseService(process, dmn, validator)
                    .getForProcessDefinition(tenant, execution.getProcessDefinitionId());
            Definition processBinding = release.definitions().stream().filter(item -> item.type() == Type.BPMN
                    && item.engineDefinitionId().equals(execution.getProcessDefinitionId())).findFirst().orElseThrow(PinnedDecisionActivityBehavior::unavailable);
            var models = new VerifiedProcessModels(process, dmn, validator);
            var processModel = models.runningProcess(tenant, processBinding);
            String decisionKey = processModel.decisionTasks().get(task.getId());
            if (decisionKey == null) throw unavailable();
            Definition decisionBinding = release.definitions().stream().filter(item -> item.type() == Type.DMN
                    && item.definitionKey().equals(decisionKey)).findFirst().orElseThrow(PinnedDecisionActivityBehavior::unavailable);
            var decisionModel = models.decision(tenant, decisionBinding);
            validator.validateDecisionBinding(processModel, processBinding.inputs(), decisionModel);

            Map<String, Object> inputs = new HashMap<>();
            for (String name : decisionModel.inputs().keySet()) inputs.put(name, execution.getVariable(name));
            var binding = new FlowablePinnedDecisionExecutor.Binding(tenant, decisionBinding.engineDefinitionId(),
                    decisionBinding.engineDeploymentId(), decisionBinding.engineVersion(), decisionModel);
            var reference = new FlowablePinnedDecisionExecutor.ProcessReference(execution.getProcessInstanceId(),
                    execution.getId(), task.getId());
            // Flowable flushes the decision history when the enclosing BPMN command completes.
            var result = new FlowablePinnedDecisionExecutor(dmn).evaluateForProcess(binding, inputs, reference);
            if (result.outputs().size() > 1 && result.outputs().stream().anyMatch(row -> !row.equals(result.outputs().getFirst()))) {
                throw new ProcessDecisionFailedException();
            }
            for (String output : decisionModel.outputs().keySet()) {
                execution.setVariable(output, result.outputs().isEmpty() ? null : result.outputs().getFirst().get(output));
            }
            leave(execution);
        }

        private static ProcessResourceNotFoundException unavailable() { return new ProcessResourceNotFoundException(); }
    }
}
