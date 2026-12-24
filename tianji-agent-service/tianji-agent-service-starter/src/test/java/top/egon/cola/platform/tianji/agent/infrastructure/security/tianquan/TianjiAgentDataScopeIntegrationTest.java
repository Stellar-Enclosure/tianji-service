package top.egon.cola.platform.tianji.agent.infrastructure.security.tianquan;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import top.egon.cola.platform.tianji.agent.infrastructure.session.AgentSessionManager;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentLedgerService;
import top.egon.cola.platform.tianji.agent.adapter.api.AgentApiErrors;
import top.egon.cola.platform.tianji.agent.adapter.api.AgentContextSnapshotController;
import top.egon.cola.platform.tianji.agent.adapter.api.AgentCurrentPermissionController;
import top.egon.cola.platform.tianji.agent.adapter.api.AgentRecoveryDispositionController;
import top.egon.cola.platform.tianji.agent.adapter.api.AgentRunController;
import top.egon.cola.platform.tianji.agent.adapter.api.AgentRunSseController;
import top.egon.cola.platform.tianji.agent.adapter.api.AgentRuntimeTemplateController;
import top.egon.cola.platform.tianji.agent.adapter.api.AgentSessionController;
import top.egon.cola.platform.tianji.agent.adapter.api.LinkedAgentDispatchController;
import top.egon.cola.platform.tianji.agent.adapter.api.LinkedAgentRuntimeController;
import top.egon.cola.platform.tianji.agent.application.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.adapter.security.TianjiAgentPermissions;
import top.egon.cola.platform.tianji.contract.agent.AgentContextSnapshotPageDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentRunDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentRunPageDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentRunStatusEnum;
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
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TianjiAgentDataScopeIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-16T00:00:00Z");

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
        var bridge = new TianjiAgentTianquanSessionBridgeFilter(
                req -> new TianjiAgentTianquanActor(2L, "test1", true, 100L, "admin", Set.of("portal")),
                null, null, singleProvider((token, appCode) -> {
                    assertEquals("tianji,portal,tianshu", appCode);
                    return Optional.empty();
                }));
        var request = new MockHttpServletRequest("GET", "/api/tianji/v1/agent-runs/chats");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer tq_session_token");
        var response = new MockHttpServletResponse();
        AtomicReference<Boolean> reached = new AtomicReference<>(false);
        bridge.doFilter(request, response, (req, res) -> reached.set(true));
        assertEquals(403, response.getStatus());
        assertEquals(false, reached.get());
        assertNull(TianquanDataScopeContext.currentActor());

        var failOpen = new TianjiAgentTianquanSessionBridgeFilter(
                req -> new TianjiAgentTianquanActor(2L, "test1", true, 100L, "admin", Set.of("portal")),
                null, null, singleProvider((token, appCode) -> Optional.empty()), false);
        failOpen.doFilter(request, new MockHttpServletResponse(), (req, res) -> reached.set(true));
        assertEquals(true, reached.get());
        assertNull(TianquanDataScopeContext.currentActor());
    }

    @Test
    void bridgeFilterTranslatesDeptAndSubSelfAllAndServiceScopesIntoMemoryDataScopeDecisions() throws Exception {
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
                new TianquanSessionRecordVO("sid-ds", "at-ds", null, 0L, "rt-ds", null, 0L,
                        now.plusSeconds(900).toString(), now.plusSeconds(86400).toString(), now.toString(),
                        "127.0.0.1", "Test", "control", "dept-lead", false, 10L, 1L),
                86400L);

        var userJwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("kid-1").type(new JOSEObjectType("at+jwt")).build(),
                new JWTClaimsSet.Builder()
                        .issuer("https://tianquan.stellar.internal").subject("100").jwtID("at-ds")
                        .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(900)))
                        .claim("sub_type", "USER").claim("tid", 1L).claim("tcode", "control")
                        .claim("ch", "web").claim("sid", "sid-ds").claim("uname", "dept-lead").claim("sa", false)
                        .build());
        userJwt.sign(new RSASSASigner(priv));

        // 1. DEPT_AND_SUB via USER_ACCESS JWT
        TianquanCompiledScopeVO deptScope = TianquanCompiledScopeVO.of("DEPT_AND_SUB", false, false, List.of(11L), List.of(21L, 22L));
        TianquanMeDataScopeVO deptMe = new TianquanMeDataScopeVO(
                1L, "control", false, false, 100L, 100L, "dept-lead", "Dept Lead",
                11L, 21L, List.of(), List.of(), List.of(), Set.of("DEPT_MGR"), Set.of("tianji"),
                Set.of("tianji.page.runs"), Set.of(), Map.of("tianji.page.runs", deptScope), Map.of());
        TianjiAgentTianquanSessionBridgeFilter deptBridge = new TianjiAgentTianquanSessionBridgeFilter(
                req -> { throw new AssertionError("HTTP resolver not expected for JWT"); },
                null, verifier, singleProvider((tok, app) -> {
                    assertEquals("tianji", app);
                    return Optional.of(deptMe);
                }));

        MockHttpServletRequest req1 = new MockHttpServletRequest("GET", "/api/tianji/v1/agent-runs");
        req1.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt.serialize());
        AtomicReference<TianquanMeDataScopeVO> seenActor1 = new AtomicReference<>();
        AtomicReference<Rbac3AuthenticationToken> seenAuth1 = new AtomicReference<>();
        deptBridge.doFilter(req1, new MockHttpServletResponse(), (r, s) -> {
            seenActor1.set(TianquanDataScopeContext.currentActor());
            seenAuth1.set((Rbac3AuthenticationToken) SecurityContextHolder.getContext().getAuthentication());
        });
        assertEquals(deptMe, seenActor1.get());
        assertNull(TianquanDataScopeContext.currentActor());
        DataScopeDecision memRead = seenAuth1.get().getPrincipal().snapshot().dataScopes().get(TianjiAgentPermissions.MEMORY_READ);
        DataScopeDecision memWrite = seenAuth1.get().getPrincipal().snapshot().dataScopes().get(TianjiAgentPermissions.MEMORY_WRITE);
        assertEquals(Decision.ALLOW, memRead.decision());
        assertFalse(memRead.allInTenant());
        assertEquals(Set.of("11"), memRead.allowedOrgIds());
        assertEquals(Set.of("21", "22"), memRead.allowedDeptIds());
        assertTrue(memRead.includeSelf());
        assertEquals("100", memRead.selfUserId());
        assertEquals(memRead.allowedDeptIds(), memWrite.allowedDeptIds());

        // 2. SELF via opaque tq_* token
        TianquanMeDataScopeVO selfMe = new TianquanMeDataScopeVO(
                1L, "control", false, false, 100L, 100L, "self-user", "Self User",
                11L, 21L, List.of(), List.of(), List.of(), Set.of("USER"), Set.of("tianji"),
                Set.of("tianji.page.runs"), Set.of(), Map.of("tianji.page.runs", TianquanCompiledScopeVO.selfScope()), Map.of());
        TianjiAgentTianquanSessionBridgeFilter selfBridge = new TianjiAgentTianquanSessionBridgeFilter(
                req -> new TianjiAgentTianquanActor(1L, "control", false, 100L, "self-user", Set.of("tianji")),
                null, null, singleProvider((tok, app) -> Optional.of(selfMe)));
        MockHttpServletRequest req2 = new MockHttpServletRequest("GET", "/api/tianji/v1/agent-runs");
        req2.addHeader(HttpHeaders.AUTHORIZATION, "Bearer tq_self_token");
        AtomicReference<Rbac3AuthenticationToken> seenAuth2 = new AtomicReference<>();
        selfBridge.doFilter(req2, new MockHttpServletResponse(),
                (r, s) -> seenAuth2.set((Rbac3AuthenticationToken) SecurityContextHolder.getContext().getAuthentication()));
        DataScopeDecision selfDecision = seenAuth2.get().getPrincipal().snapshot().dataScopes().get(TianjiAgentPermissions.MEMORY_READ);
        assertEquals(Decision.ALLOW, selfDecision.decision());
        assertFalse(selfDecision.allInTenant());
        assertTrue(selfDecision.allowedDeptIds().isEmpty());
        assertTrue(selfDecision.includeSelf());
        assertEquals("100", selfDecision.selfUserId());

        // 3. SERVICE_ACCESS M2M JWT -> serviceAll without calling provider
        var svcJwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("kid-1").type(new JOSEObjectType("at+jwt")).build(),
                new JWTClaimsSet.Builder()
                        .issuer("https://tianquan.stellar.internal").subject("svc-tianji-process").jwtID("svc-1")
                        .audience("tianji")
                        .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(900)))
                        .claim("sub_type", "CLIENT").claim("tid", 1L).claim("tcode", "control")
                        .claim("client_id", "svc-tianji-process")
                        .build());
        svcJwt.sign(new RSASSASigner(priv));
        TianjiAgentTianquanSessionBridgeFilter svcBridge = new TianjiAgentTianquanSessionBridgeFilter(
                req -> { throw new AssertionError("HTTP resolver not expected"); },
                null, verifier, singleProvider((tok, app) -> {
                    throw new AssertionError("DataScopeProvider must NOT be invoked for SERVICE_ACCESS JWT");
                }));
        MockHttpServletRequest req3 = new MockHttpServletRequest("GET", "/api/tianji/v1/agent-runs");
        req3.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + svcJwt.serialize());
        AtomicReference<TianquanMeDataScopeVO> seenSvcActor = new AtomicReference<>();
        AtomicReference<Rbac3AuthenticationToken> seenSvcAuth = new AtomicReference<>();
        svcBridge.doFilter(req3, new MockHttpServletResponse(), (r, s) -> {
            seenSvcActor.set(TianquanDataScopeContext.currentActor());
            seenSvcAuth.set((Rbac3AuthenticationToken) SecurityContextHolder.getContext().getAuthentication());
        });
        assertNotNull(seenSvcActor.get());
        assertTrue(seenSvcActor.get().serviceAccount());
        assertTrue(seenSvcAuth.get().getPrincipal().snapshot().dataScopes().get(TianjiAgentPermissions.MEMORY_READ).allInTenant());
    }

    @Test
    void aopEnforcesMenuWriteAndHttp403AcrossAgentControllersIncludingContextSnapshot() {
        AgentLedgerService ledger = mock(AgentLedgerService.class);
        AgentSessionManager sessions = mock(AgentSessionManager.class);
        TianjiAgentAccess access = mock(TianjiAgentAccess.class);
        TrustedAgentActor actor = TrustedAgentActor.verified(1L, TrustedAgentActor.SubjectType.USER,
                "alice", "https://tianquan.stellar.internal/tenants/1");
        when(access.require(any())).thenReturn(new TianjiAgentAccess.Authorized(actor, NOW.plusSeconds(60)));
        AtomicReference<TianquanCompiledScopeVO> seenScopeInLedger = new AtomicReference<>();
        when(ledger.list(any(), any())).thenAnswer(inv -> {
            seenScopeInLedger.set(TianquanDataScopeContext.currentQueryScope());
            return new AgentRunPageDTO(List.of(new AgentRunDTO(
                    "run-1", "research", 1, null, AgentRunStatusEnum.COMPLETED, null,
                    false, 1, 1, 1, NOW.plusSeconds(60), NOW, NOW)), null);
        });
        when(ledger.contextSnapshots(any(), any())).thenReturn(new AgentContextSnapshotPageDTO(List.of(), null));
        doThrow(new TianquanDataScopeAccessDeniedException("DATA_SCOPE_WRITE_FORBIDDEN", "out of scope"))
                .when(sessions).delete(any(), any());

        AtomicReference<TianquanMeDataScopeVO> currentUser = new AtomicReference<>();

        new WebApplicationContextRunner()
                .withUserConfiguration(AgentDataScopeTestWeb.class)
                .withPropertyValues("stellar.tianji.agent.api.enabled=true",
                        "stellar.tianji.agent.context.snapshots.enabled=true",
                        "stellar.tianji.agent.storage.enabled=true",
                        "stellar.tianji.agent.recovery-diagnostics.enabled=true")
                .withBean(AgentLedgerService.class, () -> ledger)
                .withBean(AgentSessionManager.class, () -> sessions)
                .withBean(TianjiAgentAccess.class, () -> access)
                .withBean(TianquanAuthProperties.class, () -> {
                    var p = new TianquanAuthProperties();
                    p.getDataScope().setAppCode("tianji");
                    return p;
                })
                .withBean(TianquanDataScopeProvider.class, () -> (token, app) -> Optional.ofNullable(currentUser.get()))
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    MockMvc mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context.getSourceApplicationContext()).build();

                    // 1. Missing menu tianji.page.runs -> HTTP 403 TIANJI_PERMISSION_DENIED
                    currentUser.set(new TianquanMeDataScopeVO(
                            1L, "control", false, false, 42L, 42L, "alice", "Alice",
                            10L, 20L, List.of(), List.of(), List.of(), Set.of("USER"), Set.of("tianji"),
                            Set.of(), Set.of(), Map.of(), Map.of()));
                    mvc.perform(get("/api/tianji/v1/agent-runs").header(HttpHeaders.AUTHORIZATION, "Bearer tq_no_menu"))
                            .andExpect(status().isForbidden())
                            .andExpect(jsonPath("$.code").value("TIANJI_PERMISSION_DENIED"));
                    mvc.perform(get("/api/tianji/v1/agent-runs/run-1/context-snapshots")
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer tq_no_menu"))
                            .andExpect(status().isForbidden())
                            .andExpect(jsonPath("$.code").value("TIANJI_PERMISSION_DENIED"));

                    // 2. Allowed menu with DEPT_AND_SUB -> HTTP 200 and scope active inside service
                    TianquanCompiledScopeVO deptScope = TianquanCompiledScopeVO.of("DEPT_AND_SUB", false, false, List.of(10L), List.of(20L, 21L));
                    currentUser.set(new TianquanMeDataScopeVO(
                            1L, "control", false, false, 42L, 42L, "alice", "Alice",
                            10L, 20L, List.of(), List.of(), List.of(), Set.of("USER"), Set.of("tianji"),
                            Set.of("tianji.page.runs"), Set.of(), Map.of("tianji.page.runs", deptScope), Map.of()));
                    mvc.perform(get("/api/tianji/v1/agent-runs").header(HttpHeaders.AUTHORIZATION, "Bearer tq_dept"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.items[0].runId").value("run-1"));
                    assertEquals(deptScope, seenScopeInLedger.get());
                    mvc.perform(get("/api/tianji/v1/agent-runs/run-1/context-snapshots")
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer tq_dept"))
                            .andExpect(status().isOk());

                    // 3. Out-of-scope write (TianquanDataScopeAccessDeniedException from repo/service) -> HTTP 403
                    mvc.perform(delete("/api/tianji/v1/agent-sessions").param("sessionId", "sess-other")
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer tq_dept")
                                    .accept(MediaType.APPLICATION_JSON))
                            .andExpect(status().isForbidden())
                            .andExpect(jsonPath("$.code").value("TIANJI_PERMISSION_DENIED"));
                });
    }

    @Test
    void m2mAndInternalAgentControllersRemainUnscoped() {
        assertNull(LinkedAgentDispatchController.class.getAnnotation(TianquanDataScope.class));
        assertNull(LinkedAgentRuntimeController.class.getAnnotation(TianquanDataScope.class));
        assertNull(AgentRuntimeTemplateController.class.getAnnotation(TianquanDataScope.class));
        assertNull(AgentCurrentPermissionController.class.getAnnotation(TianquanDataScope.class));
        assertNotNull(AgentRunController.class.getAnnotation(TianquanDataScope.class));
        assertNotNull(AgentRunSseController.class.getAnnotation(TianquanDataScope.class));
        assertNotNull(AgentContextSnapshotController.class.getAnnotation(TianquanDataScope.class));
        assertNotNull(AgentRecoveryDispositionController.class.getAnnotation(TianquanDataScope.class));
        assertNotNull(AgentSessionController.class.getAnnotation(TianquanDataScope.class));
    }

    @EnableWebMvc
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    @Import({AgentRunController.class, AgentContextSnapshotController.class, AgentRecoveryDispositionController.class,
            AgentSessionController.class, AgentApiErrors.class})
    static class AgentDataScopeTestWeb {
        @Bean
        static org.springframework.aop.Advisor testTianquanDataScopeAdvisor(
                ObjectProvider<TianquanDataScopeProvider> providers,
                ObjectProvider<TianquanAuthProperties> properties) {
            return TianquanAuthAutoConfiguration.tianquanDataScopeAdvisor(providers, properties);
        }
    }
}
