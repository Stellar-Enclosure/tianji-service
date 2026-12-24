package top.egon.cola.platform.tianji.process.infrastructure.release.taxonomy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.BindProcessDefinitionClassificationCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.CreateProcessGroupCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.CreateProcessTypeCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessDefinitionClassificationDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessGroupDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessTypeDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.UpdateProcessGroupCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.UpdateProcessTypeCommand;
import top.egon.cola.platform.tianji.process.infrastructure.server.ProcessApiSchemaVerifier;
import top.egon.cola.platform.tianji.process.common.error.ProcessConflictException;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProcessTaxonomyServiceTest {
    private static final ProcessActor ACTOR = ProcessActor.verified(20L, ProcessActor.SubjectType.USER, "editor", "https://idp.test/main");
    private static final Instant NOW = Instant.parse("2026-12-15T01:40:00.123456Z");

    private final ProcessTaxonomyStore store = mock(ProcessTaxonomyStore.class);
    private final ProcessApiSchemaVerifier verifier = mock(ProcessApiSchemaVerifier.class);
    private final MockEnvironment environment = new MockEnvironment().withProperty("stellar.tianji.process.automation.enabled", "true");
    private ProcessTaxonomyService service;

    @BeforeEach
    void setUp() {
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        service = new ProcessTaxonomyService(store, verifier, new TransactionTemplate(txManager), environment);
        when(store.now()).thenReturn(NOW);
    }

    @Test
    void creates_group_and_type_with_auto_generated_codes_and_idempotent_command_replay() {
        when(store.findGroupByCommand(20L, "cmd-g1")).thenReturn(Optional.empty());
        when(store.nextGroupSortOrder(20L)).thenReturn(10);
        when(store.insertGroup(eq(20L), anyString(), eq("财务流程"), eq("报销与付款"), eq(10), eq("cmd-g1"), eq(NOW)))
                .thenAnswer(call -> new ProcessTaxonomyStore.GroupRow(
                        call.getArgument(1), "财务流程", "报销与付款", 10, true, "cmd-g1", NOW, NOW));
        when(store.groupProjection(eq(20L), any())).thenAnswer(call -> {
            ProcessTaxonomyStore.GroupRow row = call.getArgument(1);
            return ProcessGroupDTO.builder().groupCode(row.groupCode()).name(row.name()).description(row.description())
                    .builtIn(false).enabled(true).definitionCount(0).createdAt(NOW).updatedAt(NOW).types(List.of()).build();
        });

        var group = service.createGroup(ACTOR, new CreateProcessGroupCommand("  财务流程  ", " 报销与付款 ", "cmd-g1"));
        assertTrue(group.getGroupCode().startsWith("pg-"));
        assertEquals("财务流程", group.getName());
        assertEquals("报销与付款", group.getDescription());
        verify(verifier, times(1)).verifyTaxonomyV16();
        verify(store).ensureDefaultTaxonomy(20L, NOW);

        // Conflicting replay with same commandId but different name throws conflict
        when(store.findGroupByCommand(20L, "cmd-g1")).thenReturn(Optional.of(
                new ProcessTaxonomyStore.GroupRow(group.getGroupCode(), "财务流程", "报销与付款", 10, true, "cmd-g1", NOW, NOW)));
        assertThrows(ProcessConflictException.class,
                () -> service.createGroup(ACTOR, new CreateProcessGroupCommand("人事流程", "报销与付款", "cmd-g1")));

        // Create type under the generated group
        when(store.findTypeByCommand(20L, "cmd-t1")).thenReturn(Optional.empty());
        when(store.findGroup(20L, group.getGroupCode())).thenReturn(Optional.of(
                new ProcessTaxonomyStore.GroupRow(group.getGroupCode(), "财务流程", "报销与付款", 10, true, "cmd-g1", NOW, NOW)));
        when(store.nextTypeSortOrder(20L, group.getGroupCode())).thenReturn(10);
        when(store.insertType(eq(20L), anyString(), eq(group.getGroupCode()), eq("差旅报销"), eq(null), anyInt(), eq("cmd-t1"), eq(NOW)))
                .thenAnswer(call -> new ProcessTaxonomyStore.TypeRow(
                        call.getArgument(1), group.getGroupCode(), "差旅报销", null, 10, true, "cmd-t1", NOW, NOW));
        when(store.typeProjection(eq(20L), any())).thenAnswer(call -> {
            ProcessTaxonomyStore.TypeRow row = call.getArgument(1);
            return ProcessTypeDTO.builder().typeCode(row.typeCode()).groupCode(row.groupCode()).name(row.name())
                    .description(null).builtIn(false).enabled(true).definitionCount(0).createdAt(NOW).updatedAt(NOW).build();
        });

        var type = service.createType(ACTOR, group.getGroupCode(), new CreateProcessTypeCommand(" 差旅报销 ", "   ", "cmd-t1"));
        assertTrue(type.getTypeCode().startsWith("pt-"));
        assertEquals(group.getGroupCode(), type.getGroupCode());
        assertEquals("差旅报销", type.getName());
    }

    @Test
    void protects_built_in_defaults_and_gates_writes_behind_automation_admission() {
        assertThrows(IllegalArgumentException.class,
                () -> service.updateGroup(ACTOR, ProcessTaxonomyStore.DEFAULT_GROUP_CODE,
                        new UpdateProcessGroupCommand("默认分组", null, false, "cmd-disable-default")));
        assertThrows(IllegalArgumentException.class,
                () -> service.updateType(ACTOR, ProcessTaxonomyStore.DEFAULT_GROUP_CODE, ProcessTaxonomyStore.DEFAULT_TYPE_CODE,
                        new UpdateProcessTypeCommand("未分类", null, false, "cmd-disable-type")));

        var expectedBinding = ProcessDefinitionClassificationDTO.builder()
                .definitionKey("travel_claim").groupCode("pg-default").groupName("默认分组")
                .typeCode("pt-uncategorized").typeName("未分类").builtInFallback(false).updatedAt(NOW).build();
        when(store.upsertClassification(20L, "travel_claim", "pg-default", "pt-uncategorized", "cmd-bind", NOW))
                .thenReturn(expectedBinding);
        assertEquals(expectedBinding, service.bindClassification(ACTOR, "travel_claim",
                new BindProcessDefinitionClassificationCommand("pg-default", "pt-uncategorized", "cmd-bind")));

        environment.setProperty("stellar.tianji.process.automation.enabled", "false");
        assertThrows(AccessDeniedException.class,
                () -> service.createGroup(ACTOR, new CreateProcessGroupCommand("新分组", null, "cmd-closed")));
    }
}
