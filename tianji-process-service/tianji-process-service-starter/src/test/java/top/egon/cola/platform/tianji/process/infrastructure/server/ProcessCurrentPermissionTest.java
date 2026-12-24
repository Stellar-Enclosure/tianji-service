package top.egon.cola.platform.tianji.process.infrastructure.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mapstruct.factory.Mappers;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessApiErrors;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessCurrentPermissionController;
import top.egon.cola.platform.tianji.process.infrastructure.decision.ProcessDecisionService;
import top.egon.cola.platform.tianji.process.infrastructure.execution.ProcessExecutionService;
import top.egon.cola.platform.tianji.process.infrastructure.release.ProcessReleaseService;
import top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions;
import top.egon.cola.platform.tianquan.jianshen.contract.authorization.RuntimePolicyBinding;
import top.egon.cola.platform.tianquan.jianshen.contract.authorization.SystemAuthorizationSnapshot;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.CatalogScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.DefinitionLifecycle;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.EffectivePermissionSnapshot;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifestCanonicalizer;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceAccess;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.starter.cache.AuthorizationSnapshotLoader;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.CurrentEffectivePermissionView;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionExecutionGuard;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionPolicyRegistry;
import top.egon.cola.platform.tianquan.jianshen.starter.security.CurrentRbac3User;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3BearerAuthenticationFilter;
import top.egon.cola.platform.tianquan.jianshen.starter.web.Rbac3AuthorizationExceptionHandler;
import top.egon.cola.platform.tianquan.shoubing.contract.PrincipalType;
import top.egon.cola.platform.tianquan.shoubing.starter.security.AccessTokenVerification;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpBearerAuthenticationFilter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpJwtVerifier;
import top.egon.cola.platform.tianquan.shoubing.starter.security.OAuthRevocationReader;
import top.egon.cola.platform.tianquan.shoubing.starter.security.ServiceAccessTokenVerifier;
import top.egon.cola.platform.tianquan.shoubing.starter.security.TenantIssuerAuthenticationManagerComponent;
import top.egon.cola.platform.tianquan.shoubing.starter.security.TrustedIssuerRegistry;
import top.egon.cola.platform.tianquan.shoubing.starter.security.UserAccessTokenVerifier;
import top.egon.cola.platform.tianquan.shoubing.starter.security.VerifiedPrincipalConverter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.VerifiedTenantContextFilter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.domain.VerifiedJwtBO;
import top.egon.cola.platform.tianquan.shoubing.starter.state.IdentityOAuthClientStateReader;
import top.egon.cola.platform.tianquan.shoubing.starter.state.IdentityResourceServerStateReader;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

public class ProcessCurrentPermissionTest {
    private static final String PATH = "/api/tianji/v1/authorization/effective-permissions";
    private static final String KEY = "tianji.api.process.authorization.current";
    private static final String PRODUCER = "tianji-process-java";
    private static final String ARTIFACT_DIGEST = "a".repeat(64);
    private static final String ISSUER = "https://identity.example/tenants/20";
    private static final URI PROCESS_RESOURCE = URI.create("https://tianji.example/process-identity");
    private static final URI AGENT_RESOURCE = URI.create("https://tianji.example/api");
    private static final Instant NOW = Instant.parse("2026-11-27T16:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final CatalogScope SCOPE = new CatalogScope("10", "20", "xingyuan", "tianji", "default", "test");

    @Test
    public void exposes_only_the_verified_process_users_deployment_bound_snapshot() {
        var manager = mock(TenantIssuerAuthenticationManagerComponent.class);
        when(manager.isConfigured()).thenReturn(true);
        when(manager.authenticate("process-user")).thenReturn(verified("process-user", PROCESS_RESOURCE, PrincipalType.USER));
        when(manager.authenticate("agent-user")).thenReturn(verified("agent-user", AGENT_RESOURCE, PrincipalType.USER));
        when(manager.authenticate("process-service")).thenReturn(verified("process-service", PROCESS_RESOURCE, PrincipalType.SERVICE));
        var verifier = IdpJwtVerifier.createConfigured(null, mock(IdentityResourceServerStateReader.class),
                mock(IdentityOAuthClientStateReader.class), "process", PROCESS_RESOURCE, "legacy", CLOCK, manager,
                ignored -> OAuthRevocationReader.Result.valid(), Mappers.getMapper(VerifiedPrincipalConverter.class), null);
        assertInstanceOf(AccessTokenVerification.Valid.class, verifier.verifyUser("process-user"));
        var mapper = new ObjectMapper();
        var identity = IdpBearerAuthenticationFilter.create(new UserAccessTokenVerifier(verifier), new ServiceAccessTokenVerifier(verifier),
                new ProcessSecurityConfiguration().processEndpointAuthenticationPolicy(), mapper, new VerifiedTenantContextFilter(), verifier);
        var loader = mock(AuthorizationSnapshotLoader.class);
        var authorization = new Rbac3BearerAuthenticationFilter(loader, mapper);
        var manifest = manifest();
        var digests = new PermissionManifestCanonicalizer().digests(manifest);
        var registry = new PermissionPolicyRegistry(manifest, ARTIFACT_DIGEST, CLOCK, List.of(SCOPE));
        var permissions = new CurrentEffectivePermissionView(new CurrentRbac3User(), registry, CLOCK);
        var binding = new RuntimePolicyBinding(PRODUCER, "1", ARTIFACT_DIGEST, digests.policyDigest(), digests.manifestDigest());
        when(loader.load(any())).thenReturn(snapshot(binding));

        new WebApplicationContextRunner().withUserConfiguration(PermissionWeb.class)
                .withPropertyValues("stellar.tianji.process.api.enabled=true", "egon.cola.platform.tianquan.jianshen.enabled=true",
                        "egon.cola.platform.tianquan.shoubing.register-filter=false",
                        "egon.cola.platform.tianquan.jianshen.register-filter=false")
                .withBean("currentEffectivePermissionView", CurrentEffectivePermissionView.class, () -> permissions)
                .withBean(IdpBearerAuthenticationFilter.class, () -> identity)
                .withBean(Rbac3BearerAuthenticationFilter.class, () -> authorization)
                .withBean(PermissionExecutionGuard.class, () -> mock(PermissionExecutionGuard.class))
                .withBean(ProcessApiSchemaVerifier.class, () -> mock(ProcessApiSchemaVerifier.class))
                .withBean(ProcessReleaseService.class, () -> mock(ProcessReleaseService.class))
                .withBean(ProcessExecutionService.class, () -> mock(ProcessExecutionService.class))
                .withBean(ProcessDecisionService.class, () -> mock(ProcessDecisionService.class))
                .run(context -> assertDoesNotThrow(() -> {
                    assertNull(context.getStartupFailure());
                    var mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context.getSourceApplicationContext())
                            .apply(springSecurity()).build();
                    mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
                    mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer process-user"))
                            .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                            .andExpect(jsonPath("$.data.issuer").value(ISSUER))
                            .andExpect(jsonPath("$.data.subject").value("test-user"))
                            .andExpect(jsonPath("$.data.catalogScope.tenantId").value("20"))
                            .andExpect(jsonPath("$.data.permissionCodes[0]").value(TianjiProcessPermissions.READ));
                    for (String token : List.of("agent-user", "process-service")) {
                        mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                                .andExpect(status().isUnauthorized());
                    }
                    mvc.perform(get(PATH).param("tenantId", "21").header(HttpHeaders.AUTHORIZATION, "Bearer process-user"))
                            .andExpect(status().isBadRequest());
                    mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer process-user"))
                            .andExpect(status().isForbidden());
                    var wrongBinding = new RuntimePolicyBinding(PRODUCER, "1", "b".repeat(64),
                            digests.policyDigest(), digests.manifestDigest());
                    when(loader.load(any())).thenReturn(snapshot(wrongBinding));
                    mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer process-user"))
                            .andExpect(status().isForbidden()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
                }));
    }

    private static VerifiedJwtBO verified(String token, URI audience, PrincipalType type) {
        var jwt = Jwt.withTokenValue(token).header("alg", "RS256").header("kid", "test-key").header("typ", "at+jwt")
                .issuer(ISSUER).subject("test-user").audience(List.of(audience.toString())).issuedAt(NOW.minusSeconds(60))
                .notBefore(NOW.minusSeconds(60)).expiresAt(NOW.plusSeconds(300)).claim("client_id", "tianji-web").claim("tenant_id", "20")
                .claim("jti", "123").claim("scope", List.of(TianjiProcessPermissions.READ_SCOPE)).build();
        return VerifiedJwtBO.builder().jwt(jwt).principalType(type)
                .trustedIssuer(new TrustedIssuerRegistry.TrustedIssuerVO(URI.create(ISSUER), URI.create(ISSUER + "/jwks"),
                        "tenant:20", TrustedIssuerRegistry.RealmType.TENANT, "20", TrustedIssuerRegistry.Status.ACTIVE, 1)).build();
    }

    private static PermissionManifest manifest() {
        var endpoint = new PermissionManifest.ResourceDefinition(KEY, ResourceType.API,
                Map.of("methods", List.of("GET"), "paths", List.of(PATH)), ResourceAccess.PUBLIC, null, null,
                List.of(PermissionManifest.PrincipalType.USER), List.of(),
                new PermissionManifest.I18nReference("tianji.process.permissions", "api.authorization.current"),
                DefinitionLifecycle.ACTIVE);
        var modules = List.of("tianji-process-service-starter");
        return new PermissionManifest("1.0", new PermissionManifest.Application("xingyuan", "tianji"),
                new PermissionManifest.Producer(PRODUCER, PermissionManifest.ProducerKind.JAVA,
                        PermissionManifest.SnapshotMode.FULL, List.of("tianji.api.process."), modules, modules, false),
                new PermissionManifest.Artifact("tianji-service", "a".repeat(40), "test", "1"),
                List.of(), List.of(), List.of(endpoint), List.of(), List.of());
    }

    private static SystemAuthorizationSnapshot snapshot(RuntimePolicyBinding binding) {
        var view = new EffectivePermissionSnapshot(ISSUER, "test-user", SCOPE, "1", "2", "3",
                new EffectivePermissionSnapshot.ActiveRoleContext("tianji", List.of("50"), List.of("50")),
                List.of(TianjiProcessPermissions.READ), NOW.plusSeconds(30));
        return new SystemAuthorizationSnapshot("20", view.subject(), "60", "tianji", 2, 3, List.of("50"), null, null,
                Set.copyOf(view.permissionCodes()), Set.of(KEY), Map.of(), Map.of(), "checksum", NOW, view.snapshotExpiresAt(), view, binding);
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    @Import({ProcessSecurityConfiguration.class, ProcessCurrentPermissionController.class,
            ProcessApiErrors.class, Rbac3AuthorizationExceptionHandler.class})
    public static class PermissionWeb { }
}
