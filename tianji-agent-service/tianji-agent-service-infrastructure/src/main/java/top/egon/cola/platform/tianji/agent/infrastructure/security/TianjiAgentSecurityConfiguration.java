package top.egon.cola.platform.tianji.agent.infrastructure.security;






import top.egon.cola.platform.tianji.agent.application.security.VerifiedAgentIssuerFilter;
import top.egon.cola.platform.tianji.agent.application.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.common.constant.HistoricalStartReceiptPermissionCodes;
import top.egon.cola.platform.tianji.agent.common.constant.AgentPermissionCodes;
import top.egon.cola.platform.tianji.agent.common.constant.AgentRoutePaths;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.filter.RequestContextFilter;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentLedgerService;
import top.egon.cola.platform.tianji.agent.infrastructure.session.AgentSessionManager;
import top.egon.cola.platform.tianji.agent.application.stream.AgentRunEventStream;
import top.egon.cola.platform.tianji.agent.infrastructure.security.tianquan.TianjiAgentTianquanActorResolver;
import top.egon.cola.platform.tianji.agent.infrastructure.security.tianquan.TianjiAgentTianquanSessionBridgeFilter;
import top.egon.cola.platform.tianquan.auth.starter.TianquanJwtVerifier;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeProvider;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanHttpDataScopeClient;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionExecutionGuard;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionPolicyRegistry;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3BearerAuthenticationFilter;
import top.egon.cola.platform.tianquan.shoubing.contract.ServiceIdentityPrincipal;
import top.egon.cola.platform.tianquan.shoubing.contract.ServiceTokenContext;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpAuthenticationToken;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpBearerAuthenticationFilter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpEndpointAuthenticationPolicy;

import javax.sql.DataSource;
import java.time.Clock;
import java.util.List;

@Configuration(proxyBeanMethods = false)
@EnableMethodSecurity
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class TianjiAgentSecurityConfiguration {
    @Bean
    SecurityFilterChain tianjiSecurityFilterChain(HttpSecurity http, Environment environment,
            ObjectProvider<IdpBearerAuthenticationFilter> identityFilters,
            ObjectProvider<Rbac3BearerAuthenticationFilter> authorizationFilters,
            ObjectProvider<PermissionExecutionGuard> policies,
            ObjectProvider<TianjiAgentTianquanActorResolver> tianquanActorResolvers,
            ObjectProvider<PermissionPolicyRegistry> policyRegistries,
            ObjectProvider<TianquanJwtVerifier> tianquanJwtVerifiers,
            ObjectProvider<TianquanDataScopeProvider> tianquanDataScopeProviders) throws Exception {
        boolean enabled = environment.getProperty("stellar.tianji.agent.api.enabled", Boolean.class, false);
        boolean historicalReceiptEnabled = enabled && environment.getProperty(
                HistoricalStartReceiptPermissionCodes.ENABLED, Boolean.class, false)
                && environment.getProperty("stellar.tianji.agent.storage.enabled", Boolean.class, false);
        http.csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/prometheus").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/authorization/effective-permissions").authenticated()
                        .requestMatchers(HttpMethod.POST, AgentRoutePaths.CHECKPOINT_RESUME_PATH).authenticated()
                        .requestMatchers("/api/tianji/v1/agent-runs", "/api/tianji/v1/agent-runs/**")
                            .authenticated()
                        .requestMatchers("/api/tianji/v1/agent-sessions", "/api/tianji/v1/agent-sessions/**")
                            .authenticated()
                        .requestMatchers("/api/tianji/v1/memories", "/api/tianji/v1/memories/**").authenticated()
                        .requestMatchers(HttpMethod.POST, HistoricalStartReceiptPermissionCodes.PATH)
                        .access((authentication, context) -> new org.springframework.security.authorization.AuthorizationDecision(
                                historicalReceiptEnabled && authentication.get()
                                        instanceof top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3AuthenticationToken user
                                        && user.isAuthenticated()))
                        .requestMatchers("/api/tianji/v1/agent-process-dispatches", "/api/tianji/v1/agent-process-dispatches/**")
                            .authenticated()
                        .requestMatchers(HttpMethod.POST, AgentRoutePaths.RUNTIME_TEMPLATE_PATH)
                        .access((authentication, context) -> new AuthorizationDecision(enabled
                                && serviceScope(authentication.get(), AgentPermissionCodes.TEMPLATE_PUBLISH_SCOPE)))
                        .requestMatchers(HttpMethod.POST, AgentRoutePaths.LINKED_RUNTIME_SUBMIT_PATH)
                        .access((authentication, context) -> new AuthorizationDecision(enabled
                                && serviceScope(authentication.get(), AgentPermissionCodes.LINKED_SUBMIT_SCOPE)))
                        .anyRequest().denyAll())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, failure) -> {
                            response.setStatus(401);
                            response.setContentType("application/json");
                            response.setHeader("Cache-Control", "no-store");
                            response.getWriter().write("{\"code\":\"TIANJI_UNAUTHENTICATED\"}");
                        })
                        .accessDeniedHandler((request, response, failure) -> {
                            response.setStatus(403);
                            response.setContentType("application/json");
                            response.setHeader("Cache-Control", "no-store");
                            response.getWriter().write("{\"code\":\"TIANJI_PERMISSION_DENIED\"}");
                        }));
        if (enabled) {
            IdpBearerAuthenticationFilter identity = identityFilters.getIfAvailable();
            Rbac3BearerAuthenticationFilter authorization = authorizationFilters.getIfAvailable();
            if (identity == null || authorization == null || policies.getIfAvailable() == null
                    || environment.getProperty("egon.cola.platform.tianquan.shoubing.register-filter", Boolean.class, true)
                    || environment.getProperty("egon.cola.platform.tianquan.jianshen.register-filter", Boolean.class, true)) {
                throw new IllegalStateException("Tianji Agent API requires both identity and permission filters in its security chain");
            }
            http.addFilterBefore(identity, AnonymousAuthenticationFilter.class);
            http.addFilterBefore(new RequestContextFilter(), IdpBearerAuthenticationFilter.class);
            var tianquanActorResolver = tianquanActorResolvers.getIfAvailable();
            var tianquanJwtVerifier = tianquanJwtVerifiers.getIfAvailable();
            if (tianquanActorResolver != null || tianquanJwtVerifier != null) {
                http.addFilterBefore(
                        new TianjiAgentTianquanSessionBridgeFilter(
                                tianquanActorResolver,
                                policyRegistries.getIfAvailable(),
                                tianquanJwtVerifier,
                                tianquanDataScopeProviders,
                                environment.getProperty("tianquan.auth.data-scope.fail-closed", Boolean.class, true)),
                        IdpBearerAuthenticationFilter.class);
            }
            http.addFilterAfter(new VerifiedAgentIssuerFilter(), IdpBearerAuthenticationFilter.class);
            http.addFilterAfter(authorization, VerifiedAgentIssuerFilter.class);
        }
        return http.build();
    }

    @Bean("tianjiAgentTianquanDataScopeClientPostProcessor")
    @org.springframework.context.annotation.Role(org.springframework.beans.factory.config.BeanDefinition.ROLE_INFRASTRUCTURE)
    static TianquanDataScopeClientPostProcessor tianjiAgentTianquanDataScopeClientPostProcessor(
            ObjectProvider<TianquanJwtVerifier> jwtVerifiers) {
        return new TianquanDataScopeClientPostProcessor(jwtVerifiers);
    }

    public static final class TianquanDataScopeClientPostProcessor
            implements org.springframework.beans.factory.config.BeanPostProcessor,
            org.springframework.core.PriorityOrdered {
        private final ObjectProvider<TianquanJwtVerifier> jwtVerifiers;

        TianquanDataScopeClientPostProcessor(ObjectProvider<TianquanJwtVerifier> jwtVerifiers) {
            this.jwtVerifiers = jwtVerifiers;
        }

        @Override
        public int getOrder() {
            return org.springframework.core.Ordered.HIGHEST_PRECEDENCE;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (bean instanceof TianquanHttpDataScopeClient delegate) {
                return (TianquanDataScopeProvider) (rawBearerToken, appCode) -> {
                    if (rawBearerToken == null || rawBearerToken.isBlank()) {
                        return java.util.Optional.empty();
                    }
                    String token = rawBearerToken.trim();
                    if (token.regionMatches(true, 0, "Bearer ", 0, 7)) {
                        token = token.substring(7).trim();
                    }
                    boolean opaqueTianquan = token.startsWith("tq_") && token.indexOf('.') < 0;
                    TianquanJwtVerifier verifier = jwtVerifiers.getIfAvailable();
                    boolean tianquanJwt = verifier != null && verifier.isTianquanJwt(token);
                    if (!opaqueTianquan && !tianquanJwt) {
                        return java.util.Optional.empty();
                    }
                    return delegate.load(token, appCode);
                };
            }
            return bean;
        }
    }

    @Bean("tianjiAgentTianquanSessionRbac3ClientPostProcessor")
    @org.springframework.context.annotation.Role(org.springframework.beans.factory.config.BeanDefinition.ROLE_INFRASTRUCTURE)
    static TianquanSessionRbac3ClientPostProcessor tianjiAgentTianquanSessionRbac3ClientPostProcessor() {
        return new TianquanSessionRbac3ClientPostProcessor();
    }

    public static final class TianquanSessionRbac3ClientPostProcessor
            implements org.springframework.beans.factory.config.BeanPostProcessor,
            org.springframework.core.PriorityOrdered {
        @Override
        public int getOrder() {
            return org.springframework.core.Ordered.HIGHEST_PRECEDENCE;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (bean instanceof top.egon.cola.platform.tianquan.jianshen.starter.client.Rbac3AuthorizationClient delegate
                    && !(bean instanceof TianquanSessionAwareRbac3Client)) {
                return new TianquanSessionAwareRbac3Client(delegate);
            }
            return bean;
        }
    }

    private static final class TianquanSessionAwareRbac3Client
            implements top.egon.cola.platform.tianquan.jianshen.starter.client.Rbac3AuthorizationClient {
        private final top.egon.cola.platform.tianquan.jianshen.starter.client.Rbac3AuthorizationClient delegate;

        TianquanSessionAwareRbac3Client(
                top.egon.cola.platform.tianquan.jianshen.starter.client.Rbac3AuthorizationClient delegate) {
            this.delegate = delegate;
        }

        private top.egon.cola.platform.tianquan.jianshen.contract.authorization.SystemAuthorizationSnapshot bridgedSnapshot(
                top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal identity) {
            if (identity == null || identity.tokenId() == null
                    || !identity.tokenId().startsWith(TianjiAgentTianquanSessionBridgeFilter.TOKEN_ID_PREFIX)) {
                return null;
            }
            var snapshot = TianjiAgentTianquanSessionBridgeFilter.getBridgedSnapshot(identity.tokenId());
            if (snapshot != null) {
                return snapshot;
            }
            var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated()
                    && auth.getPrincipal() instanceof top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3UserDetails user
                    && identity.equals(user.identity())) {
                return user.snapshot();
            }
            return null;
        }

        @Override
        public top.egon.cola.platform.tianquan.jianshen.contract.authorization.SystemAuthorizationSnapshot fetch(
                String systemCode,
                top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal identity) throws InterruptedException {
            var bridged = bridgedSnapshot(identity);
            return bridged != null ? bridged : delegate.fetch(systemCode, identity);
        }

        @Override
        public top.egon.cola.platform.tianquan.jianshen.contract.authorization.SystemAuthorizationSnapshot fetch(
                String systemCode,
                top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal identity,
                String requestId) throws InterruptedException {
            var bridged = bridgedSnapshot(identity);
            return bridged != null ? bridged : delegate.fetch(systemCode, identity, requestId);
        }

        @Override
        public top.egon.cola.platform.tianquan.jianshen.contract.authorization.SystemAuthorizationSnapshot fetchCurrentPermission(
                String systemCode,
                top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal identity,
                String userAccessToken,
                java.time.Duration timeout) throws InterruptedException {
            var bridged = bridgedSnapshot(identity);
            return bridged != null ? bridged : delegate.fetchCurrentPermission(systemCode, identity, userAccessToken, timeout);
        }

        @Override
        public top.egon.cola.platform.tianquan.jianshen.contract.authorization.ServicePolicySnapshot fetchPolicy(
                String systemCode,
                top.egon.cola.platform.tianquan.shoubing.contract.ServiceIdentityPrincipal principal) throws InterruptedException {
            return delegate.fetchPolicy(systemCode, principal);
        }

        @Override
        public top.egon.cola.platform.tianquan.jianshen.contract.authorization.SystemAuthorizationSnapshot fetchDelegated(
                String systemCode, String tenantId, String subject) throws InterruptedException {
            return delegate.fetchDelegated(systemCode, tenantId, subject);
        }
    }

    static boolean serviceScope(Authentication authentication, String requiredScope) {
        if (!(authentication instanceof IdpAuthenticationToken token) || !token.isAuthenticated()
                || !(token.getPrincipal() instanceof ServiceIdentityPrincipal service)
                || service.scopeContext() != ServiceTokenContext.TENANT || !service.scopes().contains(requiredScope)) return false;
        try {
            return token.verifiedIssuer() != null;
        } catch (IllegalStateException missing) {
            return false;
        }
    }

    @Bean
    @ConditionalOnMissingBean(IdpEndpointAuthenticationPolicy.class)
    @ConditionalOnProperty(prefix = "stellar.tianji.agent.api", name = "enabled", havingValue = "true")
    IdpEndpointAuthenticationPolicy tianjiEndpointAuthenticationPolicy() {
        return new IdpEndpointAuthenticationPolicy(List.of("/actuator/health", "/actuator/health/**", "/actuator/prometheus"),
                List.of("/api/tianji/v1/agent-process-dispatches", "/api/tianji/v1/agent-process-dispatches/**",
                        AgentRoutePaths.RUNTIME_TEMPLATE_PATH, AgentRoutePaths.LINKED_RUNTIME_SUBMIT_PATH),
                List.of("/api/tianji/v1/agent-runs", "/api/tianji/v1/agent-runs/**",
                        "/api/tianji/v1/agent-sessions", "/api/tianji/v1/agent-sessions/**",
                        "/api/tianji/v1/memories", "/api/tianji/v1/memories/**"), true);
    }

    @Bean
    @ConditionalOnProperty(prefix = "stellar.tianji.agent.api", name = "enabled", havingValue = "true")
    TianjiAgentAccess tianjiAgentAccess(PermissionExecutionGuard permissions) {
        return new TianjiAgentAccess(permissions, Clock.systemUTC());
    }

    @Bean
    @ConditionalOnMissingBean(AgentSessionManager.class)
    @ConditionalOnProperty(prefix = "stellar.tianji.agent.api", name = "enabled", havingValue = "true")
    AgentSessionManager tianjiAgentSessionManager(AgentLedgerService ledger, DataSource dataSource) {
        return new AgentSessionManager(ledger, dataSource);
    }

    @Bean
    @ConditionalOnProperty(prefix = "stellar.tianji.agent.api", name = "enabled", havingValue = "true")
    AgentRunEventStream tianjiAgentEventStream(AgentLedgerService ledger, TianjiAgentAccess access) {
        return new AgentRunEventStream(ledger, access, Clock.systemUTC());
    }
}
