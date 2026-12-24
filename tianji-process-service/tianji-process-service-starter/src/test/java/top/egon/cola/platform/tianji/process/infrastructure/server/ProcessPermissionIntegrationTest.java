package top.egon.cola.platform.tianji.process.infrastructure.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessApiErrors;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessController;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessStartReceiptController;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessRequestBodyAdvice;
import top.egon.cola.platform.tianji.process.adapter.api.WorkerController;
import top.egon.cola.platform.tianji.process.adapter.api.AgentResultInboxController;
import top.egon.cola.platform.tianji.process.infrastructure.bridge.AgentDispatchStore;
import top.egon.cola.platform.tianji.process.infrastructure.bridge.AgentResultInbox;
import top.egon.cola.platform.tianji.process.domain.bridge.AgentResultProducerRegistry;
import top.egon.cola.platform.tianji.contract.orchestration.GetProcessStartReceiptQuery;
import top.egon.cola.platform.tianji.contract.orchestration.ListProcessInstancesByCorrelationQuery;
import top.egon.cola.platform.tianji.contract.orchestration.ProcessStartReceiptDTO;
import top.egon.cola.platform.tianji.contract.orchestration.ProcessInstanceDTO;
import top.egon.cola.platform.tianji.contract.orchestration.StartProcessCommand;
import top.egon.cola.platform.tianji.contract.orchestration.ProcessInstanceCorrelationPageDTO;
import top.egon.cola.platform.tianji.contract.orchestration.AgentTerminalEvent;
import top.egon.cola.platform.tianji.contract.orchestration.AgentProcessLink;
import top.egon.cola.platform.tianji.contract.orchestration.AgentResultReceipt;
import top.egon.cola.platform.tianji.contract.orchestration.AgentResultReceiptStateEnum;
import top.egon.cola.platform.tianji.contract.orchestration.WorkerScopeTypeEnum;
import top.egon.cola.platform.tianji.contract.agent.AgentRunStatusEnum;
import top.egon.cola.platform.tianji.process.infrastructure.decision.ProcessDecisionService;
import top.egon.cola.platform.tianji.process.infrastructure.execution.ProcessExecutionService;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;
import top.egon.cola.platform.tianji.process.infrastructure.release.ProcessReleaseService;
import top.egon.cola.platform.tianji.process.domain.release.ValidatedProcessModel.Type;
import top.egon.cola.platform.tianji.process.domain.release.ValidatedProcessModel.ValueType;
import top.egon.cola.platform.tianji.process.application.security.TianjiProcessAccess;
import top.egon.cola.platform.tianji.process.application.security.TianjiHumanTaskAccess;
import top.egon.cola.platform.tianji.process.application.security.TianjiCaseAccess;
import top.egon.cola.platform.tianji.contract.orchestration.HumanTaskClient;
import top.egon.cola.platform.tianji.contract.orchestration.ApprovalClient;
import top.egon.cola.platform.tianji.process.application.security.TianjiApprovalVerificationAccess;
import top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions;
import top.egon.cola.platform.tianji.process.application.security.VerifiedProcessIssuerFilter;
import top.egon.cola.platform.tianji.process.infrastructure.worker.FlowableWorkerService;
import top.egon.cola.platform.tianji.process.infrastructure.worker.WorkerTopicRegistry;
import top.egon.cola.platform.tianji.contract.orchestration.AcquireWorkerTaskCommand;
import top.egon.cola.platform.tianji.contract.orchestration.AcquireWorkerTaskResult;
import top.egon.cola.platform.tianji.contract.orchestration.WorkerAcquireStatusEnum;
import top.egon.cola.platform.tianji.contract.orchestration.CompleteWorkerTaskCommand;
import top.egon.cola.platform.tianji.contract.orchestration.WorkerReceiptDTO;
import top.egon.cola.platform.tianji.contract.orchestration.WorkerReceiptOutcomeEnum;
import top.egon.cola.platform.tianquan.jianshen.contract.authorization.RuntimePolicyBinding;
import top.egon.cola.platform.tianquan.jianshen.contract.authorization.ServicePolicySnapshot;
import top.egon.cola.platform.tianquan.jianshen.contract.authorization.SystemAuthorizationSnapshot;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.CatalogScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.DefinitionLifecycle;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.EffectivePermissionSnapshot;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifestCanonicalizer;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionMode;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionRequirement;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceAccess;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.starter.autoconfigure.Rbac3StarterProperties;
import top.egon.cola.platform.tianquan.jianshen.starter.cache.AuthorizationSnapshotLoader;
import top.egon.cola.platform.tianquan.jianshen.starter.client.Rbac3AuthorizationClient;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionExecutionGuard;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionPolicyRegistry;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionServicePolicyGuard;
import top.egon.cola.platform.tianquan.jianshen.starter.security.CurrentRbac3User;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3BearerAuthenticationFilter;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3AuthenticationToken;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3UserDetails;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3MethodAuthorizationManager;
import top.egon.cola.platform.tianquan.jianshen.starter.authorization.AuthorizationService;
import top.egon.cola.platform.tianquan.shoubing.contract.AuthenticationContext;
import top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal;
import top.egon.cola.platform.tianquan.shoubing.contract.ServiceIdentityPrincipal;
import top.egon.cola.platform.tianquan.shoubing.starter.security.AccessTokenVerification;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpAuthenticationToken;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpBearerAuthenticationFilter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpJwtVerifier;
import top.egon.cola.platform.tianquan.shoubing.starter.security.ServiceAccessTokenVerifier;
import top.egon.cola.platform.tianquan.shoubing.starter.security.UserAccessTokenVerifier;
import top.egon.cola.platform.tianquan.shoubing.starter.security.VerifiedTenantContextFilter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.VerifiedUserTokenCarrier;

import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real identity filters and Jianshen guard with controlled verifier and authorization responses. */
public class ProcessPermissionIntegrationTest {
    @Test
    public void result_receive_permission_has_one_source_owner_and_process_retains_a_reference() {
        var owned = top.egon.cola.platform.tianji.agent.adapter.security.TianjiAgentPermissions.class
                .getAnnotationsByType(top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionDefinition.class);
        assertEquals(1, java.util.Arrays.stream(owned)
                .filter(definition -> TianjiProcessPermissions.AGENT_RESULT_RECEIVE.equals(definition.code())).count());
        var processOwned = TianjiProcessPermissions.class.getAnnotationsByType(
                top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionDefinition.class);
        assertEquals(0, java.util.Arrays.stream(processOwned)
                .filter(definition -> TianjiProcessPermissions.AGENT_RESULT_RECEIVE.equals(definition.code())).count());
        assertEquals(List.of(TianjiProcessPermissions.AGENT_RESULT_RECEIVE), List.of(TianjiProcessPermissions.class
                .getAnnotation(top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionReferences.class).value()));
    }

    private static final Instant NOW = Instant.now();
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String DIGEST = "a".repeat(64);
    private static final CatalogScope SCOPE = new CatalogScope("10", "20", "xingyuan", "tianji", "default", "test");
    private static final IdentityPrincipal USER = new IdentityPrincipal("alice", "20", "token-id",
            Set.of("https://api.example/tianji"), NOW.minusSeconds(60), NOW.plusSeconds(300),
            AuthenticationContext.of("PASSWORD", NOW.minusSeconds(60)));
    private static final URI S07_ISSUER = URI.create("https://idp.example/tenants/20");
    public static final ProcessActor S07_SERVICE_ACTOR = ProcessActor.verified(20, ProcessActor.SubjectType.SERVICE,
            USER.subject(), S07_ISSUER.toASCIIString());
    private final AtomicReference<Set<String>> granted = new AtomicReference<>(Set.of(TianjiProcessPermissions.READ));
    private final AtomicReference<String> snapshotIssuer = new AtomicReference<>("https://idp.example/tenants/20");
    private final AtomicReference<Set<String>> serviceGranted = new AtomicReference<>(resources());
    private final AtomicBoolean serviceAvailable = new AtomicBoolean(true);
    private final PermissionManifest manifest = manifest();
    private final Rbac3AuthorizationClient client = new Rbac3AuthorizationClient() {
        @Override public SystemAuthorizationSnapshot fetch(String system, IdentityPrincipal principal) { return snapshot(granted.get()); }
        @Override public ServicePolicySnapshot fetchPolicy(String system, ServiceIdentityPrincipal principal) {
            if (!serviceAvailable.get()) throw new AuthorizationUnavailableException("private-backend-details");
            return new ServicePolicySnapshot(SCOPE, "1", "3", binding(), serviceGranted.get(), NOW.plusSeconds(30));
        }
    };

    @Test
    public void cancellation_permission_and_controller_contract_are_present() {
        assertDoesNotThrow(() -> TianjiProcessPermissions.class.getField("CANCEL"));
        assertDoesNotThrow(() -> Class.forName(
                "top.egon.cola.platform.tianji.process.adapter.api.ProcessControlController"));
    }

    @Test
    public void process_control_user_and_service_require_both_permissions_scopes_and_current_resources() {
        var request = new MockHttpServletRequest();
        request.setAttribute(VerifiedProcessIssuerFilter.class.getName() + ".issuer", "https://idp.example/tenants/20");
        VerifiedUserTokenCarrier.set(request, "verified-test-token");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        Set<String> permissions = Set.of(TianjiProcessPermissions.READ, TianjiProcessPermissions.CANCEL);
        var bothScopes = List.of(new SimpleGrantedAuthority("SCOPE_" + TianjiProcessPermissions.READ_SCOPE),
                new SimpleGrantedAuthority("SCOPE_" + TianjiProcessPermissions.CANCEL_SCOPE));
        granted.set(permissions);
        SecurityContextHolder.getContext().setAuthentication(new Rbac3AuthenticationToken(
                new Rbac3UserDetails(USER, snapshot(permissions)), bothScopes));
        var access = new TianjiProcessAccess(guard(), CLOCK);
        for (String resource : List.of(TianjiProcessPermissions.CONTROL_API, TianjiProcessPermissions.CANCEL_API)) {
            assertEquals(ProcessActor.SubjectType.USER, access.require(resource).subjectType());
            for (String missing : permissions) {
                granted.set(permissions.stream().filter(code -> !code.equals(missing))
                        .collect(java.util.stream.Collectors.toUnmodifiableSet()));
                assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> access.require(resource));
            }
            granted.set(permissions);
            for (String missing : List.of(TianjiProcessPermissions.READ_SCOPE, TianjiProcessPermissions.CANCEL_SCOPE)) {
                var reduced = bothScopes.stream().filter(authority -> !authority.getAuthority().equals("SCOPE_" + missing)).toList();
                SecurityContextHolder.getContext().setAuthentication(new Rbac3AuthenticationToken(
                        new Rbac3UserDetails(USER, snapshot(permissions)), reduced));
                assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> access.require(resource));
            }
            SecurityContextHolder.getContext().setAuthentication(new Rbac3AuthenticationToken(
                    new Rbac3UserDetails(USER, snapshot(permissions)), bothScopes));
        }

        var service = new ServiceIdentityPrincipal("process-owner", "20", "process-owner", "service-token",
                URI.create("https://api.example/tianji"), 1,
                Set.of(TianjiProcessPermissions.READ_SCOPE, TianjiProcessPermissions.CANCEL_SCOPE),
                "xingyuan", "tianji", "test", "credential", NOW.minusSeconds(1), NOW.plusSeconds(60));
        SecurityContextHolder.getContext().setAuthentication(new IdpAuthenticationToken(service, List.of(),
                URI.create("https://idp.example/tenants/20")));
        for (String resource : List.of(TianjiProcessPermissions.CONTROL_API, TianjiProcessPermissions.CANCEL_API)) {
            assertEquals(ProcessActor.SubjectType.SERVICE, access.require(resource).subjectType());
            var reduced = new java.util.HashSet<>(resources());
            reduced.remove(resource);
            serviceGranted.set(Set.copyOf(reduced));
            assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> access.require(resource));
            serviceGranted.set(resources());
        }
        var wrongScope = new ServiceIdentityPrincipal("process-owner", "20", "process-owner", "other-token",
                URI.create("https://api.example/tianji"), 1, Set.of(TianjiProcessPermissions.READ_SCOPE),
                "xingyuan", "tianji", "test", "credential", NOW.minusSeconds(1), NOW.plusSeconds(60));
        SecurityContextHolder.getContext().setAuthentication(new IdpAuthenticationToken(wrongScope, List.of(),
                URI.create("https://idp.example/tenants/20")));
        assertThrows(org.springframework.security.access.AccessDeniedException.class,
                () -> access.require(TianjiProcessPermissions.CANCEL_API));
    }

    @AfterEach
    public void clear() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    public void servlet_chain_checks_current_user_permission_scope_and_trusted_tenant() {
        var verifier = mock(IdpJwtVerifier.class);
        when(verifier.verifyAny("verified-test-token")).thenReturn(new AccessTokenVerification.Valid<>(USER,
                Set.of(TianjiProcessPermissions.READ_SCOPE), null, URI.create("https://idp.example/tenants/20")));
        when(verifier.verifyUser("verified-test-token")).thenReturn(new AccessTokenVerification.Valid<>(USER,
                Set.of(TianjiProcessPermissions.READ_SCOPE), null, URI.create("https://idp.example/tenants/20")));
        when(verifier.verifyAny("without-scope")).thenReturn(new AccessTokenVerification.Valid<>(USER,
                Set.of(), null, URI.create("https://idp.example/tenants/20")));
        when(verifier.verifyUser("without-scope")).thenReturn(new AccessTokenVerification.Valid<>(USER,
                Set.of(), null, URI.create("https://idp.example/tenants/20")));
        var policy = new ProcessSecurityConfiguration().processEndpointAuthenticationPolicy();
        var identity = IdpBearerAuthenticationFilter.create(new UserAccessTokenVerifier(verifier),
                new ServiceAccessTokenVerifier(verifier), policy, new com.fasterxml.jackson.databind.ObjectMapper(),
                new VerifiedTenantContextFilter(), verifier);
        var authorization = new Rbac3BearerAuthenticationFilter(new AuthorizationSnapshotLoader(client, "tianji", CLOCK),
                new com.fasterxml.jackson.databind.ObjectMapper());
        var processes = mock(ProcessExecutionService.class);
        var actor = ProcessActor.verified(20, ProcessActor.SubjectType.USER, "alice", "https://idp.example/tenants/20");
        when(processes.get(actor, "instance-1")).thenReturn(new ProcessExecutionService.Snapshot("instance-1", "v1", "invoice",
                "order", "trace", ProcessExecutionService.State.ACTIVE, NOW, null));
        var lookupEnd = NOW.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        var receiptQuery = new GetProcessStartReceiptQuery("intent:1", DIGEST);
        when(processes.getStartReceipt(actor, receiptQuery)).thenReturn(new ProcessStartReceiptDTO(
                "instance-1", ProcessStartReceiptDTO.StatusEnum.APPLIED, lookupEnd));
        var lookup = new ListProcessInstancesByCorrelationQuery("trace", lookupEnd.minusSeconds(60), lookupEnd, null);
        when(processes.listByCorrelation(actor, lookup)).thenReturn(new ProcessInstanceCorrelationPageDTO("trace", lookupEnd,
                List.of(new ProcessInstanceCorrelationPageDTO.ReceiptDTO("instance-1", "v1", lookupEnd.minusSeconds(30))), null));
        new WebApplicationContextRunner().withUserConfiguration(TestWeb.class)
                .withPropertyValues("stellar.tianji.process.api.enabled=true",
                        "stellar.tianji.process.api.start-receipt-read-enabled=true",
                        "egon.cola.platform.tianquan.shoubing.register-filter=false",
                        "egon.cola.platform.tianquan.jianshen.register-filter=false")
                .withBean(ProcessReleaseService.class, () -> mock(ProcessReleaseService.class))
                .withBean(ProcessExecutionService.class, () -> processes)
                .withBean(ProcessDecisionService.class, () -> mock(ProcessDecisionService.class))
                .withBean(ProcessApiSchemaVerifier.class, () -> mock(ProcessApiSchemaVerifier.class))
                .withBean(PermissionExecutionGuard.class, this::guard)
                .withBean(IdpBearerAuthenticationFilter.class, () -> identity)
                .withBean(Rbac3BearerAuthenticationFilter.class, () -> authorization)
                .run(context -> assertDoesNotThrow(() -> {
                    assertNull(context.getStartupFailure());
                    var mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context.getSourceApplicationContext())
                            .apply(springSecurity()).build();
                    mvc.perform(get("/api/tianji/v1/process-instances/instance-1")).andExpect(status().isUnauthorized());
                    mvc.perform(correlationRequest()).andExpect(status().isUnauthorized());
                    mvc.perform(startReceiptRequest()).andExpect(status().isUnauthorized());
                    mvc.perform(startReceiptRequest().header("Authorization", "Bearer verified-test-token"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.instanceId").value("instance-1"));
                    mvc.perform(startReceiptRequest().header("Authorization", "Bearer without-scope"))
                            .andExpect(status().isForbidden());
                    mvc.perform(post("/api/tianji/v1/process-start-receipts").header("Authorization", "Bearer verified-test-token"))
                            .andExpect(status().isForbidden());
                    mvc.perform(correlationRequest().header("Authorization", "Bearer verified-test-token"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].instanceId").value("instance-1"));
                    mvc.perform(correlationRequest().header("Authorization", "Bearer without-scope"))
                            .andExpect(status().isForbidden());
                    var response = mvc.perform(get("/api/tianji/v1/process-instances/instance-1")
                                    .header("Authorization", "Bearer verified-test-token").header("X-Tenant-ID", "21"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.instanceId").value("instance-1")).andReturn();
                    assertThrows(IllegalStateException.class, () -> VerifiedUserTokenCarrier.current(response.getRequest()));
                    assertNull(response.getRequest().getAttribute(VerifiedProcessIssuerFilter.class.getName() + ".issuer"));
                    assertNull(SecurityContextHolder.getContext().getAuthentication());
                    mvc.perform(get("/api/tianji/v1/process-instances/instance-1")
                                    .header("Authorization", "Bearer verified-test-token").header("X-Egon-Tianji-Tenant", "21"))
                            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TIANJI_TENANT_CONTEXT_CHANGED"));
                    granted.set(Set.of());
                    mvc.perform(startReceiptRequest().header("Authorization", "Bearer verified-test-token"))
                            .andExpect(status().isForbidden());
                    mvc.perform(get("/api/tianji/v1/process-instances/instance-1")
                                    .header("Authorization", "Bearer verified-test-token"))
                            .andExpect(status().isForbidden());
                    granted.set(Set.of(TianjiProcessPermissions.READ));
                    mvc.perform(get("/api/tianji/v1/process-instances/instance-1")
                                    .header("Authorization", "Bearer without-scope"))
                            .andExpect(status().isForbidden());
                    snapshotIssuer.set("https://another-idp.example/tenants/20");
                    mvc.perform(get("/api/tianji/v1/process-instances/instance-1")
                                    .header("Authorization", "Bearer verified-test-token"))
                            .andExpect(status().isForbidden());
                    mvc.perform(get("/unclassified").header("Authorization", "Bearer verified-test-token"))
                            .andExpect(status().isForbidden());
                    verify(processes, times(1)).get(actor, "instance-1");
                    verify(processes, times(1)).listByCorrelation(actor, lookup);
                    verify(processes, times(1)).getStartReceipt(actor, receiptQuery);
                }));
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder startReceiptRequest() {
        return get("/api/tianji/v1/process-start-receipts").param("commandId", "intent:1").param("requestSha256", DIGEST);
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder correlationRequest() {
        var end = NOW.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        return get("/api/tianji/v1/process-instance-correlations").param("correlationId", "trace")
                .param("fromInclusive", end.minusSeconds(60).toString()).param("toExclusive", end.toString());
    }

    @Test
    public void service_requires_its_own_scope_and_policy() {
        var request = new MockHttpServletRequest();
        request.setAttribute(VerifiedProcessIssuerFilter.class.getName() + ".issuer", "https://idp.example/tenants/20");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        var principal = new ServiceIdentityPrincipal("worker", "20", "worker", "token-id",
                URI.create("https://api.example/tianji"), 1, Set.of(TianjiProcessPermissions.READ_SCOPE),
                "xingyuan", "worker", "test", "credential", NOW.minusSeconds(60), NOW.plusSeconds(300));
        SecurityContextHolder.getContext().setAuthentication(new IdpAuthenticationToken(principal, List.of(),
                URI.create("https://idp.example/tenants/20")));
        assertEquals(ProcessActor.verified(20, ProcessActor.SubjectType.SERVICE, "worker", "https://idp.example/tenants/20"),
                new TianjiProcessAccess(guard(), CLOCK).require(TianjiProcessPermissions.GET_API));
        var access = new TianjiProcessAccess(guard(), CLOCK);
        assertEquals(ProcessActor.SubjectType.SERVICE, access.require(TianjiProcessPermissions.CORRELATION_LIST_API).subjectType());
        assertEquals(ProcessActor.SubjectType.SERVICE, access.require(TianjiProcessPermissions.START_RECEIPT_GET_API).subjectType());
        var withoutCorrelation = new java.util.HashSet<>(resources());
        withoutCorrelation.remove(TianjiProcessPermissions.START_RECEIPT_GET_API);
        withoutCorrelation.remove(TianjiProcessPermissions.CORRELATION_LIST_API);
        serviceGranted.set(Set.copyOf(withoutCorrelation));
        assertThrows(org.springframework.security.access.AccessDeniedException.class,
                () -> access.require(TianjiProcessPermissions.CORRELATION_LIST_API));
        assertThrows(org.springframework.security.access.AccessDeniedException.class,
                () -> access.require(TianjiProcessPermissions.START_RECEIPT_GET_API));
        assertEquals(ProcessActor.SubjectType.SERVICE, access.require(TianjiProcessPermissions.GET_API).subjectType());
        SecurityContextHolder.getContext().setAuthentication(new IdpAuthenticationToken(principal));
        assertThrows(org.springframework.security.authentication.AuthenticationCredentialsNotFoundException.class,
                () -> new TianjiProcessAccess(guard(), CLOCK).require(TianjiProcessPermissions.GET_API));
    }

    @Test
    public void worker_http_requires_service_identity_scope_and_current_resource_policy() {
        var verifier = mock(IdpJwtVerifier.class);
        URI issuer = URI.create("https://idp.example/tenants/20");
        var service = new ServiceIdentityPrincipal("worker", "20", "worker", "token-id",
                URI.create("https://api.example/tianji"), 1, Set.of(TianjiProcessPermissions.WORKER_ACQUIRE_SCOPE),
                "xingyuan", "worker", "test", "credential", NOW.minusSeconds(60), NOW.plusSeconds(300));
        var noScope = new ServiceIdentityPrincipal("worker", "20", "worker", "token-id",
                URI.create("https://api.example/tianji"), 1, Set.of(TianjiProcessPermissions.READ_SCOPE),
                "xingyuan", "worker", "test", "credential", NOW.minusSeconds(60), NOW.plusSeconds(300));
        var reporter = new ServiceIdentityPrincipal("worker", "20", "worker", "token-id",
                URI.create("https://api.example/tianji"), 1, Set.of(TianjiProcessPermissions.WORKER_REPORT_SCOPE),
                "xingyuan", "worker", "test", "credential", NOW.minusSeconds(60), NOW.plusSeconds(300));
        when(verifier.verifyService("worker-token")).thenReturn(new AccessTokenVerification.Valid<>(service,
                Set.of(TianjiProcessPermissions.WORKER_ACQUIRE_SCOPE), null, issuer));
        when(verifier.verifyService("no-scope")).thenReturn(new AccessTokenVerification.Valid<>(noScope,
                Set.of(TianjiProcessPermissions.READ_SCOPE), null, issuer));
        when(verifier.verifyService("report-token")).thenReturn(new AccessTokenVerification.Valid<>(reporter,
                Set.of(TianjiProcessPermissions.WORKER_REPORT_SCOPE), null, issuer));
        when(verifier.verifyService("user-token")).thenReturn(new AccessTokenVerification.Invalid<>("PRINCIPAL_TYPE_MISMATCH"));
        var policy = new ProcessSecurityConfiguration().processEndpointAuthenticationPolicy();
        var identity = IdpBearerAuthenticationFilter.create(new UserAccessTokenVerifier(verifier),
                new ServiceAccessTokenVerifier(verifier), policy, new com.fasterxml.jackson.databind.ObjectMapper(),
                new VerifiedTenantContextFilter(), verifier);
        var authorization = new Rbac3BearerAuthenticationFilter(new AuthorizationSnapshotLoader(client, "tianji", CLOCK),
                new com.fasterxml.jackson.databind.ObjectMapper());
        var workers = mock(FlowableWorkerService.class);
        var actor = ProcessActor.verified(20, ProcessActor.SubjectType.SERVICE, "worker", issuer.toString());
        var command = new AcquireWorkerTaskCommand("riskCheck", "1");
        when(workers.acquire(actor, command)).thenReturn(new AcquireWorkerTaskResult(WorkerAcquireStatusEnum.EMPTY, null));
        String lease = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var complete = new CompleteWorkerTaskCommand("task", "occurrence", lease, "receipt", Map.of("approved", true));
        when(workers.complete(actor, complete)).thenReturn(new WorkerReceiptDTO("task", "occurrence", WorkerReceiptOutcomeEnum.COMPLETED, NOW));
        new WebApplicationContextRunner().withUserConfiguration(TestWeb.class)
                .withPropertyValues("stellar.tianji.process.api.enabled=true", "stellar.tianji.process.worker.enabled=true",
                        "egon.cola.platform.tianquan.shoubing.register-filter=false",
                        "egon.cola.platform.tianquan.jianshen.register-filter=false")
                .withBean(ProcessReleaseService.class, () -> mock(ProcessReleaseService.class))
                .withBean(ProcessExecutionService.class, () -> mock(ProcessExecutionService.class))
                .withBean(ProcessDecisionService.class, () -> mock(ProcessDecisionService.class))
                .withBean(ProcessApiSchemaVerifier.class, () -> mock(ProcessApiSchemaVerifier.class))
                .withBean(WorkerTopicRegistry.class, () -> mock(WorkerTopicRegistry.class))
                .withBean(FlowableWorkerService.class, () -> workers)
                .withBean(PermissionExecutionGuard.class, this::guard)
                .withBean(IdpBearerAuthenticationFilter.class, () -> identity)
                .withBean(Rbac3BearerAuthenticationFilter.class, () -> authorization)
                .run(context -> assertDoesNotThrow(() -> {
                    assertNull(context.getStartupFailure());
                    var mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context.getSourceApplicationContext())
                            .apply(springSecurity()).build();
                    String body = "{\"topic\":\"riskCheck\",\"schemaVersion\":\"1\"}";
                    mvc.perform(post("/api/tianji/v1/worker-tasks/acquire").contentType("application/json").content(body))
                            .andExpect(status().isUnauthorized());
                    var response = mvc.perform(post("/api/tianji/v1/worker-tasks/acquire").contentType("application/json").content(body)
                                    .header("Authorization", "Bearer worker-token"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("EMPTY")).andReturn();
                    assertNull(response.getRequest().getAttribute(VerifiedProcessIssuerFilter.class.getName() + ".issuer"));
                    assertNull(SecurityContextHolder.getContext().getAuthentication());
                    mvc.perform(post("/api/tianji/v1/worker-tasks/acquire").contentType("application/json").content(body)
                                    .header("Authorization", "Bearer user-token"))
                            .andExpect(status().isUnauthorized());
                    mvc.perform(post("/api/tianji/v1/worker-tasks/acquire").contentType("application/json").content(body)
                                    .header("Authorization", "Bearer no-scope"))
                            .andExpect(status().isForbidden());
                    byte[] completion = tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsBytes(complete);
                    mvc.perform(post("/api/tianji/v1/worker-tasks/complete").contentType("application/json").content(completion)
                                    .header("Authorization", "Bearer worker-token"))
                            .andExpect(status().isForbidden());
                    mvc.perform(post("/api/tianji/v1/worker-tasks/complete").contentType("application/json").content(completion)
                                    .header("Authorization", "Bearer report-token"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("COMPLETED"));
                    mvc.perform(post("/api/tianji/v1/worker-tasks/acquire").contentType("application/json").content(body)
                                    .header("Authorization", "Bearer worker-token").header("X-Egon-Tianji-Tenant", "21"))
                            .andExpect(status().isConflict());
                    var reduced = new java.util.HashSet<>(resources());
                    reduced.remove(TianjiProcessPermissions.WORKER_ACQUIRE_API);
                    serviceGranted.set(Set.copyOf(reduced));
                    mvc.perform(post("/api/tianji/v1/worker-tasks/acquire").contentType("application/json").content(body)
                                    .header("Authorization", "Bearer worker-token"))
                            .andExpect(status().isForbidden());
                    verify(workers, times(1)).acquire(actor, command);
                    verify(workers, times(1)).complete(actor, complete);
                }));
    }

    @Test
    public void inbox_http_requires_current_service_scope_policy_and_the_registered_dispatch_owner() {
        var verifier = mock(IdpJwtVerifier.class);
        URI issuer = URI.create("https://idp.example/tenants/20");
        var service = new ServiceIdentityPrincipal("agent-result-service", "20", "agent-result-service", "result-token-id",
                URI.create("https://api.example/tianji"), 1, Set.of(TianjiProcessPermissions.AGENT_RESULT_RECEIVE_SCOPE),
                "xingyuan", "agent", "test", "credential", NOW.minusSeconds(60), NOW.plusSeconds(300));
        var noScope = new ServiceIdentityPrincipal("agent-result-service", "20", "agent-result-service", "result-token-id",
                URI.create("https://api.example/tianji"), 1, Set.of(TianjiProcessPermissions.READ_SCOPE),
                "xingyuan", "agent", "test", "credential", NOW.minusSeconds(60), NOW.plusSeconds(300));
        when(verifier.verifyService("result-token")).thenReturn(new AccessTokenVerification.Valid<>(service,
                Set.of(TianjiProcessPermissions.AGENT_RESULT_RECEIVE_SCOPE), null, issuer));
        when(verifier.verifyService("no-result-scope")).thenReturn(new AccessTokenVerification.Valid<>(noScope,
                Set.of(TianjiProcessPermissions.READ_SCOPE), null, issuer));
        when(verifier.verifyService("result-user-token")).thenReturn(new AccessTokenVerification.Invalid<>("PRINCIPAL_TYPE_MISMATCH"));
        var policy = new ProcessSecurityConfiguration().processEndpointAuthenticationPolicy();
        var identity = IdpBearerAuthenticationFilter.create(new UserAccessTokenVerifier(verifier), new ServiceAccessTokenVerifier(verifier), policy,
                new com.fasterxml.jackson.databind.ObjectMapper(), new VerifiedTenantContextFilter(), verifier);
        var authorization = new Rbac3BearerAuthenticationFilter(new AuthorizationSnapshotLoader(client, "tianji", CLOCK), new com.fasterxml.jackson.databind.ObjectMapper());
        var actor = ProcessActor.verified(20, ProcessActor.SubjectType.SERVICE, "agent-result-service", issuer.toString());
        var owner = ProcessActor.verified(20, ProcessActor.SubjectType.SERVICE, "process-worker", issuer.toString());
        var producerRegistry = new AgentResultProducerRegistry(List.of(new AgentResultProducerRegistry.Registration(actor, "agent-east", "process-east", owner)));
        var inbox = mock(AgentResultInbox.class);
        var link = new AgentProcessLink("process-east", WorkerScopeTypeEnum.BPMN, "instance", "occurrence", DIGEST,
                NOW.plusSeconds(60).truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        var event = new AgentTerminalEvent(1, "agent-east", AgentTerminalEvent.eventIdFor("agent-east", 20, owner.issuerFingerprint(), owner.subjectId(), "run-one", 3),
                20, owner.issuerFingerprint(), owner.subjectId(), "intent", link, "review", 1, "run-one", 3, AgentRunStatusEnum.COMPLETED,
                NOW.truncatedTo(java.time.temporal.ChronoUnit.MICROS), DIGEST, null, "UNKNOWN");
        when(inbox.receive(eq(actor), any(AgentTerminalEvent.class))).thenAnswer(call -> {
            AgentTerminalEvent accepted = call.getArgument(1);
            producerRegistry.require(actor, accepted);
            return new AgentResultReceipt(accepted.eventId(), accepted.fingerprint(), AgentResultReceiptStateEnum.RECEIVED, accepted.finishedAt());
        });
        new WebApplicationContextRunner().withUserConfiguration(TestWeb.class)
                .withPropertyValues("stellar.tianji.process.api.enabled=true", "stellar.tianji.process.agent-results.enabled=true",
                        "egon.cola.platform.tianquan.shoubing.register-filter=false", "egon.cola.platform.tianquan.jianshen.register-filter=false")
                .withBean(ProcessReleaseService.class, () -> mock(ProcessReleaseService.class))
                .withBean(ProcessExecutionService.class, () -> mock(ProcessExecutionService.class))
                .withBean(ProcessDecisionService.class, () -> mock(ProcessDecisionService.class))
                .withBean(ProcessApiSchemaVerifier.class, () -> mock(ProcessApiSchemaVerifier.class))
                .withBean(AgentDispatchStore.class, () -> mock(AgentDispatchStore.class))
                .withBean(AgentResultProducerRegistry.class, () -> producerRegistry)
                .withBean(AgentResultInbox.class, () -> inbox)
                .withBean(PermissionExecutionGuard.class, this::guard)
                .withBean(IdpBearerAuthenticationFilter.class, () -> identity)
                .withBean(Rbac3BearerAuthenticationFilter.class, () -> authorization)
                .run(context -> assertDoesNotThrow(() -> {
                    assertNull(context.getStartupFailure());
                    var mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context.getSourceApplicationContext()).apply(springSecurity()).build();
                    byte[] body = tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsBytes(event);
                    String path = "/api/tianji/v1/agent-result-inbox";
                    mvc.perform(post(path).contentType("application/json").content(body)).andExpect(status().isUnauthorized());
                    var response = mvc.perform(post(path).contentType("application/json").content(body).header("Authorization", "Bearer result-token"))
                            .andExpect(status().isAccepted()).andExpect(jsonPath("$.state").value("RECEIVED")).andReturn();
                    assertNull(response.getRequest().getAttribute(VerifiedProcessIssuerFilter.class.getName() + ".issuer"));
                    assertNull(SecurityContextHolder.getContext().getAuthentication());
                    mvc.perform(post(path).contentType("application/json").content(body).header("Authorization", "Bearer result-user-token"))
                            .andExpect(status().isUnauthorized());
                    mvc.perform(post(path).contentType("application/json").content(body).header("Authorization", "Bearer no-result-scope"))
                            .andExpect(status().isForbidden());
                    mvc.perform(post(path).contentType("application/json").content(body).header("Authorization", "Bearer result-token")
                            .header("X-Egon-Tianji-Tenant", "21")).andExpect(status().isConflict());
                    var otherOwner = new AgentTerminalEvent(1, "agent-east", AgentTerminalEvent.eventIdFor("agent-east", 20, owner.issuerFingerprint(), "another-worker", "run-one", 3),
                            20, owner.issuerFingerprint(), "another-worker", "intent", link, "review", 1, "run-one", 3, event.status(), event.finishedAt(), DIGEST, null, "UNKNOWN");
                    mvc.perform(post(path).contentType("application/json").content(tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsBytes(otherOwner))
                            .header("Authorization", "Bearer result-token")).andExpect(status().isNotFound());
                    var otherTenant = new AgentTerminalEvent(1, "agent-east", AgentTerminalEvent.eventIdFor("agent-east", 21, owner.issuerFingerprint(), owner.subjectId(), "run-one", 3),
                            21, owner.issuerFingerprint(), owner.subjectId(), "intent", link, "review", 1, "run-one", 3, event.status(), event.finishedAt(), DIGEST, null, "UNKNOWN");
                    mvc.perform(post(path).contentType("application/json").content(tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsBytes(otherTenant))
                            .header("Authorization", "Bearer result-token")).andExpect(status().isNotFound());
                    serviceAvailable.set(false);
                    var unavailable = mvc.perform(post(path).contentType("application/json").content(body).header("Authorization", "Bearer result-token"))
                            .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("TIANJI_DEPENDENCY_UNAVAILABLE")).andReturn();
                    assertFalse(unavailable.getResponse().getContentAsString().contains("private-backend-details"));
                    serviceAvailable.set(true);
                    var reduced = new java.util.HashSet<>(resources()); reduced.remove(TianjiProcessPermissions.AGENT_RESULT_RECEIVE_API);
                    serviceGranted.set(Set.copyOf(reduced));
                    mvc.perform(post(path).contentType("application/json").content(body).header("Authorization", "Bearer result-token"))
                            .andExpect(status().isForbidden());
                    verify(inbox, times(1)).receive(actor, event);
                }));
    }

    @Test
    public void each_resource_requires_its_current_permission_and_matching_user_scope() {
        var request = new MockHttpServletRequest();
        VerifiedUserTokenCarrier.set(request, "verified-test-token");
        request.setAttribute(VerifiedProcessIssuerFilter.class.getName() + ".issuer", "https://idp.example/tenants/20");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        Map<String, String> required = Map.of(
                TianjiProcessPermissions.RELEASE_PUBLISH_API, TianjiProcessPermissions.RELEASE_PUBLISH,
                TianjiProcessPermissions.RELEASE_GET_API, TianjiProcessPermissions.RELEASE_READ,
                TianjiProcessPermissions.START_API, TianjiProcessPermissions.START,
                TianjiProcessPermissions.GET_API, TianjiProcessPermissions.READ,
                TianjiProcessPermissions.CORRELATION_LIST_API, TianjiProcessPermissions.READ,
                TianjiProcessPermissions.DECISION_API, TianjiProcessPermissions.DECISION_EXECUTE);
        Set<String> all = Set.copyOf(required.values());
        granted.set(all);
        SecurityContextHolder.getContext().setAuthentication(new Rbac3AuthenticationToken(
                new Rbac3UserDetails(USER, snapshot(all)), List.of(
                new SimpleGrantedAuthority("SCOPE_" + TianjiProcessPermissions.RELEASE_PUBLISH_SCOPE),
                new SimpleGrantedAuthority("SCOPE_" + TianjiProcessPermissions.RELEASE_READ_SCOPE),
                new SimpleGrantedAuthority("SCOPE_" + TianjiProcessPermissions.START_SCOPE),
                new SimpleGrantedAuthority("SCOPE_" + TianjiProcessPermissions.READ_SCOPE),
                new SimpleGrantedAuthority("SCOPE_" + TianjiProcessPermissions.DECISION_SCOPE))));
        var access = new TianjiProcessAccess(guard(), CLOCK);
        for (String resource : required.keySet()) assertEquals(20, access.require(resource).tenantId());
        required.forEach((resource, permission) -> {
            var reduced = new java.util.HashSet<>(all);
            reduced.remove(permission);
            granted.set(Set.copyOf(reduced));
            assertThrows(org.springframework.security.authorization.AuthorizationDeniedException.class, () -> access.require(resource));
        });
        granted.set(all);
        SecurityContextHolder.getContext().setAuthentication(new Rbac3AuthenticationToken(
                new Rbac3UserDetails(USER, snapshot(all)), List.of(new SimpleGrantedAuthority("SCOPE_" + TianjiProcessPermissions.READ_SCOPE))));
        assertEquals(20, access.require(TianjiProcessPermissions.GET_API).tenantId());
        assertThrows(org.springframework.security.authorization.AuthorizationDeniedException.class,
                () -> access.require(TianjiProcessPermissions.START_API));
    }

    @Test
    public void administrator_task_context_requires_both_current_permissions_and_both_user_scopes() {
        var request = new MockHttpServletRequest(); VerifiedUserTokenCarrier.set(request, "verified-test-token");
        request.setAttribute(VerifiedProcessIssuerFilter.class.getName() + ".issuer", "https://idp.example/tenants/20"); RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        Set<String> both = Set.of(TianjiProcessPermissions.TASK_READ, TianjiProcessPermissions.TASK_TRANSFER); granted.set(both);
        var scopes = List.of(new SimpleGrantedAuthority("SCOPE_" + HumanTaskClient.READ_SCOPE), new SimpleGrantedAuthority("SCOPE_" + HumanTaskClient.TRANSFER_SCOPE));
        SecurityContextHolder.getContext().setAuthentication(new Rbac3AuthenticationToken(new Rbac3UserDetails(USER, snapshot(both)), scopes));
        var access = new TianjiHumanTaskAccess(new TianjiProcessAccess(guard(), CLOCK), CLOCK);
        assertEquals(Set.of("50"), access.require(TianjiProcessPermissions.TASK_ADMIN_QUERY_API).roleIds());
        for (var missing : both) {
            granted.set(both.stream().filter(code -> !code.equals(missing)).collect(java.util.stream.Collectors.toUnmodifiableSet()));
            assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> access.require(TianjiProcessPermissions.TASK_ADMIN_QUERY_API));
        }
        granted.set(both);
        for (var scope : List.of(HumanTaskClient.READ_SCOPE, HumanTaskClient.TRANSFER_SCOPE)) {
            SecurityContextHolder.getContext().setAuthentication(new Rbac3AuthenticationToken(new Rbac3UserDetails(USER, snapshot(both)), List.of(new SimpleGrantedAuthority("SCOPE_" + scope))));
            assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> access.require(TianjiProcessPermissions.TASK_ADMIN_QUERY_API));
        }
        granted.set(Set.of(TianjiProcessPermissions.TASK_READ));
        SecurityContextHolder.getContext().setAuthentication(new Rbac3AuthenticationToken(new Rbac3UserDetails(USER, snapshot(granted.get())), List.of(new SimpleGrantedAuthority("SCOPE_" + HumanTaskClient.READ_SCOPE))));
        assertEquals(TianjiProcessPermissions.TASK_QUERY_API, access.require(TianjiProcessPermissions.TASK_QUERY_API).resourceKey());
        assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> access.require(TianjiProcessPermissions.TASK_ADMIN_QUERY_API));
    }

    @Test
    public void approval_verification_requires_a_current_service_resource_grant_and_exact_scope_and_never_accepts_user_authority() {
        var request = new MockHttpServletRequest(); request.setAttribute(VerifiedProcessIssuerFilter.class.getName() + ".issuer", "https://idp.example/tenants/20");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        var service = new ServiceIdentityPrincipal("approval-consumer", "20", "approval-consumer", "service-token", URI.create("https://api.example/tianji"), 1, Set.of(ApprovalClient.VERIFY_SCOPE),
                "xingyuan", "tianji", "test", "credential", NOW.minusSeconds(1), NOW.plusSeconds(60));
        SecurityContextHolder.getContext().setAuthentication(new IdpAuthenticationToken(service, List.of(), URI.create("https://idp.example/tenants/20")));
        var access = new TianjiApprovalVerificationAccess(new TianjiProcessAccess(guard(), CLOCK), CLOCK);
        assertEquals("approval-consumer", access.require().actor().subjectId());
        var reduced = new java.util.HashSet<>(resources()); reduced.remove(TianjiProcessPermissions.APPROVAL_VERIFY_API); serviceGranted.set(Set.copyOf(reduced));
        assertThrows(org.springframework.security.access.AccessDeniedException.class, access::require);
        serviceGranted.set(resources());
        var withoutScope = new ServiceIdentityPrincipal("approval-consumer", "20", "approval-consumer", "other-token", URI.create("https://api.example/tianji"), 1, Set.of(HumanTaskClient.READ_SCOPE),
                "xingyuan", "tianji", "test", "credential", NOW.minusSeconds(1), NOW.plusSeconds(60));
        SecurityContextHolder.getContext().setAuthentication(new IdpAuthenticationToken(withoutScope, List.of(), URI.create("https://idp.example/tenants/20")));
        assertThrows(org.springframework.security.access.AccessDeniedException.class, access::require);
        granted.set(Set.of(TianjiProcessPermissions.APPROVAL_VERIFY));
        VerifiedUserTokenCarrier.set(request, "verified-test-token");
        SecurityContextHolder.getContext().setAuthentication(new Rbac3AuthenticationToken(new Rbac3UserDetails(USER, snapshot(granted.get())), List.of(new SimpleGrantedAuthority("SCOPE_" + ApprovalClient.VERIFY_SCOPE))));
        assertThrows(org.springframework.security.access.AccessDeniedException.class, access::require);
    }

    @Test
    public void method_permission_annotation_matches_the_runtime_resource_policy() throws Exception {
        var request = new MockHttpServletRequest();
        VerifiedUserTokenCarrier.set(request, "verified-test-token");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        SecurityContextHolder.getContext().setAuthentication(new Rbac3AuthenticationToken(
                new Rbac3UserDetails(USER, snapshot(granted.get())),
                List.of(new SimpleGrantedAuthority("SCOPE_" + TianjiProcessPermissions.READ_SCOPE))));
        MethodInvocation invocation = mock(MethodInvocation.class);
        when(invocation.getMethod()).thenReturn(ProcessController.class.getMethod("instance", String.class));
        var manager = new Rbac3MethodAuthorizationManager(mock(AuthorizationService.class), guard());
        assertTrue(manager.check(() -> SecurityContextHolder.getContext().getAuthentication(), invocation).isGranted());
    }

    @Test
    public void case_user_resources_require_current_permission_and_scope_for_each_operation() {
        var request = new MockHttpServletRequest();
        request.setAttribute(VerifiedProcessIssuerFilter.class.getName() + ".issuer", "https://idp.example/tenants/20");
        VerifiedUserTokenCarrier.set(request, "verified-test-token"); RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        var permissions = Set.of(TianjiProcessPermissions.CASE_START, TianjiProcessPermissions.CASE_READ, TianjiProcessPermissions.CASE_PLAN_ITEM_ACT);
        var scopeCodes = Set.of(TianjiProcessPermissions.CASE_START_SCOPE, TianjiProcessPermissions.CASE_READ_SCOPE, TianjiProcessPermissions.CASE_PLAN_ITEM_ACT_SCOPE);
        var operations = Map.of(TianjiProcessPermissions.CASE_START_API, TianjiProcessPermissions.CASE_START,
                TianjiProcessPermissions.CASE_GET_API, TianjiProcessPermissions.CASE_READ,
                TianjiProcessPermissions.CASE_PLAN_ITEM_ACT_API, TianjiProcessPermissions.CASE_PLAN_ITEM_ACT);
        var operationScopes = Map.of(TianjiProcessPermissions.CASE_START_API, TianjiProcessPermissions.CASE_START_SCOPE,
                TianjiProcessPermissions.CASE_GET_API, TianjiProcessPermissions.CASE_READ_SCOPE,
                TianjiProcessPermissions.CASE_PLAN_ITEM_ACT_API, TianjiProcessPermissions.CASE_PLAN_ITEM_ACT_SCOPE);
        var access = new TianjiCaseAccess(new TianjiProcessAccess(guard(), CLOCK), CLOCK);
        for (var operation : operations.entrySet()) {
            granted.set(permissions);
            var authorities = scopeCodes.stream().map(scope -> new SimpleGrantedAuthority("SCOPE_" + scope)).toList();
            SecurityContextHolder.getContext().setAuthentication(new Rbac3AuthenticationToken(new Rbac3UserDetails(USER, snapshot(permissions)), authorities));
            var allowed = access.require(operation.getKey());
            assertEquals(ProcessActor.SubjectType.USER, allowed.actor().subjectType()); assertEquals(Set.of("50"), allowed.roleIds());
            assertEquals(operation.getKey(), allowed.resourceKey()); assertEquals(2, allowed.authVersion()); assertEquals(3, allowed.policyVersion());
            granted.set(permissions.stream().filter(permission -> !permission.equals(operation.getValue())).collect(java.util.stream.Collectors.toUnmodifiableSet()));
            assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> access.require(operation.getKey()));
            granted.set(permissions);
            var reducedScopes = scopeCodes.stream().filter(scope -> !scope.equals(operationScopes.get(operation.getKey())))
                    .map(scope -> new SimpleGrantedAuthority("SCOPE_" + scope)).toList();
            SecurityContextHolder.getContext().setAuthentication(new Rbac3AuthenticationToken(new Rbac3UserDetails(USER, snapshot(permissions)), reducedScopes));
            assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> access.require(operation.getKey()));
        }
    }

    @Test
    public void case_service_start_and_get_require_current_resource_and_scope_and_never_gain_operator_authority() {
        var request = new MockHttpServletRequest(); request.setAttribute(VerifiedProcessIssuerFilter.class.getName() + ".issuer", "https://idp.example/tenants/20");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        var scopes = Set.of(TianjiProcessPermissions.CASE_START_SCOPE, TianjiProcessPermissions.CASE_READ_SCOPE, TianjiProcessPermissions.CASE_PLAN_ITEM_ACT_SCOPE);
        var service = new ServiceIdentityPrincipal("case-consumer", "20", "case-consumer", "case-token", URI.create("https://api.example/tianji"), 1, scopes,
                "xingyuan", "tianji", "test", "credential", NOW.minusSeconds(1), NOW.plusSeconds(60));
        SecurityContextHolder.getContext().setAuthentication(new IdpAuthenticationToken(service, List.of(), URI.create("https://idp.example/tenants/20")));
        var access = new TianjiCaseAccess(new TianjiProcessAccess(guard(), CLOCK), CLOCK);
        for (var resource : List.of(TianjiProcessPermissions.CASE_START_API, TianjiProcessPermissions.CASE_GET_API)) {
            var context = access.require(resource); assertEquals(ProcessActor.SubjectType.SERVICE, context.actor().subjectType());
            assertTrue(context.roleIds().isEmpty()); assertEquals("case-consumer", context.actor().subjectId());
        }
        assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> access.require(TianjiProcessPermissions.CASE_PLAN_ITEM_ACT_API));
        var reduced = new java.util.HashSet<>(resources()); reduced.remove(TianjiProcessPermissions.CASE_GET_API); serviceGranted.set(Set.copyOf(reduced));
        assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> access.require(TianjiProcessPermissions.CASE_GET_API));
        serviceGranted.set(resources());
        var wrongScope = new ServiceIdentityPrincipal("case-consumer", "20", "case-consumer", "case-other-token", URI.create("https://api.example/tianji"), 1,
                Set.of(TianjiProcessPermissions.CASE_START_SCOPE), "xingyuan", "tianji", "test", "credential", NOW.minusSeconds(1), NOW.plusSeconds(60));
        SecurityContextHolder.getContext().setAuthentication(new IdpAuthenticationToken(wrongScope, List.of(), URI.create("https://idp.example/tenants/20")));
        assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> access.require(TianjiProcessPermissions.CASE_GET_API));
    }

    @Test
    public void governed_start_routes_preserve_service_identity_and_current_permissions() {
        var releases = mock(ProcessReleaseService.class);
        var processes = mock(ProcessExecutionService.class);
        var command = new StartProcessCommand("baseline", "s07-release", "s07-order", "s07-intent", "s07-intent",
                Map.of("amount", 10L));
        var definition = new ProcessReleaseService.Definition(
                Type.BPMN,
                command.definitionKey(), "definition-id", "deployment-id", 1, DIGEST,
                Map.of("amount", ValueType.INTEGER));
        var release = new ProcessReleaseService.Release(command.releaseVersion(), DIGEST, NOW, List.of(definition));
        when(releases.get(S07_SERVICE_ACTOR, command.releaseVersion())).thenReturn(release);
        when(processes.start(eq(S07_SERVICE_ACTOR), any(ProcessExecutionService.StartCommand.class))).thenAnswer(call -> {
            ProcessExecutionService.StartCommand input = call.getArgument(1);
            return new ProcessExecutionService.Snapshot("s07-instance", input.releaseKey(), input.definitionKey(),
                    input.businessKey(), input.correlationId(), ProcessExecutionService.State.ACTIVE, NOW, null);
        });

        assertEquals("s07-instance", verifyServiceStartRoutes(releases, processes, release, command).instanceId());
        verify(releases).get(S07_SERVICE_ACTOR, command.releaseVersion());
        verify(processes, times(2)).start(S07_SERVICE_ACTOR,
                new ProcessExecutionService.StartCommand(command.releaseVersion(), command.definitionKey(),
                        command.businessKey(), command.commandId(), command.correlationId(), command.variables()));
        verifyNoMoreInteractions(releases, processes);
    }

    /** Shared servlet and permission probe. PostgreSQL supplies the real release and execution services. */
    public static ProcessInstanceDTO verifyServiceStartRoutes(ProcessReleaseService releases, ProcessExecutionService processes,
            ProcessReleaseService.Release release, StartProcessCommand command) {
        var permissions = new ProcessPermissionIntegrationTest();
        permissions.granted.set(Set.of(TianjiProcessPermissions.RELEASE_READ));
        var verifier = mock(IdpJwtVerifier.class);
        var scopes = Set.of(TianjiProcessPermissions.RELEASE_READ_SCOPE, TianjiProcessPermissions.START_SCOPE);
        var readOnly = Set.of(TianjiProcessPermissions.RELEASE_READ_SCOPE);
        verifyStartServiceToken(verifier, "start-service", "20", S07_ISSUER, scopes);
        verifyStartServiceToken(verifier, "start-service-no-scope", "20", S07_ISSUER, readOnly);
        verifyStartServiceToken(verifier, "start-foreign-tenant", "21", URI.create("https://idp.example/tenants/21"), scopes);
        when(verifier.verifyAny("start-untrusted")).thenReturn(new AccessTokenVerification.Invalid<>("ISSUER_NOT_TRUSTED"));
        when(verifier.verifyAny("start-same-name-user")).thenReturn(new AccessTokenVerification.Valid<>(USER, scopes, null, S07_ISSUER));

        var filterMapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var identity = IdpBearerAuthenticationFilter.create(new UserAccessTokenVerifier(verifier),
                new ServiceAccessTokenVerifier(verifier), new ProcessSecurityConfiguration().processEndpointAuthenticationPolicy(),
                filterMapper, new VerifiedTenantContextFilter(), verifier);
        var authorization = new Rbac3BearerAuthenticationFilter(
                new AuthorizationSnapshotLoader(permissions.client, "tianji", CLOCK), filterMapper);
        var mapper = JsonMapper.builder().build();
        var started = new AtomicReference<ProcessInstanceDTO>();
        String releasePath = "/api/tianji/v1/process-releases/" + release.releaseKey();
        String service = "Bearer start-service";

        new WebApplicationContextRunner().withUserConfiguration(TestWeb.class)
                .withPropertyValues("stellar.tianji.process.api.enabled=true",
                        "egon.cola.platform.tianquan.shoubing.register-filter=false",
                        "egon.cola.platform.tianquan.jianshen.register-filter=false")
                .withBean(ProcessReleaseService.class, () -> releases)
                .withBean(ProcessExecutionService.class, () -> processes)
                .withBean(ProcessDecisionService.class, () -> mock(ProcessDecisionService.class))
                .withBean(ProcessApiSchemaVerifier.class, () -> mock(ProcessApiSchemaVerifier.class))
                .withBean(PermissionExecutionGuard.class, permissions::guard)
                .withBean(IdpBearerAuthenticationFilter.class, () -> identity)
                .withBean(Rbac3BearerAuthenticationFilter.class, () -> authorization)
                .run(context -> assertDoesNotThrow(() -> {
                    assertNull(context.getStartupFailure());
                    var mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context.getSourceApplicationContext())
                            .apply(springSecurity()).build();

                    permissions.serviceGranted.set(Set.of(TianjiProcessPermissions.START_API));
                    mvc.perform(get(releasePath).header("Authorization", service)).andExpect(status().isForbidden());
                    permissions.serviceGranted.set(Set.of(TianjiProcessPermissions.RELEASE_GET_API));
                    mvc.perform(startRequest(mapper, command, "-no-grant").header("Authorization", service))
                            .andExpect(status().isForbidden());

                    permissions.serviceGranted.set(Set.of(TianjiProcessPermissions.RELEASE_GET_API, TianjiProcessPermissions.START_API));
                    var model = release.definitions().getFirst();
                    mvc.perform(get(releasePath).header("Authorization", service))
                            .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                            .andExpect(jsonPath("$.releaseVersion").value(release.releaseKey()))
                            .andExpect(jsonPath("$.manifestSha256").value(release.manifestSha256()))
                            .andExpect(jsonPath("$.models[0].definitionKey").value(model.definitionKey()))
                            .andExpect(jsonPath("$.models[0].contentSha256").value(model.modelSha256()))
                            .andExpect(jsonPath("$.models[0].inputs.amount").value("INTEGER"));

                    mvc.perform(startRequest(mapper, command, "-anonymous")).andExpect(status().isUnauthorized());
                    mvc.perform(startRequest(mapper, command, "-untrusted").header("Authorization", "Bearer start-untrusted"))
                            .andExpect(status().isUnauthorized());
                    mvc.perform(startRequest(mapper, command, "-no-scope").header("Authorization", "Bearer start-service-no-scope"))
                            .andExpect(status().isForbidden());
                    mvc.perform(startRequest(mapper, command, "-foreign").header("Authorization", "Bearer start-foreign-tenant"))
                            .andExpect(status().isForbidden());
                    mvc.perform(startRequest(mapper, command, "-forged-tenant").header("Authorization", service)
                                    .header("X-Egon-Tianji-Tenant", "21"))
                            .andExpect(status().isConflict());
                    mvc.perform(startRequest(mapper, command, "-same-name-user").header("Authorization", "Bearer start-same-name-user"))
                            .andExpect(status().isForbidden());

                    byte[] first = mvc.perform(startRequest(mapper, command, "").header("Authorization", service))
                            .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                            .andReturn().getResponse().getContentAsByteArray();
                    byte[] retry = mvc.perform(startRequest(mapper, command, "").header("Authorization", service))
                            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
                    var instance = mapper.readValue(first, ProcessInstanceDTO.class);
                    assertEquals(instance, mapper.readValue(retry, ProcessInstanceDTO.class));
                    assertEquals(command.definitionKey(), instance.definitionKey());
                    assertEquals(command.releaseVersion(), instance.releaseVersion());
                    assertEquals(command.businessKey(), instance.businessKey());
                    assertEquals(command.correlationId(), instance.correlationId());
                    assertNull(SecurityContextHolder.getContext().getAuthentication());
                    started.set(instance);
                }));
        return java.util.Objects.requireNonNull(started.get());
    }

    private static void verifyStartServiceToken(IdpJwtVerifier verifier, String token, String tenant, URI issuer, Set<String> scopes) {
        var principal = new ServiceIdentityPrincipal(USER.subject(), tenant, USER.subject(), token, URI.create("https://api.example/tianji"),
                1, scopes, "xingyuan", "tianji", "test", "credential", NOW.minusSeconds(60), NOW.plusSeconds(300));
        when(verifier.verifyAny(token)).thenReturn(new AccessTokenVerification.Valid<>(principal, scopes, null, issuer));
    }

    private static MockHttpServletRequestBuilder startRequest(JsonMapper mapper, StartProcessCommand command, String suffix) {
        var request = new StartProcessCommand(command.definitionKey(), command.releaseVersion(), command.businessKey(),
                command.commandId() + suffix, command.correlationId() + suffix, command.variables());
        return post("/api/tianji/v1/process-instances").contentType("application/json").content(mapper.writeValueAsBytes(request));
    }

    private PermissionExecutionGuard guard() {
        var registry = new PermissionPolicyRegistry(manifest, DIGEST, CLOCK, List.of(SCOPE));
        var scopes = new Rbac3StarterProperties.UserScopePolicyProperties().setEnabled(true)
                .setPermissionScopes(Map.of(TianjiProcessPermissions.READ, Set.of(TianjiProcessPermissions.READ_SCOPE),
                        TianjiProcessPermissions.START, Set.of(TianjiProcessPermissions.START_SCOPE),
                        TianjiProcessPermissions.RELEASE_PUBLISH, Set.of(TianjiProcessPermissions.RELEASE_PUBLISH_SCOPE),
                        TianjiProcessPermissions.RELEASE_READ, Set.of(TianjiProcessPermissions.RELEASE_READ_SCOPE),
                        TianjiProcessPermissions.DECISION_EXECUTE, Set.of(TianjiProcessPermissions.DECISION_SCOPE),
                        TianjiProcessPermissions.WORKER_ACQUIRE, Set.of(TianjiProcessPermissions.WORKER_ACQUIRE_SCOPE),
                        TianjiProcessPermissions.WORKER_REPORT, Set.of(TianjiProcessPermissions.WORKER_REPORT_SCOPE)));
        var taskScopes = new java.util.HashMap<>(scopes.getPermissionScopes());
        taskScopes.put(TianjiProcessPermissions.CANCEL, Set.of(TianjiProcessPermissions.CANCEL_SCOPE));
        taskScopes.put(TianjiProcessPermissions.TASK_READ, Set.of(HumanTaskClient.READ_SCOPE)); taskScopes.put(TianjiProcessPermissions.TASK_TRANSFER, Set.of(HumanTaskClient.TRANSFER_SCOPE));
        taskScopes.put(TianjiProcessPermissions.TASK_CLAIM, Set.of(HumanTaskClient.CLAIM_SCOPE)); taskScopes.put(TianjiProcessPermissions.TASK_COMPLETE, Set.of(HumanTaskClient.COMPLETE_SCOPE)); scopes.setPermissionScopes(taskScopes);
        taskScopes.put(TianjiProcessPermissions.CASE_START, Set.of(TianjiProcessPermissions.CASE_START_SCOPE));
        taskScopes.put(TianjiProcessPermissions.CASE_READ, Set.of(TianjiProcessPermissions.CASE_READ_SCOPE));
        taskScopes.put(TianjiProcessPermissions.CASE_PLAN_ITEM_ACT, Set.of(TianjiProcessPermissions.CASE_PLAN_ITEM_ACT_SCOPE)); scopes.setPermissionScopes(taskScopes);
        return new PermissionExecutionGuard(registry, new CurrentRbac3User(), new AuthorizationSnapshotLoader(client, "tianji", CLOCK),
                new PermissionServicePolicyGuard(registry, client, "tianji", CLOCK), scopes);
    }

    private PermissionManifest manifest() {
        var resources = List.of(
                resource(TianjiProcessPermissions.CASE_START_API, TianjiProcessPermissions.CASE_START, TianjiProcessPermissions.CASE_START_SCOPE,
                        "POST", "/api/tianji/v1/cases/start", "api.case.start"),
                resource(TianjiProcessPermissions.CASE_GET_API, TianjiProcessPermissions.CASE_READ, TianjiProcessPermissions.CASE_READ_SCOPE,
                        "POST", "/api/tianji/v1/cases/get", "api.case.get"),
                new PermissionManifest.ResourceDefinition(TianjiProcessPermissions.CASE_PLAN_ITEM_ACT_API, ResourceType.API,
                        Map.of("methods", List.of("POST"), "paths", List.of("/api/tianji/v1/cases/act-plan-item")), ResourceAccess.PROTECTED,
                        new PermissionRequirement(PermissionMode.ALL, List.of(TianjiProcessPermissions.CASE_PLAN_ITEM_ACT)), null,
                        List.of(PermissionManifest.PrincipalType.USER), List.of(TianjiProcessPermissions.CASE_PLAN_ITEM_ACT_SCOPE),
                        new PermissionManifest.I18nReference("tianji.process.permissions", "api.case.actPlanItem"), DefinitionLifecycle.ACTIVE),
                resource(TianjiProcessPermissions.GET_API, TianjiProcessPermissions.READ, TianjiProcessPermissions.READ_SCOPE,
                        "GET", "/api/tianji/v1/process-instances/{instanceId}", "api.process.get"),
                resource(TianjiProcessPermissions.START_RECEIPT_GET_API, TianjiProcessPermissions.READ, TianjiProcessPermissions.READ_SCOPE,
                        "GET", "/api/tianji/v1/process-start-receipts", "api.process.startReceipt"),
                resource(TianjiProcessPermissions.CORRELATION_LIST_API, TianjiProcessPermissions.READ, TianjiProcessPermissions.READ_SCOPE,
                        "GET", "/api/tianji/v1/process-instance-correlations", "api.process.correlations"),
                controlResource(TianjiProcessPermissions.CONTROL_API, "GET",
                        "/api/tianji/v1/process-instances/{instanceId}/control", "api.process.control"),
                controlResource(TianjiProcessPermissions.CANCEL_API, "POST",
                        "/api/tianji/v1/process-instances/{instanceId}/cancellations", "api.process.cancel"),
                resource(TianjiProcessPermissions.START_API, TianjiProcessPermissions.START, TianjiProcessPermissions.START_SCOPE,
                        "POST", "/api/tianji/v1/process-instances", "api.process.start"),
                resource(TianjiProcessPermissions.RELEASE_GET_API, TianjiProcessPermissions.RELEASE_READ, TianjiProcessPermissions.RELEASE_READ_SCOPE,
                        "GET", "/api/tianji/v1/process-releases/{releaseVersion}", "api.release.get"),
                resource(TianjiProcessPermissions.RELEASE_PUBLISH_API, TianjiProcessPermissions.RELEASE_PUBLISH, TianjiProcessPermissions.RELEASE_PUBLISH_SCOPE,
                        "POST", "/api/tianji/v1/process-releases", "api.release.publish"),
                resource(TianjiProcessPermissions.DECISION_API, TianjiProcessPermissions.DECISION_EXECUTE, TianjiProcessPermissions.DECISION_SCOPE,
                        "POST", "/api/tianji/v1/decisions/evaluate", "api.decision.evaluate"),
                workerResource(TianjiProcessPermissions.WORKER_ACQUIRE_API, TianjiProcessPermissions.WORKER_ACQUIRE,
                        TianjiProcessPermissions.WORKER_ACQUIRE_SCOPE, "/api/tianji/v1/worker-tasks/acquire", "api.worker.acquire"),
                workerResource(TianjiProcessPermissions.WORKER_COMPLETE_API, TianjiProcessPermissions.WORKER_REPORT,
                        TianjiProcessPermissions.WORKER_REPORT_SCOPE, "/api/tianji/v1/worker-tasks/complete", "api.worker.complete"),
                workerResource(TianjiProcessPermissions.WORKER_FAIL_API, TianjiProcessPermissions.WORKER_REPORT,
                        TianjiProcessPermissions.WORKER_REPORT_SCOPE, "/api/tianji/v1/worker-tasks/fail", "api.worker.fail"),
                workerResource(TianjiProcessPermissions.AGENT_RESULT_RECEIVE_API, TianjiProcessPermissions.AGENT_RESULT_RECEIVE,
                        TianjiProcessPermissions.AGENT_RESULT_RECEIVE_SCOPE, "/api/tianji/v1/agent-result-inbox", "api.agent.result.receive"),
                taskResource(TianjiProcessPermissions.TASK_GET_API, List.of(TianjiProcessPermissions.TASK_READ), List.of(HumanTaskClient.READ_SCOPE), "get"),
                taskResource(TianjiProcessPermissions.TASK_QUERY_API, List.of(TianjiProcessPermissions.TASK_READ), List.of(HumanTaskClient.READ_SCOPE), "query"),
                taskResource(TianjiProcessPermissions.TASK_CLAIM_API, List.of(TianjiProcessPermissions.TASK_CLAIM), List.of(HumanTaskClient.CLAIM_SCOPE), "claim"),
                taskResource(TianjiProcessPermissions.TASK_UNCLAIM_API, List.of(TianjiProcessPermissions.TASK_CLAIM), List.of(HumanTaskClient.CLAIM_SCOPE), "unclaim"),
                taskResource(TianjiProcessPermissions.TASK_TRANSFER_API, List.of(TianjiProcessPermissions.TASK_TRANSFER), List.of(HumanTaskClient.TRANSFER_SCOPE), "transfer"),
                taskResource(TianjiProcessPermissions.TASK_COMPLETE_API, List.of(TianjiProcessPermissions.TASK_COMPLETE), List.of(HumanTaskClient.COMPLETE_SCOPE), "complete"),
                taskResource(TianjiProcessPermissions.TASK_ADMIN_QUERY_API, List.of(TianjiProcessPermissions.TASK_READ, TianjiProcessPermissions.TASK_TRANSFER), List.of(HumanTaskClient.READ_SCOPE, HumanTaskClient.TRANSFER_SCOPE), "admin/query"),
                workerResource(TianjiProcessPermissions.APPROVAL_VERIFY_API, TianjiProcessPermissions.APPROVAL_VERIFY, ApprovalClient.VERIFY_SCOPE, ApprovalClient.PATH, "api.task.approval.verify"));
        return new PermissionManifest("1.0", new PermissionManifest.Application("xingyuan", "tianji"),
                new PermissionManifest.Producer("tianji-process-java", PermissionManifest.ProducerKind.JAVA,
                        PermissionManifest.SnapshotMode.FULL, List.of("tianji.api.process."), List.of("process-server"),
                        List.of("process-server"), false),
                new PermissionManifest.Artifact("tianji-service", "a".repeat(40), "build-1", "1"),
                List.of(), List.of(TianjiProcessPermissions.CASE_START, TianjiProcessPermissions.CASE_READ, TianjiProcessPermissions.CASE_PLAN_ITEM_ACT, TianjiProcessPermissions.READ, TianjiProcessPermissions.CANCEL, TianjiProcessPermissions.START, TianjiProcessPermissions.RELEASE_READ,
                TianjiProcessPermissions.RELEASE_PUBLISH, TianjiProcessPermissions.DECISION_EXECUTE,
                TianjiProcessPermissions.WORKER_ACQUIRE, TianjiProcessPermissions.WORKER_REPORT, TianjiProcessPermissions.AGENT_RESULT_RECEIVE,
                TianjiProcessPermissions.TASK_READ, TianjiProcessPermissions.TASK_CLAIM, TianjiProcessPermissions.TASK_COMPLETE, TianjiProcessPermissions.TASK_TRANSFER, TianjiProcessPermissions.APPROVAL_VERIFY), resources, List.of(), List.of());
    }

    private static PermissionManifest.ResourceDefinition resource(String key, String permission, String scope,
                                                                  String method, String path, String label) {
        return new PermissionManifest.ResourceDefinition(key, ResourceType.API, Map.of("methods", List.of(method), "paths", List.of(path)),
                ResourceAccess.PROTECTED, new PermissionRequirement(PermissionMode.ALL, List.of(permission)), null,
                List.of(PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE), List.of(scope),
                new PermissionManifest.I18nReference("tianji.process.permissions", label), DefinitionLifecycle.ACTIVE);
    }

    private static PermissionManifest.ResourceDefinition controlResource(String key, String method, String path, String label) {
        return new PermissionManifest.ResourceDefinition(key, ResourceType.API,
                Map.of("methods", List.of(method), "paths", List.of(path)), ResourceAccess.PROTECTED,
                new PermissionRequirement(PermissionMode.ALL,
                        List.of(TianjiProcessPermissions.READ, TianjiProcessPermissions.CANCEL)), null,
                List.of(PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE),
                List.of(TianjiProcessPermissions.READ_SCOPE, TianjiProcessPermissions.CANCEL_SCOPE),
                new PermissionManifest.I18nReference("tianji.process.permissions", label), DefinitionLifecycle.ACTIVE);
    }

    private static PermissionManifest.ResourceDefinition workerResource(String key, String permission, String scope,
                                                                        String path, String label) {
        return new PermissionManifest.ResourceDefinition(key, ResourceType.API, Map.of("methods", List.of("POST"), "paths", List.of(path)),
                ResourceAccess.PROTECTED, new PermissionRequirement(PermissionMode.ALL, List.of(permission)), null,
                List.of(PermissionManifest.PrincipalType.SERVICE), List.of(scope),
                new PermissionManifest.I18nReference("tianji.process.permissions", label), DefinitionLifecycle.ACTIVE);
    }

    private static PermissionManifest.ResourceDefinition taskResource(String key, List<String> permissions, List<String> scopes, String path) {
        return new PermissionManifest.ResourceDefinition(key, ResourceType.API, Map.of("methods", List.of("POST"), "paths", List.of(HumanTaskClient.PATH + '/' + path)),
                ResourceAccess.PROTECTED, new PermissionRequirement(PermissionMode.ALL, permissions), null, List.of(PermissionManifest.PrincipalType.USER), scopes,
                new PermissionManifest.I18nReference("tianji.process.permissions", "api.task." + ("admin/query".equals(path) ? "adminQuery" : path)), DefinitionLifecycle.ACTIVE);
    }

    private static Set<String> resources() {
        return Set.of(TianjiProcessPermissions.CASE_START_API, TianjiProcessPermissions.CASE_GET_API, TianjiProcessPermissions.CASE_PLAN_ITEM_ACT_API,
                TianjiProcessPermissions.GET_API, TianjiProcessPermissions.CORRELATION_LIST_API, TianjiProcessPermissions.START_RECEIPT_GET_API,
                TianjiProcessPermissions.CONTROL_API, TianjiProcessPermissions.CANCEL_API,
                TianjiProcessPermissions.START_API, TianjiProcessPermissions.RELEASE_GET_API,
                TianjiProcessPermissions.RELEASE_PUBLISH_API, TianjiProcessPermissions.DECISION_API,
                TianjiProcessPermissions.WORKER_ACQUIRE_API, TianjiProcessPermissions.WORKER_COMPLETE_API, TianjiProcessPermissions.WORKER_FAIL_API,
                TianjiProcessPermissions.AGENT_RESULT_RECEIVE_API, TianjiProcessPermissions.TASK_GET_API, TianjiProcessPermissions.TASK_QUERY_API, TianjiProcessPermissions.TASK_ADMIN_QUERY_API,
                TianjiProcessPermissions.TASK_CLAIM_API, TianjiProcessPermissions.TASK_UNCLAIM_API, TianjiProcessPermissions.TASK_TRANSFER_API, TianjiProcessPermissions.TASK_COMPLETE_API, TianjiProcessPermissions.APPROVAL_VERIFY_API);
    }

    private RuntimePolicyBinding binding() {
        var hashes = new PermissionManifestCanonicalizer().digests(manifest);
        return new RuntimePolicyBinding("tianji-process-java", "1", DIGEST, hashes.policyDigest(), hashes.manifestDigest());
    }

    private SystemAuthorizationSnapshot snapshot(Set<String> permissions) {
        var view = new EffectivePermissionSnapshot(snapshotIssuer.get(), USER.subject(), SCOPE,
                "1", "2", "3", new EffectivePermissionSnapshot.ActiveRoleContext("tianji", List.of("50"), List.of("50")),
                permissions.stream().sorted().toList(), NOW.plusSeconds(30));
        return new SystemAuthorizationSnapshot("20", USER.subject(), "60", "tianji", 2, 3, List.of("50"), null, null,
                permissions, resources(), Map.of(), Map.of(), "checksum", NOW,
                view.snapshotExpiresAt(), view, binding());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    @Import({ProcessSecurityConfiguration.class, ProcessController.class, ProcessStartReceiptController.class, WorkerController.class,
        AgentResultInboxController.class, ProcessApiErrors.class, ProcessRequestBodyAdvice.class})
    public static class TestWeb { }
}
