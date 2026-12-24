package top.egon.cola.platform.tianji.agent.infrastructure.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UrlPathHelper;
import top.egon.cola.component.yuheng.openapi.webmvc.YuhengHttpPayloadAuditFilter;

import java.io.IOException;

/** Keep HTTP identity, timing and status. Only the permissioned observation channel may retain Agent content. */
@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "egon.cola.component.yuheng.audit-log", name = "enabled",
        havingValue = "true", matchIfMissing = true)
public final class TianjiAgentPayloadAuditFilter extends YuhengHttpPayloadAuditFilter {
    public TianjiAgentPayloadAuditFilter(
            @Value("${egon.cola.component.yuheng.openapi.application-code:${spring.application.name:tianji-agent-api}}")
            String serviceName,
            @Value("${egon.cola.component.yuheng.audit-log.max-body-bytes:8192}") int maxBodyBytes,
            ObjectProvider<ObjectMapper> mapper) {
        super(serviceName, maxBodyBytes, mapper.getIfAvailable(ObjectMapper::new));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        if (!path.startsWith("/api/tianji/v1/agent-") && !path.startsWith("/api/tianji/v2/agent-process-dispatches/")) {
            super.doFilterInternal(request, response, chain);
            return;
        }
        // Never pass an Agent body through the audit tees, even when authentication rejects an unread request.
        // Only the audit view hides the length to suppress the starter's drainUnreadSmallTextPayload fallback.
        var metadata = new HttpServletRequestWrapper(request) {
            @Override public long getContentLengthLong() {
                return -1L;
            }
        };
        super.doFilterInternal(metadata, response, (unusedRequest, unusedResponse) -> chain.doFilter(request, response));
    }
}
