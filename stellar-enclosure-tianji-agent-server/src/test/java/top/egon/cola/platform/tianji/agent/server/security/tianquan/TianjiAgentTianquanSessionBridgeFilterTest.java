package top.egon.cola.platform.tianji.agent.server.security.tianquan;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import top.egon.cola.platform.tianji.agent.server.security.TianjiAgentPermissions;
import top.egon.cola.platform.tianji.agent.server.security.VerifiedAgentIssuerFilter;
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
}
