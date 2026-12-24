package top.egon.cola.platform.tianji.agent.infrastructure.security.tianquan;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import top.egon.cola.platform.tianji.agent.adapter.security.TianjiAgentPermissions;
import top.egon.cola.platform.tianji.agent.application.security.VerifiedAgentIssuerFilter;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3AuthenticationToken;

import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TianjiAgentTianquanSessionBridgeFilterTest {

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void bridgesOpaqueTokenIntoRbac3AuthAndPreservesVerifiedIssuer() throws Exception {
        TianjiAgentTianquanActorResolver resolver = req -> new TianjiAgentTianquanActor(
                1L, "control", true, 100L, "admin", Set.of("tianji"));
        TianjiAgentTianquanSessionBridgeFilter bridge = new TianjiAgentTianquanSessionBridgeFilter(resolver, null);
        VerifiedAgentIssuerFilter issuerFilter = new VerifiedAgentIssuerFilter();

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/tianji/v1/agent-runs");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer tq_tianji_agent_token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<HttpServletRequest> seenRequest = new AtomicReference<>();
        AtomicReference<Object> seenAuth = new AtomicReference<>();
        AtomicReference<Object> seenIssuerAttr = new AtomicReference<>();
        FilterChain chain = (req, res) -> issuerFilter.doFilter(req, res, (innerReq, innerRes) -> {
            seenRequest.set((HttpServletRequest) innerReq);
            seenAuth.set(SecurityContextHolder.getContext().getAuthentication());
            seenIssuerAttr.set(innerReq.getAttribute(VerifiedAgentIssuerFilter.class.getName() + ".issuer"));
        });

        bridge.doFilter(request, response, chain);

        assertEquals(200, response.getStatus());
        assertNotNull(seenRequest.get());
        assertNull(seenRequest.get().getHeader(HttpHeaders.AUTHORIZATION));
        Rbac3AuthenticationToken auth = assertInstanceOf(Rbac3AuthenticationToken.class, seenAuth.get());
        assertTrue(auth.isAuthenticated());
        assertEquals("1", auth.getPrincipal().identity().tenantId());
        assertEquals("https://tianquan.stellar.internal/tenants/1", seenIssuerAttr.get());
        assertTrue(auth.getPrincipal().snapshot().permissions().contains(TianjiAgentPermissions.READ));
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
                        "sid-a1", "at-a1", null, 0L, "rt-a1", null, 0L,
                        now.plusSeconds(900).toString(), now.plusSeconds(86400).toString(), now.toString(),
                        "127.0.0.1", "Test", "control", "stellar-tester", true, 10L, 1L),
                86400L);

        var userJwt = new com.nimbusds.jwt.SignedJWT(
                new com.nimbusds.jose.JWSHeader.Builder(com.nimbusds.jose.JWSAlgorithm.RS256)
                        .keyID("kid-1").type(new com.nimbusds.jose.JOSEObjectType("at+jwt")).build(),
                new com.nimbusds.jwt.JWTClaimsSet.Builder()
                        .issuer("https://tianquan.stellar.internal")
                        .subject("100")
                        .jwtID("at-a1")
                        .issueTime(java.util.Date.from(now))
                        .expirationTime(java.util.Date.from(now.plusSeconds(900)))
                        .claim("sub_type", "USER")
                        .claim("tid", 1L)
                        .claim("tcode", "control")
                        .claim("ch", "web")
                        .claim("sid", "sid-a1")
                        .claim("uname", "stellar-tester")
                        .claim("sa", true)
                        .build());
        userJwt.sign(new com.nimbusds.jose.crypto.RSASSASigner(priv));

        TianjiAgentTianquanActorResolver failingResolver = req -> {
            throw new AssertionError("HTTP actorResolver must NOT be invoked for Tianquan JWT");
        };
        TianjiAgentTianquanSessionBridgeFilter bridge = new TianjiAgentTianquanSessionBridgeFilter(
                failingResolver, null, verifier);
        VerifiedAgentIssuerFilter issuerFilter = new VerifiedAgentIssuerFilter();

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/tianji/v1/agent-runs");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt.serialize());
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<Object> seenAuth = new AtomicReference<>();
        AtomicReference<Object> seenIssuer = new AtomicReference<>();
        bridge.doFilter(request, response, (req, res) -> issuerFilter.doFilter(req, res, (innerReq, innerRes) -> {
            seenAuth.set(SecurityContextHolder.getContext().getAuthentication());
            seenIssuer.set(innerReq.getAttribute(VerifiedAgentIssuerFilter.class.getName() + ".issuer"));
        }));

        assertEquals(200, response.getStatus());
        Rbac3AuthenticationToken auth = assertInstanceOf(Rbac3AuthenticationToken.class, seenAuth.get());
        assertEquals("stellar-tester", auth.getPrincipal().identity().subject());
        assertEquals("https://tianquan.stellar.internal/tenants/1", seenIssuer.get());
    }

    @Test
    void allowsPortalSubscribedUserOnChatAndCatalogPathsWhileBlockingRawRunEndpoints() throws Exception {
        TianjiAgentTianquanActorResolver portalOnlyResolver = req -> new TianjiAgentTianquanActor(
                1L, "control", false, 200L, "portal-user", Set.of("portal"));
        TianjiAgentTianquanSessionBridgeFilter bridge = new TianjiAgentTianquanSessionBridgeFilter(
                portalOnlyResolver, null);

        MockHttpServletRequest chatReq = new MockHttpServletRequest("GET", "/api/tianji/v1/agent-runs/chats");
        chatReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer tq_portal_user_token");
        MockHttpServletResponse chatRes = new MockHttpServletResponse();
        AtomicReference<Object> seenChatAuth = new AtomicReference<>();
        bridge.doFilter(chatReq, chatRes, (req, res) ->
                seenChatAuth.set(SecurityContextHolder.getContext().getAuthentication()));
        assertEquals(200, chatRes.getStatus());
        assertInstanceOf(Rbac3AuthenticationToken.class, seenChatAuth.get());

        SecurityContextHolder.clearContext();

        MockHttpServletRequest rawRunsReq = new MockHttpServletRequest("GET", "/api/tianji/v1/agent-runs");
        rawRunsReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer tq_portal_user_token");
        MockHttpServletResponse rawRunsRes = new MockHttpServletResponse();
        bridge.doFilter(rawRunsReq, rawRunsRes, (req, res) -> { });
        assertEquals(403, rawRunsRes.getStatus());
    }
}
