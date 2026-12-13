package top.egon.cola.platform.tianji.process.server.security.tianquan;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import top.egon.cola.platform.tianji.process.server.security.TianjiProcessPermissions;
import top.egon.cola.platform.tianji.process.server.security.VerifiedProcessIssuerFilter;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3AuthenticationToken;

import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TianjiProcessTianquanSessionBridgeFilterTest {

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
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
}
