package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import top.egon.cola.platform.tianquan.shoubing.starter.security.VerifiedUserTokenCarrier;

/** Explicit test identity and source-authority fixtures for local HTTP model tests. */
public final class TianjiRagTestFixtures {
    private TianjiRagTestFixtures() { }

    public static void authorizeRequest() {
        var request = new MockHttpServletRequest();
        VerifiedUserTokenCarrier.set(request, "verified-rag-test-user");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    public static void evidenceAuthority(HttpServer server, ObjectMapper mapper) {
        server.createContext("/api/v1/yuheng/admin/workspace/evidence/validate", exchange -> {
            var input = mapper.readTree(exchange.getRequestBody().readAllBytes());
            var output = mapper.createObjectNode();
            output.set("validSources", input.path("sources"));
            output.put("invalidCount", 0);
            byte[] bytes = mapper.writeValueAsBytes(output);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
    }

    public static void clearRequest() { RequestContextHolder.resetRequestAttributes(); }
}
