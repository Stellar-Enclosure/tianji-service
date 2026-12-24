package top.egon.cola.platform.tianji.agent.infrastructure.security;


import top.egon.cola.platform.tianji.agent.starter.TianjiAgentApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.web.SecurityFilterChain;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentLedgerService;
import top.egon.cola.platform.tianji.agent.infrastructure.session.AgentSessionManager;
import top.egon.cola.platform.tianji.agent.starter.TianjiAgentApplication;
import top.egon.cola.platform.tianji.agent.adapter.api.AgentCheckpointResumeController;
import top.egon.cola.platform.tianji.agent.adapter.api.AgentRunController;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionExecutionGuard;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.CurrentEffectivePermissionView;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpEndpointAuthenticationPolicy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

public class TianjiSecurityConfigurationTest {
    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withUserConfiguration(TianjiAgentApplication.class)
            .withPropertyValues("spring.autoconfigure.exclude=org.redisson.spring.starter.RedissonAutoConfigurationV4",
                    "egon.cola.component.id.enabled=false", "egon.cola.component.dtp.enabled=false", "egon.cola.component.cache.enabled=false",
                    "egon.cola.platform.tianquan.shoubing.register-filter=false",
                    "egon.cola.platform.tianquan.jianshen.register-filter=false");

    @Test
    public void default_web_context_does_not_install_agent_endpoints() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(SecurityFilterChain.class);
            assertThat(context).doesNotHaveBean(AgentRunController.class);
            assertThat(context).doesNotHaveBean(AgentCheckpointResumeController.class);
        });
    }

    @Test
    public void enabling_api_without_both_identity_filters_fails_closed() {
        runner.withPropertyValues("stellar.tianji.agent.api.enabled=true")
                .withBean(AgentLedgerService.class, () -> mock(AgentLedgerService.class))
                .withBean(AgentSessionManager.class, () -> mock(AgentSessionManager.class))
                .withBean(PermissionExecutionGuard.class, () -> mock(PermissionExecutionGuard.class))
                .withBean(CurrentEffectivePermissionView.class, () -> mock(CurrentEffectivePermissionView.class))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasRootCauseMessage(
                            "Tianji Agent API requires both identity and permission filters in its security chain");
                });
    }

    @Test
    public void identity_policy_distinguishes_shared_agent_paths_from_user_only_paths() {
        var policy = new TianjiAgentSecurityConfiguration().tianjiEndpointAuthenticationPolicy();
        assertThat(policy.requirement(new MockHttpServletRequest("GET", "/api/tianji/v1/agent-runs/run-1")))
                .isEqualTo(IdpEndpointAuthenticationPolicy.Requirement.USER_OR_SERVICE);
        assertThat(policy.requirement(new MockHttpServletRequest("DELETE", "/api/tianji/v1/agent-sessions")))
                .isEqualTo(IdpEndpointAuthenticationPolicy.Requirement.USER_OR_SERVICE);
        assertThat(policy.requirement(new MockHttpServletRequest("POST", "/api/tianji/v1/memories/retrieve")))
                .isEqualTo(IdpEndpointAuthenticationPolicy.Requirement.USER_OR_SERVICE);
        assertThat(policy.requirement(new MockHttpServletRequest("GET", "/actuator/health")))
                .isEqualTo(IdpEndpointAuthenticationPolicy.Requirement.PUBLIC);
        assertThat(policy.requirement(new MockHttpServletRequest("GET", "/actuator/prometheus")))
                .isEqualTo(IdpEndpointAuthenticationPolicy.Requirement.PUBLIC);
        assertThat(policy.requirement(new MockHttpServletRequest("POST", AgentCheckpointResumeController.PATH)))
                .isEqualTo(IdpEndpointAuthenticationPolicy.Requirement.USER);
        assertThat(policy.requirement(new MockHttpServletRequest("GET", "/unclassified")))
                .isEqualTo(IdpEndpointAuthenticationPolicy.Requirement.USER);
    }
}
