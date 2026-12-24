package top.egon.cola.platform.tianji.process.infrastructure.release;


import top.egon.cola.platform.tianji.process.domain.release.AutomationAdmissionQuery;
import org.junit.jupiter.api.Test;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AgentTaskBindingVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AgentTaskBindingVO.TemplateRefVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AutomationModelSourceVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AutomationModelSourceVO.ModelSourceVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AutomationNodeBindingVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AutomationNodeBindingVO.CapabilityRefVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AutomationNodeBindingVO.HumanBindingVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.NodePolicyVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.NodePolicyVO.PolicyActionVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.NodePolicyVO.RetryPolicyVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.ProcessSchemaVO;
import top.egon.cola.platform.tianji.contract.orchestration.WorkerEffectSafetyEnum;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;
import top.egon.cola.platform.tianji.process.domain.release.AutomationAdmissionQuery.Purpose;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationReleaseStore.ImmutableReleaseVO;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SelfDeclaredAutomationDependenciesTest {
    private static final ProcessActor ACTOR = ProcessActor.verified(
            119667689788309504L,
            ProcessActor.SubjectType.USER,
            "admin",
            "https://tianquan.stellar.internal/session");

    @Test
    public void validatesAndCompilesVisualDesignerAgentHumanAndServiceNodesWhenEnabled() {
        ProcessSchemaVO empty = ProcessSchemaVO.fromWire(Map.of(
                "type", "object",
                "properties", Map.of(),
                "required", List.of(),
                "additionalProperties", false));
        ProcessSchemaVO humanResult = ProcessSchemaVO.fromWire(Map.of(
                "type", "object",
                "properties", Map.of("approved", Map.of("type", "boolean")),
                "required", List.of("approved"),
                "additionalProperties", false));
        String emptySha = AutomationModelValidator.schemaSha256(empty);

        PolicyActionVO endAction = new PolicyActionVO("END", null);
        NodePolicyVO policy = new NodePolicyVO(
                Duration.ofMinutes(5),
                Duration.ofMinutes(1),
                Duration.ofSeconds(30),
                endAction,
                endAction,
                endAction,
                new RetryPolicyVO(2, Duration.ofSeconds(5), List.of("WORKER_TRANSIENT")),
                "BEST_EFFORT_STOP",
                "WAIT_RECOVERY");

        TemplateRefVO agentTpl = new TemplateRefVO("assistant_template", 1, "0".repeat(64));
        AutomationNodeBindingVO agentBinding = new AutomationNodeBindingVO(
                "agent_task_1",
                "AGENT",
                empty,
                empty,
                List.of(),
                List.of(),
                policy,
                null,
                null,
                new AgentTaskBindingVO(agentTpl, List.of(agentTpl), empty, Map.of(), List.of(), null),
                null,
                null,
                null);

        AutomationNodeBindingVO humanBinding = new AutomationNodeBindingVO(
                "human_task_1",
                "HUMAN",
                empty,
                humanResult,
                List.of(),
                List.of(),
                policy,
                null,
                null,
                null,
                new HumanBindingVO("approver_group_default", humanResult, Duration.ofMinutes(4)),
                null,
                null);

        AutomationNodeBindingVO serviceBinding = new AutomationNodeBindingVO(
                "service_task_1",
                "SERVICE",
                empty,
                empty,
                List.of(),
                List.of(),
                policy,
                new CapabilityRefVO("service_capability_v1", 1, emptySha, emptySha, WorkerEffectSafetyEnum.EXTERNAL_IDEMPOTENT),
                null,
                null,
                null,
                null,
                null);

        String xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL" id="defs_test101" targetNamespace="https://stellar.egon.top/tianji/bpmn">
                  <process id="test101" name="test101" isExecutable="true">
                    <startEvent id="start" name="开始"/>
                    <serviceTask id="agent_task_1" name="Agent 智能任务 1"/>
                    <userTask id="human_task_1" name="人工审批任务 1"/>
                    <serviceTask id="service_task_1" name="服务调用任务 1"/>
                    <endEvent id="end" name="结束"/>
                    <sequenceFlow id="f1" sourceRef="start" targetRef="agent_task_1"/>
                    <sequenceFlow id="f2" sourceRef="agent_task_1" targetRef="human_task_1"/>
                    <sequenceFlow id="f3" sourceRef="human_task_1" targetRef="service_task_1"/>
                    <sequenceFlow id="f4" sourceRef="service_task_1" targetRef="end"/>
                  </process>
                </definitions>
                """;

        AutomationModelSourceVO source = new AutomationModelSourceVO(
                "AUTOMATION_V2",
                List.of(new ModelSourceVO("BPMN", "test101", xml)),
                empty,
                empty,
                List.of(agentBinding, humanBinding, serviceBinding),
                List.of());

        var disabledSnapshot = SelfDeclaredAutomationDependencies.resolveSnapshot(ACTOR, source, Map.of(), false);
        assertTrue(disabledSnapshot.templates().isEmpty());
        assertTrue(disabledSnapshot.workers().isEmpty());
        assertTrue(disabledSnapshot.humanCandidateDigests().isEmpty());

        var enabledSnapshot = SelfDeclaredAutomationDependencies.resolveSnapshot(ACTOR, source, Map.of(), true);
        var validated = new AutomationModelValidator().validate(source, enabledSnapshot);
        var compiled = new AutomationModelCompiler().compile(validated);
        assertNotNull(compiled);
        assertEquals("test101", compiled.evidence().rootDefinitionKey());
        assertTrue(compiled.artifacts().containsKey("test101.bpmn20.xml"));

        Instant createdAt = Instant.parse("2026-12-15T07:00:00.123456Z");
        Instant observeNow = createdAt.plusMillis(150).truncatedTo(ChronoUnit.MICROS);
        Instant commitNow = observeNow.plusMillis(25).truncatedTo(ChronoUnit.MICROS);

        var release = new ImmutableReleaseVO(
                ACTOR.tenantId(),
                "1",
                "test101",
                source,
                compiled.sourceSha256(),
                compiled.evidence().compilerVersion(),
                compiled.compiledSha256(),
                createdAt,
                "draft-test101",
                2L,
                "a".repeat(64),
                compiled.dependencyManifest(),
                compiled.dependencySha256());

        String commandId = "act-test101-1";
        String requestSha = AutomationAdmissionQuery.activationRequestSha256(ACTOR, "test101", "1", 0L, commandId);
        var query = AutomationAdmissionQuery.activation(
                Purpose.ACTIVATE,
                ACTOR,
                "test101",
                "1",
                commandId,
                requestSha,
                0L,
                release.sourceSha256(),
                release.compiledSha256(),
                release.dependencySha256());

        var selfDeclared = new SelfDeclaredAutomationDependencies();
        AutomationReleaseStore.DependencyResolver resolver =
                (actor, src) -> SelfDeclaredAutomationDependencies.resolveSnapshot(actor, src, Map.of(), true);

        var proof = selfDeclared.buildAdmissionProof(query, release, resolver, observeNow);
        var observation = selfDeclared.observeTrustAt(query, release, resolver);

        assertDoesNotThrow(() -> {
            AutomationReleaseTrustVerifier.verify(release, query, proof, observation);
            proof.requireCurrent(query.sha256(), commitNow);
            AutomationReleaseTrustVerifier.requireWindow(proof, observation, commitNow);
        });
    }
}
