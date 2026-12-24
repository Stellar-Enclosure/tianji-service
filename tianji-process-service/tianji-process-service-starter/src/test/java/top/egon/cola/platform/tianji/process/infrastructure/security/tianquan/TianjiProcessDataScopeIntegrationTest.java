package top.egon.cola.platform.tianji.process.infrastructure.security.tianquan;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DraftSummaryDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.ProcessDraftPageDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessTaxonomyTreeDTO;
import top.egon.cola.platform.tianji.process.adapter.api.AgentResultInboxController;
import top.egon.cola.platform.tianji.process.adapter.api.ApprovalVerificationController;
import top.egon.cola.platform.tianji.process.adapter.api.CaseController;
import top.egon.cola.platform.tianji.process.adapter.api.CaseQueryController;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessActivationController;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessApiErrors;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessAutomationController;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessControlController;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessController;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessCurrentPermissionController;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessDraftController;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessNodeExecutionController;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessStartReceiptController;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessTaxonomyController;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessWorkerRecoveryController;
import top.egon.cola.platform.tianji.process.adapter.api.WorkerController;
import top.egon.cola.platform.tianji.process.infrastructure.execution.ProcessControlService;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;
import top.egon.cola.platform.tianji.process.domain.release.draft.ProcessDraftBO;
import top.egon.cola.platform.tianji.process.infrastructure.release.draft.ProcessDraftService;
import top.egon.cola.platform.tianji.process.infrastructure.release.draft.ProcessDraftStore;
import top.egon.cola.platform.tianji.process.infrastructure.release.taxonomy.ProcessTaxonomyService;
import top.egon.cola.platform.tianji.process.infrastructure.release.taxonomy.ProcessTaxonomyStore;
import top.egon.cola.platform.tianji.process.application.security.TianjiProcessAccess;
import top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions;
import top.egon.cola.platform.tianquan.auth.starter.InMemoryTianquanSessionStore;
import top.egon.cola.platform.tianquan.auth.starter.TianquanAuthAutoConfiguration;
import top.egon.cola.platform.tianquan.auth.starter.TianquanAuthProperties;
import top.egon.cola.platform.tianquan.auth.starter.TianquanJwtVerifier;
import top.egon.cola.platform.tianquan.auth.starter.TianquanSessionRecordVO;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanCompiledScopeVO;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScope;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeAccessDeniedException;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeProvider;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanMeDataScopeVO;
import top.egon.cola.platform.tianquan.jianshen.contract.authorization.DataScopeDecision;
import top.egon.cola.platform.tianquan.jianshen.contract.authorization.Decision;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3AuthenticationToken;

import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TianjiProcessDataScopeIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-16T00:00:00Z");
    private static final ProcessActor ACTOR = ProcessActor.verified(
            1L, ProcessActor.SubjectType.USER, "alice", "https://tianquan.stellar.internal/tenants/1");

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        assertNull(TianquanDataScopeContext.currentActor(), "DataScope context must never leak after request");
    }

    private static ObjectProvider<TianquanDataScopeProvider> singleProvider(TianquanDataScopeProvider provider) {
        return new ObjectProvider<>() {
            @Override public TianquanDataScopeProvider getObject(Object... args) { return provider; }
            @Override public TianquanDataScopeProvider getIfAvailable() { return provider; }
            @Override public TianquanDataScopeProvider getIfUnique() { return provider; }
            @Override public TianquanDataScopeProvider getObject() { return provider; }
        };
    }

    @Test
    void emptyUnifiedDataScopeStopsTheSessionBridge() throws Exception {
        var bridge = new TianjiProcessTianquanSessionBridgeFilter(
                req -> new TianjiProcessTianquanActor(2L, "test1", true, 100L, "admin", Set.of("tianji")),
                null, null, singleProvider((token, appCode) -> {
                    assertEquals("tianji", appCode);
                    return Optional.empty();
                }));
        var request = new MockHttpServletRequest("GET", "/api/tianji/v2/process-drafts");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer tq_session_token");
        var response = new MockHttpServletResponse();
        AtomicReference<Boolean> reached = new AtomicReference<>(false);
        bridge.doFilter(request, response, (req, res) -> reached.set(true));
        assertEquals(403, response.getStatus());
        assertEquals(false, reached.get());
        assertNull(TianquanDataScopeContext.currentActor());

        var failOpen = new TianjiProcessTianquanSessionBridgeFilter(
                req -> new TianjiProcessTianquanActor(2L, "test1", true, 100L, "admin", Set.of("tianji")),
                null, null, singleProvider((token, appCode) -> Optional.empty()), false);
        failOpen.doFilter(request, new MockHttpServletResponse(), (req, res) -> reached.set(true));
        assertEquals(true, reached.get());
        assertNull(TianquanDataScopeContext.currentActor());
    }

    @Test
    void bridgeFilterTranslatesDeptAndSubSelfAllDenyAndServiceScopesIntoLegacyDataScopeDecision() throws Exception {
        var kpGen = KeyPairGenerator.getInstance("RSA");
        kpGen.initialize(2048);
        var kp = kpGen.generateKeyPair();
        var pub = (RSAPublicKey) kp.getPublic();
        var priv = (RSAPrivateKey) kp.getPrivate();

        var props = new TianquanAuthProperties();
        props.setIssuer("https://tianquan.stellar.internal");
        var sessionStore = new InMemoryTianquanSessionStore();
        var verifier = new TianquanJwtVerifier(props, sessionStore, () -> Map.of("kid-1", pub), Clock.systemUTC());

        Instant now = Instant.now();
        sessionStore.saveSession(1L, 100L, "web",
                new TianquanSessionRecordVO("sid-pds", "at-pds", null, 0L, "rt-pds", null, 0L,
                        now.plusSeconds(900).toString(), now.plusSeconds(86400).toString(), now.toString(),
                        "127.0.0.1", "Test", "control", "dept-lead", false, 10L, 1L),
                86400L);

        var userJwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("kid-1").type(new JOSEObjectType("at+jwt")).build(),
                new JWTClaimsSet.Builder()
                        .issuer("https://tianquan.stellar.internal").subject("100").jwtID("at-pds")
                        .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(900)))
                        .claim("sub_type", "USER").claim("tid", 1L).claim("tcode", "control")
                        .claim("ch", "web").claim("sid", "sid-pds").claim("uname", "dept-lead").claim("sa", false)
                        .build());
        userJwt.sign(new RSASSASigner(priv));

        // 1. DEPT_AND_SUB via USER_ACCESS JWT
        TianquanCompiledScopeVO deptScope = TianquanCompiledScopeVO.of("DEPT_AND_SUB", false, false, List.of(10L), List.of(20L, 21L));
        TianquanMeDataScopeVO deptMe = new TianquanMeDataScopeVO(
                1L, "control", false, false, 100L, 100L, "dept-lead", "Dept Lead",
                10L, 20L, List.of(), List.of(), List.of(), Set.of("DEPT_MGR"), Set.of("tianji"),
                Set.of("tianji.page.processInstances", "tianji.page.defs"), Set.of("tianji:proc:edit"),
                Map.of("tianji.page.processInstances", deptScope), Map.of());
        TianjiProcessTianquanSessionBridgeFilter deptBridge = new TianjiProcessTianquanSessionBridgeFilter(
                req -> { throw new AssertionError("HTTP resolver not expected for JWT"); },
                null, verifier, singleProvider((tok, app) -> {
                    assertEquals("tianji", app);
                    return Optional.of(deptMe);
                }));

        MockHttpServletRequest req1 = new MockHttpServletRequest("GET", "/api/tianji/v2/process-drafts");
        req1.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt.serialize());
        AtomicReference<TianquanMeDataScopeVO> seenActor1 = new AtomicReference<>();
        AtomicReference<Rbac3AuthenticationToken> seenAuth1 = new AtomicReference<>();
        deptBridge.doFilter(req1, new MockHttpServletResponse(), (r, s) -> {
            seenActor1.set(TianquanDataScopeContext.currentActor());
            seenAuth1.set((Rbac3AuthenticationToken) SecurityContextHolder.getContext().getAuthentication());
        });
        assertEquals(deptMe, seenActor1.get());
        assertNull(TianquanDataScopeContext.currentActor());
        DataScopeDecision dataRead = seenAuth1.get().getPrincipal().snapshot().dataScopes().get(TianjiProcessPermissions.DATA_READ);
        assertEquals(Decision.ALLOW, dataRead.decision());
        assertFalse(dataRead.allInTenant());
        assertEquals(Set.of("10"), dataRead.allowedOrgIds());
        assertEquals(Set.of("20", "21"), dataRead.allowedDeptIds());
        assertTrue(dataRead.includeSelf());
        assertEquals("100", dataRead.selfUserId());

        // 2. SELF via opaque tq_* token (fallback to tianji.page.defs)
        TianquanMeDataScopeVO selfMe = new TianquanMeDataScopeVO(
                1L, "control", false, false, 100L, 100L, "self-user", "Self User",
                10L, 20L, List.of(), List.of(), List.of(), Set.of("USER"), Set.of("tianji"),
                Set.of("tianji.page.defs"), Set.of(), Map.of("tianji.page.defs", TianquanCompiledScopeVO.selfScope()), Map.of());
        TianjiProcessTianquanSessionBridgeFilter selfBridge = new TianjiProcessTianquanSessionBridgeFilter(
                req -> new TianjiProcessTianquanActor(1L, "control", false, 100L, "self-user", Set.of("tianji")),
                null, null, singleProvider((tok, app) -> Optional.of(selfMe)));
        MockHttpServletRequest req2 = new MockHttpServletRequest("GET", "/api/tianji/v2/process-drafts");
        req2.addHeader(HttpHeaders.AUTHORIZATION, "Bearer tq_self_process");
        AtomicReference<Rbac3AuthenticationToken> seenAuth2 = new AtomicReference<>();
        selfBridge.doFilter(req2, new MockHttpServletResponse(),
                (r, s) -> seenAuth2.set((Rbac3AuthenticationToken) SecurityContextHolder.getContext().getAuthentication()));
        DataScopeDecision selfDecision = seenAuth2.get().getPrincipal().snapshot().dataScopes().get(TianjiProcessPermissions.DATA_READ);
        assertEquals(Decision.ALLOW, selfDecision.decision());
        assertFalse(selfDecision.allInTenant());
        assertTrue(selfDecision.allowedDeptIds().isEmpty());
        assertTrue(selfDecision.includeSelf());
        assertEquals("100", selfDecision.selfUserId());

        // 3. SERVICE_ACCESS M2M JWT -> serviceAll without calling provider
        var svcJwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("kid-1").type(new JOSEObjectType("at+jwt")).build(),
                new JWTClaimsSet.Builder()
                        .issuer("https://tianquan.stellar.internal").subject("svc-tianji-agent").jwtID("svc-p1")
                        .audience("tianji")
                        .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(900)))
                        .claim("sub_type", "CLIENT").claim("tid", 1L).claim("tcode", "control")
                        .claim("client_id", "svc-tianji-agent")
                        .build());
        svcJwt.sign(new RSASSASigner(priv));
        TianjiProcessTianquanSessionBridgeFilter svcBridge = new TianjiProcessTianquanSessionBridgeFilter(
                req -> { throw new AssertionError("HTTP resolver not expected"); },
                null, verifier, singleProvider((tok, app) -> {
                    throw new AssertionError("DataScopeProvider must NOT be invoked for SERVICE_ACCESS JWT");
                }));
        MockHttpServletRequest req3 = new MockHttpServletRequest("GET", "/api/tianji/v2/process-drafts");
        req3.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + svcJwt.serialize());
        AtomicReference<TianquanMeDataScopeVO> seenSvcActor = new AtomicReference<>();
        AtomicReference<Rbac3AuthenticationToken> seenSvcAuth = new AtomicReference<>();
        svcBridge.doFilter(req3, new MockHttpServletResponse(), (r, s) -> {
            seenSvcActor.set(TianquanDataScopeContext.currentActor());
            seenSvcAuth.set((Rbac3AuthenticationToken) SecurityContextHolder.getContext().getAuthentication());
        });
        assertNotNull(seenSvcActor.get());
        assertTrue(seenSvcActor.get().serviceAccount());
        assertTrue(seenSvcAuth.get().getPrincipal().snapshot().dataScopes().get(TianjiProcessPermissions.DATA_READ).allInTenant());
    }

    @Test
    @SuppressWarnings("unchecked")
    void processDraftAndTaxonomyStoresStampFilterAndBlockWritesAcrossScopes() throws Exception {
        TianquanCompiledScopeVO deptScope = TianquanCompiledScopeVO.of("DEPT_AND_SUB", false, false, List.of(10L), List.of(20L, 21L));
        TianquanCompiledScopeVO selfScope = TianquanCompiledScopeVO.selfScope();
        TianquanCompiledScopeVO allScope = TianquanCompiledScopeVO.allScope();
        TianquanMeDataScopeVO me = new TianquanMeDataScopeVO(
                1L, "control", false, false, 42L, 42L, "alice", "Alice",
                10L, 20L, List.of(), List.of(), List.of(), Set.of("USER"), Set.of("tianji"),
                Set.of("tianji.page.defs"), Set.of("tianji:proc:edit"),
                Map.of("tianji.page.defs", deptScope), Map.of("tianji:proc:edit", selfScope));

        // ProcessDraftStore INSERT stamps org_id, dept_id, create_user_id
        JdbcTemplate insertJdbc = mock(JdbcTemplate.class);
        when(insertJdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        ProcessDraftStore draftStore = new ProcessDraftStore(insertJdbc, "tianji_process");
        ProcessDraftBO draft = ProcessDraftBO.builder()
                .owner(ACTOR).draftId("draft-1").definitionKey("order_flow").title("Order")
                .state(DraftSummaryDTO.StateEnum.EDITING).revision(1L).contentSha256("a".repeat(64))
                .lastCommandId("cmd-1").createdAt(NOW).updatedAt(NOW).build();
        try (var ignored = TianquanDataScopeContext.openScope(me, deptScope, selfScope, "tianji.page.defs", "tianji:proc:edit")) {
            draftStore.insert(draft, "{}");
        }
        ArgumentCaptor<String> insSql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> insArgs = ArgumentCaptor.forClass(Object[].class);
        verify(insertJdbc).update(insSql.capture(), insArgs.capture());
        assertTrue(insSql.getValue().contains("org_id,dept_id,create_user_id"), insSql.getValue());
        assertEquals(10L, insArgs.getValue()[12]);
        assertEquals(20L, insArgs.getValue()[13]);
        assertEquals("alice", insArgs.getValue()[14]);

        // ProcessDraftStore LIST appends DEPT_AND_SUB, SELF, and omits predicate on ALL
        JdbcTemplate listJdbc = mock(JdbcTemplate.class);
        when(listJdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        ProcessDraftStore listStore = new ProcessDraftStore(listJdbc, "tianji_process");
        try (var ignored = TianquanDataScopeContext.openScope(me, deptScope, deptScope, "tianji.page.defs", "")) {
            listStore.list(ACTOR, null, DraftSummaryDTO.StateEnum.EDITING, NOW, null, null, 20);
        }
        try (var ignored = TianquanDataScopeContext.openScope(me, selfScope, selfScope, "tianji.page.defs", "")) {
            listStore.list(ACTOR, null, DraftSummaryDTO.StateEnum.EDITING, NOW, null, null, 20);
        }
        try (var ignored = TianquanDataScopeContext.openScope(me, allScope, allScope, "tianji.page.defs", "")) {
            listStore.list(ACTOR, null, DraftSummaryDTO.StateEnum.EDITING, NOW, null, null, 20);
        }
        ArgumentCaptor<String> listSqls = ArgumentCaptor.forClass(String.class);
        verify(listJdbc, org.mockito.Mockito.times(3)).query(listSqls.capture(), any(RowMapper.class), any(Object[].class));
        assertTrue(listSqls.getAllValues().get(0).contains("d.dept_id IN (?, ?)"));
        assertTrue(listSqls.getAllValues().get(1).contains("d.create_user_id"));
        assertFalse(listSqls.getAllValues().get(1).contains("d.dept_id IN"));
        assertFalse(listSqls.getAllValues().get(2).contains("d.dept_id"));

        // ProcessDraftStore SAVE blocks when actionScope is SELF and target row belongs to bob
        JdbcTemplate saveJdbc = mock(JdbcTemplate.class);
        when(saveJdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(inv -> {
            RowMapper<?> mapper = inv.getArgument(1, RowMapper.class);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getLong("org_id")).thenReturn(10L);
            when(rs.getLong("dept_id")).thenReturn(20L);
            when(rs.getString("create_user_id")).thenReturn("bob");
            return List.of(mapper.mapRow(rs, 0));
        });
        ProcessDraftStore saveStore = new ProcessDraftStore(saveJdbc, "tianji_process");
        try (var ignored = TianquanDataScopeContext.openScope(me, deptScope, selfScope, "tianji.page.defs", "tianji:proc:edit")) {
            assertThrows(TianquanDataScopeAccessDeniedException.class,
                    () -> saveStore.save(ACTOR, "draft-bob", 1L, "New", "{}", "b".repeat(64), "cmd-2", NOW));
        }
        verify(saveJdbc, never()).update(anyString(), any(Object[].class));

        // ProcessTaxonomyStore readTree filters groups/types/catalog and updateGroup blocks out-of-scope group
        JdbcTemplate taxJdbc = mock(JdbcTemplate.class);
        when(taxJdbc.queryForObject(anyString(), eq(OffsetDateTime.class))).thenReturn(NOW.atOffset(ZoneOffset.UTC));
        when(taxJdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0, String.class);
            if (sql.startsWith("SELECT org_id,dept_id,create_user_id")) {
                RowMapper<?> mapper = inv.getArgument(1, RowMapper.class);
                ResultSet rs = mock(ResultSet.class);
                when(rs.getLong("org_id")).thenReturn(99L);
                when(rs.getLong("dept_id")).thenReturn(99L);
                when(rs.getString("create_user_id")).thenReturn("bob");
                return List.of(mapper.mapRow(rs, 0));
            }
            return List.of();
        });
        ProcessTaxonomyStore taxStore = new ProcessTaxonomyStore(taxJdbc, "tianji_process");
        try (var ignored = TianquanDataScopeContext.openScope(me, deptScope, deptScope, "tianji.page.defs", "tianji:proc:edit")) {
            ProcessTaxonomyTreeDTO tree = taxStore.readTree(1L);
            assertFalse(tree.getGroups().isEmpty(), "Built-in default group fallback remains present");
            assertThrows(TianquanDataScopeAccessDeniedException.class,
                    () -> taxStore.updateGroup(1L, "pg-other", "Other", null, true, "cmd-3", NOW));
        }
    }

    @Test
    void aopEnforcesMenuActionWriteAndHttp403AcrossProcessControllers() {
        TianjiProcessAccess access = mock(TianjiProcessAccess.class);
        ProcessDraftService draftService = mock(ProcessDraftService.class);
        ProcessTaxonomyService taxonomyService = mock(ProcessTaxonomyService.class);
        ProcessControlService controlService = mock(ProcessControlService.class);
        when(access.require(any())).thenReturn(ACTOR);
        AtomicReference<TianquanCompiledScopeVO> seenScope = new AtomicReference<>();
        when(draftService.list(any(), any(), any(), any(), any(), any())).thenAnswer(inv -> {
            seenScope.set(TianquanDataScopeContext.currentQueryScope());
            return new ProcessDraftPageDTO(NOW, List.of(), null);
        });
        when(controlService.cancel(any(), any()))
                .thenThrow(new TianquanDataScopeAccessDeniedException("DATA_SCOPE_WRITE_FORBIDDEN", "out of scope"));

        AtomicReference<TianquanMeDataScopeVO> currentUser = new AtomicReference<>();

        new WebApplicationContextRunner()
                .withUserConfiguration(ProcessDataScopeTestWeb.class)
                .withPropertyValues("stellar.tianji.process.api.enabled=true",
                        "stellar.tianji.process.cancellation.enabled=true")
                .withBean("tianjiProcessAccess", TianjiProcessAccess.class, () -> access)
                .withBean("processDraftService", ProcessDraftService.class, () -> draftService)
                .withBean("processTaxonomyService", ProcessTaxonomyService.class, () -> taxonomyService)
                .withBean("processControlService", ProcessControlService.class, () -> controlService)
                .withBean(TianquanAuthProperties.class, () -> {
                    var p = new TianquanAuthProperties();
                    p.getDataScope().setAppCode("tianji");
                    return p;
                })
                .withBean(TianquanDataScopeProvider.class, () -> (token, app) -> Optional.ofNullable(currentUser.get()))
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    MockMvc mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context.getSourceApplicationContext()).build();

                    // 1. Missing menu tianji.page.defs -> HTTP 403
                    currentUser.set(new TianquanMeDataScopeVO(
                            1L, "control", false, false, 42L, 42L, "alice", "Alice",
                            10L, 20L, List.of(), List.of(), List.of(), Set.of("USER"), Set.of("tianji"),
                            Set.of(), Set.of(), Map.of(), Map.of()));
                    mvc.perform(get(ProcessDraftController.LIST_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer tq_no_menu"))
                            .andExpect(status().isForbidden())
                            .andExpect(jsonPath("$.code").value("TIANJI_PERMISSION_DENIED"));

                    // 2. Has menu tianji.page.defs (DEPT_AND_SUB) but lacks action tianji:proc:edit -> GET 200, POST create 403!
                    TianquanCompiledScopeVO deptScope = TianquanCompiledScopeVO.of("DEPT_AND_SUB", false, false, List.of(10L), List.of(20L, 21L));
                    currentUser.set(new TianquanMeDataScopeVO(
                            1L, "control", false, false, 42L, 42L, "alice", "Alice",
                            10L, 20L, List.of(), List.of(), List.of(), Set.of("USER"), Set.of("tianji"),
                            Set.of("tianji.page.defs", "tianji.page.processInstances"), Set.of(),
                            Map.of("tianji.page.defs", deptScope, "tianji.page.processInstances", deptScope), Map.of()));
                    mvc.perform(get(ProcessDraftController.LIST_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer tq_read_only"))
                            .andExpect(status().isOk());
                    assertEquals(deptScope, seenScope.get());
                    mvc.perform(post("/api/tianji/v2/process-definitions/order_flow/drafts")
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer tq_read_only")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"commandId\":\"cmd-1\",\"title\":\"Order\"}"))
                            .andExpect(status().isForbidden())
                            .andExpect(jsonPath("$.code").value("TIANJI_PERMISSION_DENIED"));

                    // 3. Out-of-scope cancellation throwing TianquanDataScopeAccessDeniedException -> HTTP 403
                    mvc.perform(post("/api/tianji/v1/process-instances/inst-1/cancellations")
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer tq_read_only")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"instanceId\":\"inst-1\",\"commandId\":\"cancel-1\",\"expectedVersion\":\""
                                            + "a".repeat(64) + "\",\"reason\":\"test\"}"))
                            .andExpect(status().isForbidden())
                            .andExpect(jsonPath("$.code").value("TIANJI_PERMISSION_DENIED"));
                });
    }

    @Test
    void m2mProcessControllersRemainUnscopedWhileUserControllersAreAnnotated() throws Exception {
        assertNull(WorkerController.class.getAnnotation(TianquanDataScope.class));
        assertNull(AgentResultInboxController.class.getAnnotation(TianquanDataScope.class));
        assertNull(ApprovalVerificationController.class.getAnnotation(TianquanDataScope.class));
        assertNull(ProcessCurrentPermissionController.class.getAnnotation(TianquanDataScope.class));

        assertNotNull(ProcessDraftController.class.getAnnotation(TianquanDataScope.class));
        assertNotNull(ProcessTaxonomyController.class.getAnnotation(TianquanDataScope.class));
        assertNotNull(ProcessNodeExecutionController.class.getAnnotation(TianquanDataScope.class));
        assertNotNull(ProcessControlController.class.getAnnotation(TianquanDataScope.class));
        assertNotNull(ProcessStartReceiptController.class.getAnnotation(TianquanDataScope.class));
        assertNotNull(ProcessWorkerRecoveryController.class.getAnnotation(TianquanDataScope.class));
        assertNotNull(CaseController.class.getAnnotation(TianquanDataScope.class));
        assertNotNull(CaseQueryController.class.getAnnotation(TianquanDataScope.class));
        assertNotNull(ProcessAutomationController.class.getMethod("publishAutomationRelease",
                top.egon.cola.platform.tianji.contract.orchestration.automation.draft.PublishProcessDraftCommand.class,
                jakarta.servlet.http.HttpServletRequest.class).getAnnotation(TianquanDataScope.class));
        assertNotNull(ProcessActivationController.class.getMethod("activateAutomationRelease",
                String.class,
                top.egon.cola.platform.tianji.contract.orchestration.automation.activation.ActivationCommand.class,
                jakarta.servlet.http.HttpServletRequest.class).getAnnotation(TianquanDataScope.class));
        assertNotNull(ProcessController.class.getMethod("publish",
                top.egon.cola.platform.tianji.contract.orchestration.PublishProcessReleaseCommand.class)
                .getAnnotation(TianquanDataScope.class));
    }

    @Test
    void releaseWriteActionsUseRegisteredDefinitionPage() {
        for (Class<?> controller : List.of(ProcessController.class, ProcessActivationController.class,
                ProcessAutomationController.class)) {
            var writes = java.util.Arrays.stream(controller.getDeclaredMethods())
                    .map(method -> method.getAnnotation(TianquanDataScope.class))
                    .filter(scope -> scope != null && "tianji:proc:publish".equals(scope.action()))
                    .toList();
            assertEquals(1, writes.size(), controller.getSimpleName());
            assertEquals("tianji.page.defs", writes.getFirst().menu());
            assertEquals(TianquanDataScope.Mode.WRITE, writes.getFirst().mode());
            assertEquals(0, writes.getFirst().fallbackMenus().length);
        }
    }

    @EnableWebMvc
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    @Import({ProcessDraftController.class, ProcessTaxonomyController.class, ProcessControlController.class, ProcessApiErrors.class})
    static class ProcessDataScopeTestWeb {
        @Bean
        static org.springframework.aop.Advisor testTianquanDataScopeAdvisor(
                ObjectProvider<TianquanDataScopeProvider> providers,
                ObjectProvider<TianquanAuthProperties> properties) {
            return TianquanAuthAutoConfiguration.tianquanDataScopeAdvisor(providers, properties);
        }
    }
}
