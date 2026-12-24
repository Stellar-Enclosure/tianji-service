package top.egon.cola.platform.tianji.process.infrastructure.task;

import org.flowable.identitylink.api.IdentityLink;
import org.flowable.task.api.Task;
import org.flowable.task.service.impl.persistence.entity.TaskEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import top.egon.cola.platform.tianji.contract.orchestration.ProcessValueTypeEnum;
import top.egon.cola.platform.tianji.process.common.error.ProcessResourceNotFoundException;
import top.egon.cola.platform.tianji.process.infrastructure.execution.ProcessCommandReceiptStore.TaskOrigin;
import top.egon.cola.platform.tianji.process.common.identity.HumanTaskContext;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;
import top.egon.cola.platform.tianji.process.infrastructure.release.ProcessModelValidator;
import top.egon.cola.platform.tianji.process.application.port.ProcessReleaseUseCase.Definition;
import top.egon.cola.platform.tianji.process.domain.release.ValidatedProcessModel;
import top.egon.cola.platform.tianji.process.domain.release.ValidatedProcessModel.Type;

import java.security.MessageDigest;
import java.time.Instant;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Controlled native facts prove mapping/version boundaries; no Flowable engine or JDBC transaction is started. */
public class HumanTaskSnapshotTest {
    private static final Instant NOW = Instant.parse("2026-10-31T00:00:00Z");
    private static final String ISSUER = "https://idp.example/20";
    private static final ProcessActor REQUESTER = ProcessActor.verified(20, ProcessActor.SubjectType.USER, "applicant", ISSUER);
    private static final ProcessActor REVIEWER = ProcessActor.verified(20, ProcessActor.SubjectType.USER, "reviewer", ISSUER);
    private final TaskEntity task = mock(TaskEntity.class);
    private final TaskOrigin origin = new TaskOrigin(REQUESTER, "start-1", "a".repeat(64), "release", "correlation", "instance", NOW);
    private final HumanTaskContext context = new HumanTaskContext(REVIEWER, "tianji.api.process.task.get", Set.of("50"), NOW.plusSeconds(30), 2, 3);
    private ValidatedProcessModel model;
    private Definition definition;
    private List<IdentityLink> links;

    @BeforeEach void setup() throws Exception {
        byte[] bytes; try (var input = getClass().getResourceAsStream("/fixtures/governed-human-task.bpmn20.xml")) { assertNotNull(input); bytes = input.readAllBytes(); }
        model = new ProcessModelValidator().validateBpmn(bytes, "humanReview");
        definition = new Definition(Type.BPMN, "humanReview", "definition-id", "deployment-id", 1, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), Map.of());
        when(task.getId()).thenReturn("task"); when(task.getTaskDefinitionKey()).thenReturn("review"); when(task.getName()).thenReturn("Review"); when(task.getProcessInstanceId()).thenReturn("instance");
        when(task.getProcessDefinitionId()).thenReturn("definition-id"); when(task.getExecutionId()).thenReturn("execution"); when(task.getTenantId()).thenReturn("20"); when(task.getCreateTime()).thenReturn(Date.from(NOW));
        when(task.getState()).thenReturn("CREATED"); when(task.getRevision()).thenReturn(1); links = List.of(group("50"), group("51"));
    }

    @Test void projection_uses_only_released_form_names_and_current_membership_without_process_variable_or_role_payload() {
        var snapshot = snapshot(); var value = snapshot.projection(context);
        assertEquals("finance", value.lane()); assertEquals("approved", value.approvalField()); assertEquals(Map.of("approved", ProcessValueTypeEnum.BOOLEAN, "comment", ProcessValueTypeEnum.STRING), value.formSchema());
        assertEquals(snapshot.version(), value.version()); assertFalse(value.assigned()); assertFalse(value.assignedToMe()); assertEquals("instance", value.scopeId());
        verify(task, never()).getProcessVariables(); verify(task, never()).getTaskLocalVariables(); assertFalse(snapshot.toString().contains("applicant"));
        var foreign = new HumanTaskContext(ProcessActor.verified(20, ProcessActor.SubjectType.USER, "reviewer", "https://other-idp.example/20"), context.resourceKey(), Set.of("50"), context.deadlineAt(), 2, 3);
        assertThrows(ProcessResourceNotFoundException.class, () -> snapshot.projection(foreign));
    }

    @Test void native_revision_prevents_aba_even_when_public_assignment_state_returns_to_the_same_values() {
        var first = snapshot(); links = List.of(links.get(1), links.getFirst()); assertEquals(first.version(), snapshot().version());
        when(task.getRevision()).thenReturn(2); var changed = snapshot(); assertNotEquals(first.version(), changed.version());
        when(task.getAssignee()).thenReturn(context.userKey()); when(task.getState()).thenReturn("CLAIMED"); when(task.getClaimTime()).thenReturn(Date.from(NOW.plusSeconds(1))); assertNotEquals(changed.version(), snapshot().version());
        when(task.getAssignee()).thenReturn(null); when(task.getState()).thenReturn("CREATED"); when(task.getClaimTime()).thenReturn(null); when(task.getRevision()).thenReturn(3);
        assertNotEquals(first.version(), snapshot().version());
    }

    @Test void native_candidates_must_identify_one_complete_pinned_lane_and_never_accept_candidate_users_or_extra_roles() {
        var first = snapshot(); links = List.of(group("60")); var manager = snapshot(); assertEquals("manager", manager.lane()); assertNotEquals(first.version(), manager.version());
        links = List.of(group("50")); assertThrows(IllegalStateException.class, this::snapshot);
        links = List.of(group("50"), group("51"), group("99")); assertThrows(IllegalStateException.class, this::snapshot);
        var user = mock(IdentityLink.class); when(user.getTaskId()).thenReturn("task"); when(user.getType()).thenReturn("candidate"); when(user.getUserId()).thenReturn("raw-user");
        links = List.of(group("50"), group("51"), user); assertThrows(IllegalStateException.class, this::snapshot);
    }

    @Test void wrong_source_tenant_definition_model_bytes_or_unmanaged_task_cannot_be_projected_as_governed_work() {
        when(task.getTenantId()).thenReturn("21"); assertThrows(IllegalStateException.class, this::snapshot); when(task.getTenantId()).thenReturn("20");
        when(task.getProcessInstanceId()).thenReturn("other"); assertThrows(IllegalStateException.class, this::snapshot); when(task.getProcessInstanceId()).thenReturn("instance");
        when(task.getTaskDefinitionKey()).thenReturn("unmanaged"); assertThrows(IllegalStateException.class, this::snapshot); when(task.getTaskDefinitionKey()).thenReturn("review");
        definition = new Definition(Type.BPMN, "humanReview", "definition-id", "deployment-id", 1, "b".repeat(64), Map.of()); assertThrows(IllegalStateException.class, this::snapshot);
        assertThrows(IllegalStateException.class, () -> new HumanTaskSnapshot(mock(Task.class), links, origin, definition, model));
    }

    @Test void case_snapshot_uses_the_case_scope_and_owner_realm_with_empty_action_form() throws Exception {
        var fixture = new CaseFixture();
        var snapshot = assertDoesNotThrow(fixture::snapshot);
        var context = caseContext("get", Set.of("7")); var value = snapshot.projection(context);
        assertEquals(top.egon.cola.platform.tianji.contract.orchestration.HumanTaskScopeTypeEnum.CASE, value.scopeType());
        assertEquals("case-1", value.scopeId()); assertEquals("governedCase", value.definitionKey());
        assertEquals("primaryTask", value.taskDefinitionKey()); assertEquals(Map.of(), value.formSchema()); assertNull(value.approvalField());
        assertEquals(fixture.provenance, snapshot.caseProvenance()); assertEquals("case-1", snapshot.origin().instanceId());
        assertEquals("parent-1", snapshot.caseProvenance().seed().parentProcessInstanceId());
        assertNotEquals(snapshot.origin().requester().issuerFingerprint(), snapshot.caseProvenance().seed().executor().issuerFingerprint());
        assertEquals(value.version(), snapshot.projection(caseContext("get", Set.of("8"))).version());
        verify(fixture.task, never()).getProcessVariables(); verify(fixture.task, never()).getTaskLocalVariables();
    }

    @Test void case_snapshot_binds_native_scope_definition_and_plan_item_and_revision() throws Exception {
        var f = new CaseFixture(); var first = assertDoesNotThrow(f::snapshot).version();
        f.revision.incrementAndGet(); assertNotEquals(first, f.snapshot().version());
        when(f.task.getScopeId()).thenReturn("foreign-case"); assertThrows(IllegalStateException.class, f::snapshot); when(f.task.getScopeId()).thenReturn("case-1");
        when(f.task.getScopeDefinitionId()).thenReturn("foreign-def"); assertThrows(IllegalStateException.class, f::snapshot); when(f.task.getScopeDefinitionId()).thenReturn("case-definition");
        when(f.task.getSubScopeId()).thenReturn(null); assertThrows(IllegalStateException.class, f::snapshot); when(f.task.getSubScopeId()).thenReturn("plan-1");
        when(f.task.getProcessInstanceId()).thenReturn("parent-1"); assertThrows(IllegalStateException.class, f::snapshot);
    }

    public static HumanTaskContext caseContext(String operation, Set<String> roles) { return new HumanTaskContext(REVIEWER, "tianji.api.process.task." + operation, roles, NOW.plusSeconds(30), 2, 3); }
    public static final class CaseFixture {
        final TaskEntity task = mock(TaskEntity.class);
        final java.util.concurrent.atomic.AtomicInteger revision = new java.util.concurrent.atomic.AtomicInteger(1);
        final java.util.concurrent.atomic.AtomicReference<String> assignee = new java.util.concurrent.atomic.AtomicReference<>();
        final top.egon.cola.platform.tianji.process.domain.release.ValidatedCaseModel model;
        final Definition definition;
        final top.egon.cola.platform.tianji.process.infrastructure.execution.CaseStartProvenanceStore.Entry provenance;
        CaseFixture() throws Exception {
            byte[] bytes; try (var input = HumanTaskSnapshotTest.class.getResourceAsStream("/fixtures/governed-case.cmmn")) { assertNotNull(input); bytes = input.readAllBytes(); }
            model = new ProcessModelValidator().validateCmmn(bytes, "governedCase");
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            definition = new Definition(Type.valueOf("CMMN"), "governedCase", "case-definition", "case-deployment", 1, hash, Map.of());
            var executor = ProcessActor.verified(20, ProcessActor.SubjectType.SERVICE, "case-service", "https://service.example/20");
            var seed = new top.egon.cola.platform.tianji.process.infrastructure.execution.CaseStartProvenanceStore.Seed("case-1", "LINKED_BPMN", "business", "correlation", "release", "governedCase", "case-definition", hash,
                    REQUESTER, "START", "parent-start", "a".repeat(64), executor, "case-start", "b".repeat(64), "source", "parent-1", "occurrence", "caseSource", "linkedProcess", "parent-definition", "c".repeat(64));
            provenance = new top.egon.cola.platform.tianji.process.infrastructure.execution.CaseStartProvenanceStore.Entry(seed, NOW);
            when(task.getId()).thenReturn("case-task"); when(task.getTaskDefinitionKey()).thenReturn("primaryTask"); when(task.getName()).thenReturn("Primary Task");
            when(task.getScopeType()).thenReturn("cmmn"); when(task.getScopeId()).thenReturn("case-1"); when(task.getScopeDefinitionId()).thenReturn("case-definition"); when(task.getSubScopeId()).thenReturn("plan-1");
            when(task.getTenantId()).thenReturn("20"); when(task.getCreateTime()).thenReturn(Date.from(NOW)); when(task.getState()).thenReturn("CREATED");
            when(task.getRevision()).thenAnswer(i -> revision.get()); when(task.getAssignee()).thenAnswer(i -> assignee.get());
        }
        List<IdentityLink> links() { return List.of(caseGroup("7"), caseGroup("8")); }
        private IdentityLink caseGroup(String role) { var link=mock(IdentityLink.class); when(link.getTaskId()).thenReturn("case-task"); when(link.getType()).thenReturn("candidate"); when(link.getGroupId()).thenReturn("role:"+role); return link; }
        HumanTaskSnapshot snapshot() { return new HumanTaskSnapshot(task, links(), provenance, definition, model); }
    }

    private HumanTaskSnapshot snapshot() { return new HumanTaskSnapshot(task, links, origin, definition, model); }
    private static IdentityLink group(String id) { var link = mock(IdentityLink.class); when(link.getTaskId()).thenReturn("task"); when(link.getType()).thenReturn("candidate"); when(link.getGroupId()).thenReturn("role:" + id); return link; }
}
