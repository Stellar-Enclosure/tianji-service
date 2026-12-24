package top.egon.cola.platform.tianji.process.infrastructure.security.tianquan;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessAutomationController;
import top.egon.cola.platform.tianji.process.application.security.TianjiProcessAccess;
import top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions;
import top.egon.cola.platform.tianji.process.application.security.VerifiedProcessIssuerFilter;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.CatalogScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.DefinitionLifecycle;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionMode;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionRequirement;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceAccess;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.starter.autoconfigure.Rbac3StarterAutoConfiguration;
import top.egon.cola.platform.tianquan.jianshen.starter.autoconfigure.Rbac3StarterProperties;
import top.egon.cola.platform.tianquan.jianshen.starter.cache.AuthorizationSnapshotLoader;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionExecutionGuard;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionPolicyRegistry;
import top.egon.cola.platform.tianquan.jianshen.starter.security.CurrentRbac3User;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3AuthenticationToken;
import top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal;

import java.net.URL;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.AUTOMATION_INSTANCE_GET_API;
import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.AUTOMATION_NODE_EXECUTION_LIST_API;
import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.OBSERVE;
import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.OBSERVE_SCOPE;
import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.READ;
import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.READ_SCOPE;

class TianjiProcessTianquanSessionBridgeFilterTest {

    private static final Clock CLOCK = Clock.systemUTC();
    private static final CatalogScope SCOPE = new CatalogScope("1", "1", "xingyuan", "tianji", "default", "test");
    private static final String ARTIFACT_DIGEST = "a".repeat(64);

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void includesOnlyRuntimeRegisteredResourcesEvenWhenFilterPrecedesRegistryPopulation() throws Exception {
        PermissionPolicyRegistry registry = noManifestRegistry();
        TianjiProcessTianquanSessionBridgeFilter bridge = bridge(registry);
        TianjiProcessAccess access = access(registry);

        withBridgedActor(bridge, auth -> {
            assertTrue(auth.getPrincipal().snapshot().resourceCodes().isEmpty());
            assertThrows(AccessDeniedException.class, access::observeAutomationInstance);
        });

        // This is the same Starter singleton callback that registers controller annotations after security setup.
        var handlerMapping = mock(RequestMappingHandlerMapping.class);
        var mapping = RequestMappingInfo.paths(ProcessAutomationController.INSTANCE_PATH).methods(RequestMethod.GET).build();
        var handler = new HandlerMethod(mock(ProcessAutomationController.class), ProcessAutomationController.class
                .getMethod("getAutomationInstance", String.class, HttpServletRequest.class));
        when(handlerMapping.getHandlerMethods()).thenReturn(Map.of(mapping, handler));
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("handlerMapping", handlerMapping);
        new Rbac3StarterAutoConfiguration().runtimePermissionPolicyPopulator(registry,
                beans.getBeanProvider(RequestMappingHandlerMapping.class)).afterSingletonsInstantiated();
        assertEquals(ResourceAccess.PROTECTED, registry.require(AUTOMATION_INSTANCE_GET_API, ResourceType.API).access());

        withBridgedActor(bridge, auth -> {
            assertEquals(Set.of(AUTOMATION_INSTANCE_GET_API), auth.getPrincipal().snapshot().resourceCodes());
            assertTrue(access.observeAutomationInstance().permit().observe());
            assertThrows(AccessDeniedException.class, access::observeAutomationNodes);
        });
    }

    @Test
    void compiledManifestRemainsAuthoritativeWhenRuntimeResourcesArePresent() throws Exception {
        var manifest = new PermissionManifest("1.0", new PermissionManifest.Application("xingyuan", "tianji"),
                new PermissionManifest.Producer("tianji-process-java", PermissionManifest.ProducerKind.JAVA,
                        PermissionManifest.SnapshotMode.FULL, List.of("tianji.api.process."), List.of("process-server"),
                        List.of("process-server"), false),
                new PermissionManifest.Artifact("tianji-service", "a".repeat(40), "build-1", "1"),
                List.of(), List.of(READ, OBSERVE),
                List.of(observationResource(AUTOMATION_INSTANCE_GET_API, ProcessAutomationController.INSTANCE_PATH)),
                List.of(), List.of());
        var registry = new PermissionPolicyRegistry(manifest, ARTIFACT_DIGEST, CLOCK, List.of(SCOPE));
        assertTrue(registry.isManifestLoaded());
        var bridge = bridge(registry);
        registry.registerRuntimeResource(observationResource(AUTOMATION_NODE_EXECUTION_LIST_API,
                ProcessAutomationController.INSTANCE_PATH + "/node-executions"));
        var access = access(registry);

        withBridgedActor(bridge, auth -> {
            assertEquals(Set.of(AUTOMATION_INSTANCE_GET_API), auth.getPrincipal().snapshot().resourceCodes());
            assertTrue(access.observeAutomationInstance().permit().observe());
            assertThrows(IllegalStateException.class, access::observeAutomationNodes);
        });
    }

    private static PermissionPolicyRegistry noManifestRegistry() {
        // Isolate this case even when a previous permission-producer package left a manifest on the classpath.
        Thread thread = Thread.currentThread();
        ClassLoader original = thread.getContextClassLoader();
        try {
            thread.setContextClassLoader(new ClassLoader(original) {
                @Override
                public URL getResource(String name) {
                    return PermissionPolicyRegistry.MANIFEST_RESOURCE.equals(name) ? null : super.getResource(name);
                }
            });
            var registry = PermissionPolicyRegistry.load(new ObjectMapper(), ARTIFACT_DIGEST, CLOCK,
                    List.of(SCOPE), Set.of(), Set.of(), false);
            assertFalse(registry.isManifestLoaded());
            return registry;
        } finally {
            thread.setContextClassLoader(original);
        }
    }

    private static TianjiProcessTianquanSessionBridgeFilter bridge(PermissionPolicyRegistry registry) {
        return new TianjiProcessTianquanSessionBridgeFilter(req -> new TianjiProcessTianquanActor(
                1L, "control", true, 100L, "admin", Set.of("tianji")), registry);
    }

    private static TianjiProcessAccess access(PermissionPolicyRegistry registry) {
        var loader = mock(AuthorizationSnapshotLoader.class);
        when(loader.load(any())).thenAnswer(invocation -> TianjiProcessTianquanSessionBridgeFilter.getBridgedSnapshot(
                invocation.<IdentityPrincipal>getArgument(0).tokenId()));
        var scopes = new Rbac3StarterProperties.UserScopePolicyProperties().setEnabled(true)
                .setPermissionScopes(Map.of(READ, Set.of(READ_SCOPE), OBSERVE, Set.of(OBSERVE_SCOPE)));
        return new TianjiProcessAccess(new PermissionExecutionGuard(registry, new CurrentRbac3User(), loader, null, scopes), CLOCK);
    }

    private static PermissionManifest.ResourceDefinition observationResource(String key, String path) {
        return new PermissionManifest.ResourceDefinition(key, ResourceType.API,
                Map.of("methods", List.of("GET"), "paths", List.of(path)), ResourceAccess.PROTECTED,
                new PermissionRequirement(PermissionMode.ANY, List.of(READ, OBSERVE)), null,
                List.of(PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE),
                List.of(READ_SCOPE, OBSERVE_SCOPE), new PermissionManifest.I18nReference("tianji.process.permissions", "api.observation"),
                DefinitionLifecycle.ACTIVE);
    }

    private static void withBridgedActor(TianjiProcessTianquanSessionBridgeFilter bridge,
                                         Consumer<Rbac3AuthenticationToken> check) throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/tianji/v2/process-instances/instance-1");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer tq_tianji_process_token");
        var response = new MockHttpServletResponse();
        var issuerFilter = new VerifiedProcessIssuerFilter();
        try {
            bridge.doFilter(request, response, (req, res) -> issuerFilter.doFilter(req, res, (innerReq, innerRes) -> {
                RequestContextHolder.setRequestAttributes(new ServletRequestAttributes((HttpServletRequest) innerReq));
                check.accept(assertInstanceOf(Rbac3AuthenticationToken.class, SecurityContextHolder.getContext().getAuthentication()));
            }));
            assertEquals(200, response.getStatus());
        } finally {
            RequestContextHolder.resetRequestAttributes();
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void bridgesOpaqueTokenIntoRbac3AuthWithDataScopeAndVerifiedIssuer() throws Exception {
        TianjiProcessTianquanActorResolver resolver = req -> new TianjiProcessTianquanActor(
                1L, "control", true, 100L, "admin", Set.of("tianji"));
        TianjiProcessTianquanSessionBridgeFilter bridge = new TianjiProcessTianquanSessionBridgeFilter(resolver, null);
        VerifiedProcessIssuerFilter issuerFilter = new VerifiedProcessIssuerFilter();

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/tianji/v2/process-drafts");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer tq_tianji_process_token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<HttpServletRequest> seenRequest = new AtomicReference<>();
        AtomicReference<Object> seenAuth = new AtomicReference<>();
        AtomicReference<Object> seenIssuerAttr = new AtomicReference<>();
        FilterChain chain = (req, res) -> issuerFilter.doFilter(req, res, (innerReq, innerRes) -> {
            seenRequest.set((HttpServletRequest) innerReq);
            seenAuth.set(SecurityContextHolder.getContext().getAuthentication());
            seenIssuerAttr.set(innerReq.getAttribute(VerifiedProcessIssuerFilter.class.getName() + ".issuer"));
        });

        bridge.doFilter(request, response, chain);

        assertEquals(200, response.getStatus());
        assertNotNull(seenRequest.get());
        assertNull(seenRequest.get().getHeader(HttpHeaders.AUTHORIZATION));
        Rbac3AuthenticationToken auth = assertInstanceOf(Rbac3AuthenticationToken.class, seenAuth.get());
        assertTrue(auth.isAuthenticated());
        assertEquals("1", auth.getPrincipal().identity().tenantId());
        assertEquals("https://tianquan.stellar.internal/tenants/1", seenIssuerAttr.get());
        assertTrue(auth.getPrincipal().snapshot().permissions().contains(TianjiProcessPermissions.READ));
        assertTrue(auth.getPrincipal().snapshot().dataScopes().get(TianjiProcessPermissions.DATA_READ).allInTenant());
    }

    @Test
    void verifiesTianquanUserAndServiceJwtLocallyWithoutHttpCallback() throws Exception {
        var kpGen = java.security.KeyPairGenerator.getInstance("RSA");
        kpGen.initialize(2048);
        var kp = kpGen.generateKeyPair();
        var pub = (java.security.interfaces.RSAPublicKey) kp.getPublic();
        var priv = (java.security.interfaces.RSAPrivateKey) kp.getPrivate();

        var props = new top.egon.cola.platform.tianquan.auth.starter.TianquanAuthProperties();
        props.setIssuer("https://tianquan.stellar.internal");
        var sessionStore = new top.egon.cola.platform.tianquan.auth.starter.InMemoryTianquanSessionStore();
        var verifier = new top.egon.cola.platform.tianquan.auth.starter.TianquanJwtVerifier(
                props, sessionStore, () -> java.util.Map.of("kid-1", pub), java.time.Clock.systemUTC());

        java.time.Instant now = java.time.Instant.now();
        sessionStore.saveSession(1L, 100L, "web",
                new top.egon.cola.platform.tianquan.auth.starter.TianquanSessionRecordVO(
                        "sid-p1", "at-p1", null, 0L, "rt-p1", null, 0L,
                        now.plusSeconds(900).toString(), now.plusSeconds(86400).toString(), now.toString(),
                        "127.0.0.1", "Test", "control", "stellar-tester", true, 10L, 1L),
                86400L);

        var userJwt = new com.nimbusds.jwt.SignedJWT(
                new com.nimbusds.jose.JWSHeader.Builder(com.nimbusds.jose.JWSAlgorithm.RS256)
                        .keyID("kid-1").type(new com.nimbusds.jose.JOSEObjectType("at+jwt")).build(),
                new com.nimbusds.jwt.JWTClaimsSet.Builder()
                        .issuer("https://tianquan.stellar.internal")
                        .subject("100")
                        .jwtID("at-p1")
                        .issueTime(java.util.Date.from(now))
                        .expirationTime(java.util.Date.from(now.plusSeconds(900)))
                        .claim("sub_type", "USER")
                        .claim("tid", 1L)
                        .claim("tcode", "control")
                        .claim("ch", "web")
                        .claim("sid", "sid-p1")
                        .claim("uname", "stellar-tester")
                        .claim("sa", true)
                        .build());
        userJwt.sign(new com.nimbusds.jose.crypto.RSASSASigner(priv));

        TianjiProcessTianquanActorResolver failingResolver = req -> {
            throw new AssertionError("HTTP actorResolver must NOT be invoked for Tianquan JWT");
        };
        TianjiProcessTianquanSessionBridgeFilter bridge = new TianjiProcessTianquanSessionBridgeFilter(
                failingResolver, null, verifier);
        VerifiedProcessIssuerFilter issuerFilter = new VerifiedProcessIssuerFilter();

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/tianji/v2/process-drafts");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt.serialize());
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<Object> seenAuth = new AtomicReference<>();
        AtomicReference<Object> seenIssuer = new AtomicReference<>();
        bridge.doFilter(request, response, (req, res) -> issuerFilter.doFilter(req, res, (innerReq, innerRes) -> {
            seenAuth.set(SecurityContextHolder.getContext().getAuthentication());
            seenIssuer.set(innerReq.getAttribute(VerifiedProcessIssuerFilter.class.getName() + ".issuer"));
        }));

        assertEquals(200, response.getStatus());
        Rbac3AuthenticationToken auth = assertInstanceOf(Rbac3AuthenticationToken.class, seenAuth.get());
        assertEquals("stellar-tester", auth.getPrincipal().identity().subject());
        assertEquals("https://tianquan.stellar.internal/tenants/1", seenIssuer.get());
    }
}
