package top.egon.cola.platform.tianji.agent.infrastructure.security;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import top.egon.cola.component.yuheng.openapi.webmvc.YuhengHttpPayloadAuditAutoConfiguration;
import top.egon.cola.component.yuheng.openapi.webmvc.YuhengHttpPayloadAuditFilter;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

public class TianjiAgentPayloadAuditTest {
    private static final String INPUT = "{\"text\":\"synthetic-request-content\"}";
    private static final String OUTPUT = "{\"source\":\"synthetic-response-content\"}";
    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withUserConfiguration(TianjiAgentPayloadAuditFilter.class)
            .withConfiguration(AutoConfigurations.of(YuhengHttpPayloadAuditAutoConfiguration.class))
            .withPropertyValues("spring.application.name=tianji-agent-api");

    @ParameterizedTest
    @ValueSource(strings = {"/api/tianji/v1/agent-runs", "/api/tianji/v1/agent-runs/chats",
            "/api/tianji/v1/agent-runs/chats/chat-1/workspace", "/api/tianji/v1/agent-sessions/1",
            "/api/tianji/v1/%61gent-runs;v=1/chats/chat-1/messages:stream",
            "/api/tianji/v2/agent-process-dispatches/submit"})
    public void auditsMetadataWithoutCopyingChatOrWorkspaceBodies(String path) {
        runner.run(context -> {
            assertThat(context).hasSingleBean(YuhengHttpPayloadAuditFilter.class);
            var filter = context.getBean(YuhengHttpPayloadAuditFilter.class);
            assertThat(context.getBean("yuhengHttpPayloadAuditFilterRegistration", FilterRegistrationBean.class)
                    .getFilter()).isSameAs(filter);
            var message = audit(filter, path, true, 201);
            assertThat(message).doesNotContain("synthetic-request-content", "synthetic-response-content");
            var event = new ObjectMapper().readTree(message.substring(YuhengHttpPayloadAuditFilter.HTTP_AUDIT_MARKER_PREFIX.length()));
            assertThat(event.path("service").asText()).isEqualTo("tianji-agent-api");
            assertThat(event.path("path").asText()).isEqualTo("/ctx" + path);
            assertThat(event.path("httpStatus").asInt()).isEqualTo(201);
            assertThat(event.path("durationMs").asLong()).isNotNegative();
        });
    }

    @Test
    public void rejectedRequestCannotBeCapturedByUnreadPayloadDrain() {
        runner.run(context -> assertThat(audit(context.getBean(YuhengHttpPayloadAuditFilter.class),
                "/api/tianji/v1/agent-runs/chats", false, 403))
                .doesNotContain("synthetic-request-content", "synthetic-response-content"));
    }

    @Test
    public void retainsStandardAuditElsewhereAndHonorsStarterSwitch() {
        runner.run(context -> assertThat(audit(context.getBean(YuhengHttpPayloadAuditFilter.class),
                "/api/v1/authorization/effective-permissions", true, 200))
                .contains("synthetic-request-content", "synthetic-response-content"));
        runner.withPropertyValues("egon.cola.component.yuheng.audit-log.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(YuhengHttpPayloadAuditFilter.class));
    }

    private String audit(YuhengHttpPayloadAuditFilter filter, String path, boolean consume, int status) throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(YuhengHttpPayloadAuditFilter.AUDIT_LOGGER_NAME);
        var messages = new ListAppender<ILoggingEvent>();
        messages.start();
        logger.addAppender(messages);
        try {
            var request = new MockHttpServletRequest("POST", "/ctx" + path);
            request.setContextPath("/ctx");
            request.setContentType(MediaType.APPLICATION_JSON_VALUE);
            request.setContent(INPUT.getBytes(StandardCharsets.UTF_8));
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> {
                if (consume) {
                    assertThat(new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(INPUT);
                }
                ((HttpServletResponse) res).setStatus(status);
                res.setContentType(MediaType.APPLICATION_JSON_VALUE);
                res.getOutputStream().write(OUTPUT.getBytes(StandardCharsets.UTF_8));
            });
            assertThat(response.getContentAsString()).isEqualTo(OUTPUT);
            assertThat(messages.list).hasSize(1);
            return messages.list.getFirst().getFormattedMessage();
        } finally {
            logger.detachAppender(messages);
            messages.stop();
        }
    }
}
