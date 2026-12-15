package top.egon.cola.platform.tianji.process.server.api;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson2.autoconfigure.Jackson2AutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import top.egon.cola.component.outbox.autoconfigure.OutboxInfrastructure;
import top.egon.cola.component.outbox.autoconfigure.TransactionalOutboxProperties;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.ProcessDraftPageDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.BindProcessDefinitionClassificationCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.CreateProcessGroupCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.CreateProcessTypeCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessDefinitionClassificationDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessGroupDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessTaxonomyTreeDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessTypeDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.UpdateProcessGroupCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.UpdateProcessTypeCommand;
import top.egon.cola.platform.tianji.process.server.ProcessStorageConfiguration;
import top.egon.cola.platform.tianji.process.server.identity.ProcessActor;
import top.egon.cola.platform.tianji.process.server.release.draft.ProcessDraftService;
import top.egon.cola.platform.tianji.process.server.release.taxonomy.ProcessTaxonomyService;
import top.egon.cola.platform.tianji.process.server.security.TianjiProcessAccess;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.List;

import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ProcessTaxonomyControllerTest {
    private static final ProcessActor OWNER = ProcessActor.verified(20, ProcessActor.SubjectType.USER, "editor", "https://idp.test/main");
    private static final Instant NOW = Instant.parse("2026-12-15T01:30:00.123456Z");

    @Test
    void taxonomy_routes_and_draft_taxonomy_filters_preserve_jackson2_iso_utc_and_closed_shapes() {
        var access = mock(TianjiProcessAccess.class);
        var taxonomy = mock(ProcessTaxonomyService.class);
        var drafts = mock(ProcessDraftService.class);
        when(access.require(anyString())).thenReturn(OWNER);

        var source = mock(DataSource.class);
        var manager = new DataSourceTransactionManager(source);
        var infrastructure = new OutboxInfrastructure(source, "source", manager, "manager");
        var outboxProperties = new TransactionalOutboxProperties();
        outboxProperties.getStorage().getJdbc().setSchema("tianji_process");

        var createdType = ProcessTypeDTO.builder()
                .typeCode("pt-expense").groupCode("pg-finance").name("费用报销")
                .description(null).builtIn(false).enabled(true).definitionCount(1)
                .createdAt(NOW).updatedAt(NOW).build();
        var createdGroup = ProcessGroupDTO.builder()
                .groupCode("pg-finance").name("财务流程").description(null)
                .builtIn(false).enabled(true).definitionCount(1)
                .createdAt(NOW).updatedAt(NOW).types(List.of(createdType)).build();
        var classification = ProcessDefinitionClassificationDTO.builder()
                .definitionKey("expense_claim").groupCode("pg-finance").groupName("财务流程")
                .typeCode("pt-expense").typeName("费用报销").builtInFallback(false).updatedAt(NOW).build();
        var tree = ProcessTaxonomyTreeDTO.builder()
                .observedAt(NOW).groups(List.of(createdGroup)).definitions(List.of(classification)).build();

        when(taxonomy.tree(OWNER)).thenReturn(tree);
        when(taxonomy.createGroup(eq(OWNER), any(CreateProcessGroupCommand.class))).thenReturn(createdGroup);
        when(taxonomy.updateGroup(eq(OWNER), eq("pg-finance"), any(UpdateProcessGroupCommand.class))).thenReturn(createdGroup);
        when(taxonomy.createType(eq(OWNER), eq("pg-finance"), any(CreateProcessTypeCommand.class))).thenReturn(createdType);
        when(taxonomy.updateType(eq(OWNER), eq("pg-finance"), eq("pt-expense"), any(UpdateProcessTypeCommand.class))).thenReturn(createdType);
        when(taxonomy.getClassification(OWNER, "expense_claim")).thenReturn(classification);
        when(taxonomy.bindClassification(eq(OWNER), eq("expense_claim"), any(BindProcessDefinitionClassificationCommand.class)))
                .thenReturn(classification);
        when(drafts.list(OWNER, null, "EDITING", "pg-finance", "pt-expense", 20, null, null))
                .thenReturn(new ProcessDraftPageDTO(NOW, List.of(), null));

        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        Jackson2AutoConfiguration.class,
                        HttpMessageConvertersAutoConfiguration.class,
                        WebMvcAutoConfiguration.class))
                .withUserConfiguration(
                        ProcessStorageConfiguration.class,
                        ProcessTaxonomyController.class,
                        ProcessDraftController.class,
                        ProcessApiErrors.class,
                        ProcessRequestBodyAdvice.class)
                .withBean(OutboxInfrastructure.class, () -> infrastructure)
                .withBean(TransactionalOutboxProperties.class, () -> outboxProperties)
                .withBean("tianjiProcessAccess", TianjiProcessAccess.class, () -> access)
                .withBean("processTaxonomyService", ProcessTaxonomyService.class, () -> taxonomy)
                .withBean("processDraftService", ProcessDraftService.class, () -> drafts)
                .withPropertyValues(
                        "spring.http.converters.preferred-json-mapper=jackson2",
                        "spring.http.codecs.preferred-json-mapper=jackson2",
                        "stellar.tianji.process.api.enabled=true",
                        "flowable.database-schema-update=false",
                        "flowable.database-schema=tianji_process",
                        "spring.sql.init.mode=never",
                        "spring.flyway.enabled=false",
                        "egon.cola.component.transactional-outbox.storage.type=JDBC",
                        "egon.cola.component.transactional-outbox.storage.jdbc.schema=tianji_process")
                .run(context -> {
                    assertNull(context.getStartupFailure(), () -> String.valueOf(context.getStartupFailure()));
                    var mvc = MockMvcBuilders.webAppContextSetup(context.getSourceApplicationContext()).build();

                    mvc.perform(get(ProcessTaxonomyController.GROUPS_PATH))
                            .andExpect(status().isOk())
                            .andExpect(header().string("Cache-Control", "no-store"))
                            .andExpect(jsonPath("$.observedAt", is("2026-12-15T01:30:00.123456Z")))
                            .andExpect(jsonPath("$.groups[0].groupCode", is("pg-finance")))
                            .andExpect(jsonPath("$.groups[0].description").value(nullValue()))
                            .andExpect(jsonPath("$.groups[0].types[0].typeCode", is("pt-expense")))
                            .andExpect(jsonPath("$.definitions[0].definitionKey", is("expense_claim")));

                    mvc.perform(post(ProcessTaxonomyController.GROUPS_PATH)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"name\":\"财务流程\",\"description\":null,\"commandId\":\"grp-1\"}"))
                            .andExpect(status().isOk())
                            .andExpect(header().string("Cache-Control", "no-store"))
                            .andExpect(jsonPath("$.groupCode", is("pg-finance")))
                            .andExpect(jsonPath("$.createdAt", is("2026-12-15T01:30:00.123456Z")));

                    mvc.perform(put("/api/tianji/v2/process-groups/pg-finance")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"name\":\"财务流程\",\"description\":null,\"enabled\":true,\"commandId\":\"grp-u1\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.name", is("财务流程")));

                    mvc.perform(post("/api/tianji/v2/process-groups/pg-finance/types")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"name\":\"费用报销\",\"commandId\":\"typ-1\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.typeCode", is("pt-expense")));

                    mvc.perform(put("/api/tianji/v2/process-groups/pg-finance/types/pt-expense")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"name\":\"费用报销\",\"enabled\":true,\"commandId\":\"typ-u1\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.typeCode", is("pt-expense")));

                    mvc.perform(get("/api/tianji/v2/process-definitions/expense_claim/classification"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.groupCode", is("pg-finance")))
                            .andExpect(jsonPath("$.typeCode", is("pt-expense")));

                    mvc.perform(put("/api/tianji/v2/process-definitions/expense_claim/classification")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"groupCode\":\"pg-finance\",\"typeCode\":\"pt-expense\",\"commandId\":\"bind-1\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.builtInFallback", is(false)));

                    mvc.perform(get(ProcessDraftController.LIST_PATH)
                                    .param("state", "EDITING")
                                    .param("groupCode", "pg-finance")
                                    .param("typeCode", "pt-expense")
                                    .param("limit", "20"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.observedAt", is("2026-12-15T01:30:00.123456Z")));

                    verify(drafts).list(OWNER, null, "EDITING", "pg-finance", "pt-expense", 20, null, null);

                    // Reject unknown fields or invalid creationCommandId combinations
                    mvc.perform(post(ProcessTaxonomyController.GROUPS_PATH)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"name\":\"财务流程\",\"groupCode\":\"pg-custom\",\"commandId\":\"grp-bad\"}"))
                            .andExpect(status().isBadRequest())
                            .andExpect(jsonPath("$.code", is("TIANJI_INVALID_COMMAND")));

                    mvc.perform(get(ProcessDraftController.LIST_PATH)
                                    .param("creationCommandId", "cmd-1")
                                    .param("groupCode", "pg-finance"))
                            .andExpect(status().isBadRequest())
                            .andExpect(jsonPath("$.code", is("TIANJI_INVALID_COMMAND")));

                    doThrow(new AccessDeniedException("denied")).when(access).require("tianji.api.process.taxonomy.group.create.v2");
                    mvc.perform(post(ProcessTaxonomyController.GROUPS_PATH)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"name\":\"财务流程\",\"commandId\":\"grp-denied\"}"))
                            .andExpect(status().isForbidden())
                            .andExpect(jsonPath("$.code", is("TIANJI_PERMISSION_DENIED")));
                });
    }
}
