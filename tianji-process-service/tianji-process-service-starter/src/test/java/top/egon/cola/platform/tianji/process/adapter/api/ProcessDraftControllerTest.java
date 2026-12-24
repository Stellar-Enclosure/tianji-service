package top.egon.cola.platform.tianji.process.adapter.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson2.autoconfigure.Jackson2AutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import top.egon.cola.component.outbox.autoconfigure.OutboxInfrastructure;
import top.egon.cola.component.outbox.autoconfigure.TransactionalOutboxProperties;
import top.egon.cola.platform.tianji.contract.orchestration.automation.GraphVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.CreateProcessDraftCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DiscardProcessDraftCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DraftCommandReceiptDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DraftContentVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DraftModelSourceVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DraftMutationResultDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DraftPublicationVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DraftSummaryDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DraftValidationResultDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.ProcessDraftDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.ProcessDraftPageDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.PublishProcessDraftCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.SaveProcessDraftCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.ValidateProcessDraftQuery;
import top.egon.cola.platform.tianji.process.infrastructure.server.ProcessStorageConfiguration;
import top.egon.cola.platform.tianji.process.common.error.ProcessResourceNotFoundException;
import top.egon.cola.platform.tianji.process.infrastructure.execution.ProcessExecutionService;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;
import top.egon.cola.platform.tianji.process.infrastructure.release.draft.ProcessDraftService;
import top.egon.cola.platform.tianji.process.application.security.TianjiProcessAccess;
import top.egon.cola.platform.tianquan.jianshen.contract.authorization.RuntimePolicyBinding;
import top.egon.cola.platform.tianquan.jianshen.contract.authorization.SystemAuthorizationSnapshot;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.CatalogScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.EffectivePermissionSnapshot;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionServicePolicyGuard;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3AuthenticationToken;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3UserDetails;
import top.egon.cola.platform.tianquan.shoubing.contract.AuthenticationContext;
import top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ProcessDraftControllerTest {
    private static final ProcessActor OWNER = ProcessActor.verified(20, ProcessActor.SubjectType.USER, "editor", "https://idp.test/main");
    private static final Instant NOW = Instant.parse("2026-11-14T08:00:00Z");
    private static final String HASH = "a".repeat(64);
    private static final String CREATE = "/api/tianji/v2/process-definitions/review/drafts";
    private static final String LIST = "/api/tianji/v2/process-drafts";
    private static final String DRAFT = LIST + "/pd-one";
    private static final String SAVE = """
            {"commandId":"save-1","expectedRevision":1,"title":"Editing","content":{
              "models":null,"inputSchemaSource":" { ","outputSchemaSource":null,"nodeBindingsSource":null,"eventRoutesSource":null}}
            """;
    private final TianjiProcessAccess access = mock(TianjiProcessAccess.class);
    private final ProcessDraftService service = mock(ProcessDraftService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        when(access.require(anyString())).thenReturn(OWNER);
        mvc = MockMvcBuilders.standaloneSetup(new ProcessDraftController(access, service))
                .setControllerAdvice(new ProcessApiErrors(), new ProcessRequestBodyAdvice()).build();
    }

    @Test
    void all_approved_routes_delegate_owner_and_return_closed_no_store_projections() throws Exception {
        var summary = DraftSummaryDTO.builder().draftId("pd-one").definitionKey("review").title("Editing")
                .state(DraftSummaryDTO.StateEnum.EDITING).revision(1).contentSha256(HASH).createdAt(NOW).updatedAt(NOW)
                .availableActions(List.of("SAVE", "VALIDATE", "PUBLISH", "DISCARD")).build();
        when(service.create(eq(OWNER), eq("review"), any(CreateProcessDraftCommand.class))).thenReturn(summary);
        var detail = ProcessDraftDTO.builder().draftId("pd-one").definitionKey("review").title("Editing")
                .state(DraftSummaryDTO.StateEnum.EDITING).revision(1).contentSha256(HASH).createdAt(NOW).updatedAt(NOW)
                .availableActions(summary.getAvailableActions()).lastCommandId("create-1")
                .content(new DraftContentVO(null, " { ", null, null, null)).build();
        when(service.get(OWNER, "pd-one", "create-1")).thenReturn(detail);
        when(service.list(OWNER, null, "EDITING", 1, null, null)).thenReturn(new ProcessDraftPageDTO(NOW, List.of(summary), null));
        when(service.list(OWNER, null, "EDITING", 1000, null, null)).thenReturn(new ProcessDraftPageDTO(NOW, List.of(summary), null));
        when(service.save(eq(OWNER), eq("pd-one"), any(SaveProcessDraftCommand.class)))
                .thenReturn(new DraftMutationResultDTO("pd-one", DraftMutationResultDTO.StateEnum.EDITING, 2, HASH, NOW, "save-1"));
        when(service.discard(eq(OWNER), eq("pd-one"), any(DiscardProcessDraftCommand.class)))
                .thenReturn(new DraftMutationResultDTO("pd-one", DraftMutationResultDTO.StateEnum.DISCARDED, 3, HASH, NOW, "discard-1"));

        mvc.perform(post(CREATE).contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"Editing\",\"commandId\":\"create-1\"}"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.draftId").value("pd-one")).andExpect(jsonPath("$.ownerId").doesNotExist());
        mvc.perform(get(DRAFT).param("commandId", "create-1")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.content.inputSchemaSource").value(" { "));
        String unicode = SAVE.replace(" { ", "  未闭合 { 🚩 ");
        mvc.perform(put(DRAFT).contentType("application/json;charset=UTF-8").content(unicode.getBytes(StandardCharsets.UTF_8))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.revision").value(2));
        mvc.perform(get(LIST).param("state", "EDITING").param("limit", "1")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.items[0].draftId").value("pd-one"));
        mvc.perform(get(LIST).param("state", "EDITING").param("limit", "1000")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(post(DRAFT + "/discard-commands").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"commandId\":\"discard-1\",\"expectedRevision\":2}"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.state").value("DISCARDED"));

        var input = org.mockito.ArgumentCaptor.forClass(SaveProcessDraftCommand.class);
        verify(service).save(eq(OWNER), eq("pd-one"), input.capture());
        assertEquals("  未闭合 { 🚩 ", input.getValue().getContent().inputSchemaSource());
        verify(access).require("tianji.api.process.draft.create.v2");
        verify(access).require("tianji.api.process.draft.get.v2");
        verify(access).require("tianji.api.process.draft.save.v2");
        verify(access, times(2)).require("tianji.api.process.draft.list.v2");
        verify(access).require("tianji.api.process.draft.discard.v2");
    }

    @Test
    void rejects_closed_outer_shape_and_bounded_save_before_service() throws Exception {
        for (String invalid : List.of(
                SAVE.replace("\"title\":\"Editing\"", "\"title\":\"Editing\",\"ownerId\":\"other\""),
                SAVE.replace("\"expectedRevision\":1", "\"expectedRevision\":1.0"),
                SAVE.replace("\"models\":null", "\"models\":null,\"models\":null"),
                SAVE.replace("\"models\":null,", ""),
                SAVE.replace("\"inputSchemaSource\":\" { \"", "\"inputSchemaSource\":\"\\u0000\""),
                SAVE.replace("\"inputSchemaSource\":\" { \"", "\"inputSchemaSource\":\"\\ud800\""))) {
            mvc.perform(put(DRAFT).contentType(MediaType.APPLICATION_JSON).content(invalid))
                    .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.code").value("TIANJI_INVALID_COMMAND"));
        }
        String tooLong = SAVE.replace(" { ", "a".repeat(5 * 1024 * 1024));
        for (boolean chunked : List.of(false, true)) {
            var request = put(DRAFT).contentType(MediaType.APPLICATION_JSON).content(tooLong).with(value -> {
                if (chunked) {
                    value.removeHeader("Content-Length");
                    value.addHeader("Transfer-Encoding", "chunked");
                } else {
                    value.addHeader("Content-Length", Integer.toString(tooLong.length()));
                }
                return value;
            });
            mvc.perform(request).andExpect(status().isPayloadTooLarge()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.code").value("TIANJI_REQUEST_TOO_LARGE"));
        }
        String tooMuchCanonicalContent = SAVE.replace(" { ", "x".repeat(4 * 1024 * 1024));
        mvc.perform(put(DRAFT).contentType(MediaType.APPLICATION_JSON).content(tooMuchCanonicalContent))
                .andExpect(status().isPayloadTooLarge()).andExpect(jsonPath("$.code").value("TIANJI_REQUEST_TOO_LARGE"));
        mvc.perform(put(DRAFT).contentType("application/json;charset=ISO-8859-1")
                        .content(SAVE.replace(" { ", "  未闭合 { 🚩 ").getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get(LIST).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get(DRAFT).param("commandId", "duplicate", "also"))
                .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"));
        verifyNoInteractions(service);
    }

    @Test
    void accepts_exact_outer_and_canonical_size_limits_in_the_same_save() throws Exception {
        String minimal = "{\"models\":null,\"inputSchemaSource\":\"\",\"outputSchemaSource\":null,"
                + "\"nodeBindingsSource\":null,\"eventRoutesSource\":null}";
        String inner = "x".repeat(4 * 1024 * 1024 - minimal.length());
        String save = SAVE.replace(" { ", inner);
        String exactWire = save + " ".repeat(5 * 1024 * 1024 - save.length());
        when(service.save(eq(OWNER), eq("pd-one"), any(SaveProcessDraftCommand.class)))
                .thenReturn(new DraftMutationResultDTO("pd-one", DraftMutationResultDTO.StateEnum.EDITING, 2, HASH, NOW, "save-1"));
        mvc.perform(put(DRAFT).contentType(MediaType.APPLICATION_JSON).content(exactWire))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
        var captor = org.mockito.ArgumentCaptor.forClass(SaveProcessDraftCommand.class);
        verify(service).save(eq(OWNER), eq("pd-one"), captor.capture());
        assertEquals(inner.length(), captor.getValue().getContent().inputSchemaSource().length());
    }

    @Test
    void cross_owner_not_found_and_denied_scope_do_not_disclose_draft() throws Exception {
        when(service.get(OWNER, "pd-one", null)).thenThrow(new ProcessResourceNotFoundException());
        mvc.perform(get(DRAFT)).andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("TIANJI_RESOURCE_NOT_FOUND"));
        doThrow(new AccessDeniedException("private reason")).when(access).require("tianji.api.process.draft.list.v2");
        mvc.perform(get(LIST)).andExpect(status().isForbidden()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("TIANJI_PERMISSION_DENIED"));
        verify(service).get(OWNER, "pd-one", null);
        verifyNoMoreInteractions(service);
    }

    @Test
    void jackson2_preferred_mapper_serializes_iso_utc_timestamps_and_closed_draft_lifecycle_shapes() {
        var timestamp = Instant.parse("2026-11-14T08:00:00.123456Z");
        var cutoff = Instant.parse("2026-11-14T15:00:00Z");
        var source = mock(DataSource.class);
        var manager = new DataSourceTransactionManager(source);
        var infrastructure = new OutboxInfrastructure(source, "source", manager, "manager");
        var outboxProperties = new TransactionalOutboxProperties();
        outboxProperties.getStorage().getJdbc().setSchema("tianji_process");

        var summary = DraftSummaryDTO.builder().draftId("pd-one").definitionKey("review").title("Editing")
                .state(DraftSummaryDTO.StateEnum.EDITING).revision(1).contentSha256(HASH)
                .createdAt(timestamp).updatedAt(timestamp)
                .availableActions(List.of("SAVE", "VALIDATE", "PUBLISH", "DISCARD")).build();
        var receipt = DraftCommandReceiptDTO.builder().commandId("create-1")
                .operation(DraftCommandReceiptDTO.OperationEnum.CREATE).requestSha256("b".repeat(64))
                .resultRevision(1).resultContentSha256(HASH).completedAt(timestamp).build();
        var detail = ProcessDraftDTO.builder().draftId("pd-one").definitionKey("review").title("Editing")
                .state(DraftSummaryDTO.StateEnum.EDITING).revision(1).contentSha256(HASH)
                .createdAt(timestamp).updatedAt(timestamp)
                .availableActions(summary.getAvailableActions()).lastCommandId("create-1")
                .content(new DraftContentVO(List.of(new DraftModelSourceVO("BPMN", "review", "<definitions/>")),
                        "{}", null, null, null))
                .commandReceipt(receipt).build();
        var validGraph = new GraphVO("review",
                List.of(new GraphVO.NodeVO("start", "START_EVENT", "开始"),
                        new GraphVO.NodeVO("end", "END_EVENT", "结束")),
                List.of(new GraphVO.EdgeVO("flow_1", "start", "end", null)));

        when(service.list(OWNER, null, "EDITING", 20, null, null))
                .thenReturn(new ProcessDraftPageDTO(timestamp, List.of(summary), null));
        when(service.create(eq(OWNER), eq("review"), any(CreateProcessDraftCommand.class))).thenReturn(summary);
        when(service.get(OWNER, "pd-one", "create-1")).thenReturn(detail);
        when(service.save(eq(OWNER), eq("pd-one"), any(SaveProcessDraftCommand.class)))
                .thenReturn(new DraftMutationResultDTO("pd-one", DraftMutationResultDTO.StateEnum.EDITING, 2, HASH, timestamp, "save-1"));
        when(service.validate(eq(OWNER), any(ValidateProcessDraftQuery.class)))
                .thenReturn(DraftValidationResultDTO.builder().draftId("pd-one").revision(2).contentSha256(HASH)
                        .valid(true).compilerVersion("automation-bpmn-2").sourceManifestSha256("c".repeat(64))
                        .graph(validGraph).issues(List.of()).build());
        when(service.publish(eq(OWNER), any(PublishProcessDraftCommand.class), eq(cutoff)))
                .thenReturn(new DraftPublicationVO("pd-one", 2, 3, "review-v1", "c".repeat(64),
                        "d".repeat(64), "e".repeat(64), "automation-bpmn-2", timestamp, "publish-1"));
        when(service.discard(eq(OWNER), eq("pd-one"), any(DiscardProcessDraftCommand.class)))
                .thenReturn(new DraftMutationResultDTO("pd-one", DraftMutationResultDTO.StateEnum.DISCARDED, 3, HASH, timestamp, "discard-1"));

        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        Jackson2AutoConfiguration.class,
                        HttpMessageConvertersAutoConfiguration.class,
                        WebMvcAutoConfiguration.class))
                .withUserConfiguration(
                        ProcessStorageConfiguration.class,
                        ProcessDraftController.class,
                        ProcessAutomationController.class,
                        ProcessApiErrors.class,
                        ProcessRequestBodyAdvice.class)
                .withBean(OutboxInfrastructure.class, () -> infrastructure)
                .withBean(TransactionalOutboxProperties.class, () -> outboxProperties)
                .withBean("tianjiProcessAccess", TianjiProcessAccess.class, () -> access)
                .withBean("processDraftService", ProcessDraftService.class, () -> service)
                .withBean("permissionServicePolicyGuard", PermissionServicePolicyGuard.class, () -> mock(PermissionServicePolicyGuard.class))
                .withBean("processExecutionService", ProcessExecutionService.class, () -> mock(ProcessExecutionService.class))
                .withPropertyValues(
                        "spring.http.converters.preferred-json-mapper=jackson2",
                        "spring.http.codecs.preferred-json-mapper=jackson2",
                        "stellar.tianji.process.api.enabled=true",
                        "flowable.database-schema-update=false",
                        "flowable.database-schema=tianji_process",
                        "spring.sql.init.mode=never",
                        "egon.cola.component.transactional-outbox.storage.type=JDBC",
                        "egon.cola.component.transactional-outbox.storage.jdbc.schema=tianji_process")
                .run(context -> {
                    assertNull(context.getStartupFailure(), () -> String.valueOf(context.getStartupFailure()));
                    assertEquals(1, context.getBeanNamesForType(ObjectMapper.class).length);
                    var jackson2Mvc = MockMvcBuilders.webAppContextSetup(context.getSourceApplicationContext()).build();

                    var identity = new IdentityPrincipal("editor", "20", "user-token", Set.of("https://api.test/process"),
                            cutoff.minusSeconds(60), cutoff.plusSeconds(60),
                            AuthenticationContext.of("PASSWORD", cutoff.minusSeconds(60)));
                    var scope = new CatalogScope("10", "20", "xingyuan", "tianji", "default", "test");
                    var permission = "TIANJI_PROCESS_RELEASE_PUBLISH";
                    var view = new EffectivePermissionSnapshot("https://idp.test/main", "editor", scope, "1", "2", "3",
                            new EffectivePermissionSnapshot.ActiveRoleContext("tianji", List.of(), List.of()), List.of(permission), cutoff);
                    var binding = new RuntimePolicyBinding("tianji-process-java", "1", HASH, "b".repeat(64), "c".repeat(64));
                    var snapshot = new SystemAuthorizationSnapshot("20", "editor", "60", "tianji", 2, 3, List.of(), null, null,
                            Set.of(permission), Set.of("tianji.api.process.release.publish.v2"), Map.of(), Map.of(), "checksum",
                            cutoff.minusSeconds(30), cutoff, view, binding);
                    SecurityContextHolder.getContext().setAuthentication(
                            new Rbac3AuthenticationToken(new Rbac3UserDetails(identity, snapshot)));
                    try {
                        jackson2Mvc.perform(get(LIST).param("state", "EDITING").param("limit", "20"))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.observedAt", is("2026-11-14T08:00:00.123456Z")))
                                .andExpect(jsonPath("$.nextCursor").value(nullValue()))
                                .andExpect(jsonPath("$.items[0].createdAt", is("2026-11-14T08:00:00.123456Z")))
                                .andExpect(jsonPath("$.items[0].updatedAt", is("2026-11-14T08:00:00.123456Z")))
                                .andExpect(jsonPath("$.items[0].baseReleaseVersion").value(nullValue()))
                                .andExpect(jsonPath("$.items[0].publishedReleaseVersion").value(nullValue()))
                                .andExpect(jsonPath("$.observationTimeValid").doesNotExist())
                                .andExpect(jsonPath("$.items[0].summaryConsistent").doesNotExist());

                        jackson2Mvc.perform(post(CREATE).contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"title\":\"Editing\",\"baseReleaseVersion\":null,\"commandId\":\"create-1\"}"))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.createdAt", is("2026-11-14T08:00:00.123456Z")))
                                .andExpect(jsonPath("$.updatedAt", is("2026-11-14T08:00:00.123456Z")));

                        jackson2Mvc.perform(get(DRAFT).param("commandId", "create-1"))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.createdAt", is("2026-11-14T08:00:00.123456Z")))
                                .andExpect(jsonPath("$.updatedAt", is("2026-11-14T08:00:00.123456Z")))
                                .andExpect(jsonPath("$.baseSourceManifestSha256").value(nullValue()))
                                .andExpect(jsonPath("$.publication").value(nullValue()))
                                .andExpect(jsonPath("$.commandReceipt.completedAt", is("2026-11-14T08:00:00.123456Z")))
                                .andExpect(jsonPath("$.commandReceipt.releaseVersion").value(nullValue()))
                                .andExpect(jsonPath("$.content.models[0].type", is("BPMN")))
                                .andExpect(jsonPath("$.content.outputSchemaSource").value(nullValue()))
                                .andExpect(jsonPath("$.draftProjectionConsistent").doesNotExist());

                        String saveWithModel = """
                                {"commandId":"save-1","expectedRevision":1,"title":"Editing","content":{
                                  "models":[{"type":"BPMN","definitionKey":"review","xml":"<definitions/>"}],
                                  "inputSchemaSource":"{}","outputSchemaSource":null,"nodeBindingsSource":null,"eventRoutesSource":null}}
                                """;
                        jackson2Mvc.perform(put(DRAFT).contentType(MediaType.APPLICATION_JSON).content(saveWithModel))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.updatedAt", is("2026-11-14T08:00:00.123456Z")))
                                .andExpect(jsonPath("$.updateTimeValid").doesNotExist());

                        jackson2Mvc.perform(post(ProcessAutomationController.VALIDATE_PATH)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"draftId\":\"pd-one\",\"expectedRevision\":2,\"expectedContentSha256\":\"" + HASH + "\"}"))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.valid", is(true)))
                                .andExpect(jsonPath("$.graph.edges[0].label").value(nullValue()))
                                .andExpect(jsonPath("$.validationOutcomeConsistent").doesNotExist());

                        jackson2Mvc.perform(post(ProcessAutomationController.RELEASES_PATH)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"draftId\":\"pd-one\",\"expectedRevision\":2,\"expectedContentSha256\":\"" + HASH
                                                + "\",\"releaseVersion\":\"review-v1\",\"commandId\":\"publish-1\"}"))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.publishedAt", is("2026-11-14T08:00:00.123456Z")));

                        jackson2Mvc.perform(post(DRAFT + "/discard-commands").contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"commandId\":\"discard-1\",\"expectedRevision\":2}"))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.updatedAt", is("2026-11-14T08:00:00.123456Z")));
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                });
    }
}
