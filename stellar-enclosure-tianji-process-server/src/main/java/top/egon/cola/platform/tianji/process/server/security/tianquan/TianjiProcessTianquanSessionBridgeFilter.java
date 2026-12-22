package top.egon.cola.platform.tianji.process.server.security.tianquan;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import top.egon.cola.platform.tianji.process.server.security.TianjiProcessPermissions;
import top.egon.cola.platform.tianquan.auth.starter.TianquanClientCredentialsClient;
import top.egon.cola.platform.tianquan.auth.starter.TianquanJwtVerificationException;
import top.egon.cola.platform.tianquan.auth.starter.TianquanJwtVerifier;
import top.egon.cola.platform.tianquan.auth.starter.TianquanVerifiedJwtVO;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanCompiledScopeVO;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeProvider;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanMeDataScopeVO;
import top.egon.cola.platform.tianquan.jianshen.contract.authorization.ActiveRoleDescriptor;
import top.egon.cola.platform.tianquan.jianshen.contract.authorization.DataScopeDecision;
import top.egon.cola.platform.tianquan.jianshen.contract.authorization.Decision;
import top.egon.cola.platform.tianquan.jianshen.contract.authorization.RuntimePolicyBinding;
import top.egon.cola.platform.tianquan.jianshen.contract.authorization.SystemAuthorizationSnapshot;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.CatalogScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.EffectivePermissionSnapshot;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ManifestDigests;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionPolicyRegistry;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3AuthenticationToken;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3UserDetails;
import top.egon.cola.platform.tianquan.shoubing.contract.AuthenticationContext;
import top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal;
import top.egon.cola.platform.tianquan.shoubing.starter.security.VerifiedUserTokenCarrier;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Bridges verified Tianquan opaque session tokens (e.g. {@code tq_...}) into Tianji Process API's
 * {@link Rbac3AuthenticationToken} security context while leaving legacy OAuth2 JWT requests untouched.
 */
@Slf4j
public class TianjiProcessTianquanSessionBridgeFilter extends OncePerRequestFilter {

    public static final String TOKEN_ID_PREFIX = "tq-session-";
    private static final ConcurrentHashMap<String, SystemAuthorizationSnapshot> ACTIVE_BRIDGED_SNAPSHOTS =
            new ConcurrentHashMap<>();

    public static SystemAuthorizationSnapshot getBridgedSnapshot(String tokenId) {
        return tokenId == null ? null : ACTIVE_BRIDGED_SNAPSHOTS.get(tokenId);
    }

    private static final Set<String> PROCESS_PERMISSIONS = Set.of(
            TianjiProcessPermissions.CASE_START,
            TianjiProcessPermissions.CASE_READ,
            TianjiProcessPermissions.CASE_PLAN_ITEM_ACT,
            TianjiProcessPermissions.RELEASE_PUBLISH,
            TianjiProcessPermissions.RELEASE_READ,
            TianjiProcessPermissions.RELEASE_ACTIVATE,
            TianjiProcessPermissions.START,
            TianjiProcessPermissions.READ,
            TianjiProcessPermissions.OBSERVE,
            TianjiProcessPermissions.DATA_READ,
            TianjiProcessPermissions.DIAGNOSTIC_READ,
            TianjiProcessPermissions.CANCEL,
            TianjiProcessPermissions.WORKER_RECOVER,
            TianjiProcessPermissions.NODE_RETRY,
            TianjiProcessPermissions.EVENT_INGEST,
            TianjiProcessPermissions.DECISION_EXECUTE
    );

    private static final Set<String> PROCESS_SCOPES = Set.of(
            "tianji:entry",
            TianjiProcessPermissions.CASE_START_SCOPE,
            TianjiProcessPermissions.CASE_READ_SCOPE,
            TianjiProcessPermissions.CASE_PLAN_ITEM_ACT_SCOPE,
            TianjiProcessPermissions.RELEASE_PUBLISH_SCOPE,
            TianjiProcessPermissions.RELEASE_READ_SCOPE,
            TianjiProcessPermissions.RELEASE_ACTIVATE_SCOPE,
            TianjiProcessPermissions.START_SCOPE,
            TianjiProcessPermissions.READ_SCOPE,
            TianjiProcessPermissions.OBSERVE_SCOPE,
            TianjiProcessPermissions.DATA_READ_SCOPE,
            TianjiProcessPermissions.DIAGNOSTIC_READ_SCOPE,
            TianjiProcessPermissions.CANCEL_SCOPE,
            TianjiProcessPermissions.WORKER_RECOVER_SCOPE,
            TianjiProcessPermissions.NODE_RETRY_SCOPE,
            TianjiProcessPermissions.EVENT_INGEST_SCOPE,
            TianjiProcessPermissions.DECISION_SCOPE
    );

    private static final List<String> BRIDGE_AUTHORITIES = buildBridgeAuthorities();

    private static List<String> buildBridgeAuthorities() {
        LinkedHashSet<String> authorities = new LinkedHashSet<>();
        for (String scope : PROCESS_SCOPES) {
            authorities.add("SCOPE_" + scope);
        }
        for (String perm : PROCESS_PERMISSIONS) {
            authorities.add("CAP_" + perm);
            authorities.add("PERM_" + perm);
        }
        return List.copyOf(authorities);
    }

    private final TianjiProcessTianquanActorResolver actorResolver;
    private final RegistryMetadata registryMetadata;
    private final TianquanJwtVerifier jwtVerifier;
    private final ObjectProvider<TianquanDataScopeProvider> dataScopeProviders;
    private final boolean failClosed;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public TianjiProcessTianquanSessionBridgeFilter(
            TianjiProcessTianquanActorResolver actorResolver,
            PermissionPolicyRegistry policyRegistry) {
        this(actorResolver, policyRegistry, null, null);
    }

    public TianjiProcessTianquanSessionBridgeFilter(
            TianjiProcessTianquanActorResolver actorResolver,
            PermissionPolicyRegistry policyRegistry,
            TianquanJwtVerifier jwtVerifier) {
        this(actorResolver, policyRegistry, jwtVerifier, null);
    }

    public TianjiProcessTianquanSessionBridgeFilter(
            TianjiProcessTianquanActorResolver actorResolver,
            PermissionPolicyRegistry policyRegistry,
            TianquanJwtVerifier jwtVerifier,
            ObjectProvider<TianquanDataScopeProvider> dataScopeProviders) {
        this(actorResolver, policyRegistry, jwtVerifier, dataScopeProviders, true);
    }

    public TianjiProcessTianquanSessionBridgeFilter(
            TianjiProcessTianquanActorResolver actorResolver,
            PermissionPolicyRegistry policyRegistry,
            TianquanJwtVerifier jwtVerifier,
            ObjectProvider<TianquanDataScopeProvider> dataScopeProviders,
            boolean failClosed) {
        this.actorResolver = actorResolver;
        this.registryMetadata = RegistryMetadata.extract(policyRegistry);
        this.jwtVerifier = jwtVerifier;
        this.dataScopeProviders = dataScopeProviders;
        this.failClosed = failClosed;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null || !path.startsWith("/api/")) {
            return true;
        }
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authHeader == null || !authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return true;
        }
        String token = authHeader.substring(7).trim();
        if (token.isEmpty()) {
            return true;
        }
        if (token.startsWith("tq_") && token.indexOf('.') < 0) {
            return false;
        }
        return jwtVerifier == null || !jwtVerifier.isTianquanJwt(token);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String rawBearer = request.getHeader(HttpHeaders.AUTHORIZATION).substring(7).trim();
        VerifiedActor resolved;
        try {
            if (jwtVerifier != null && jwtVerifier.isTianquanJwt(rawBearer)) {
                resolved = verifyTianquanJwtLocally(rawBearer, request);
            } else {
                resolved = new VerifiedActor(actorResolver.requireActor(request), false, null);
            }
        } catch (TianjiProcessTianquanSessionException ex) {
            writeError(response, ex.getStatus().value(), ex.getMessage());
            return;
        }
        TianjiProcessTianquanActor actor = resolved.actor();

        if (!actor.hasApp("tianji")) {
            writeError(response, 403, "当前租户未开通天机流程编排应用权限");
            return;
        }

        TianquanMeDataScopeVO meDataScope;
        try {
            meDataScope = resolveMeDataScope(resolved, rawBearer);
        } catch (TianjiProcessTianquanSessionException ex) {
            writeError(response, ex.getStatus().value(), ex.getMessage());
            return;
        }
        if (meDataScope != null && !meDataScope.hasApp("tianji")) {
            writeError(response, 403, "当前租户未开通天机流程编排应用权限");
            return;
        }

        String tenantId = Long.toString(actor.tenantId());
        String subject = actor.username() != null && !actor.username().isBlank()
                ? actor.username().trim()
                : (actor.userId() != null ? "user-" + actor.userId() : "tianquan-user");
        String rbac3UserId = actor.userId() != null ? Long.toString(actor.userId()) : subject;
        String roleCode = actor.superAdmin() ? "SYSTEM_SUPER_ADMIN" : "TENANT_TIANJI_USER";
        String roleId = actor.superAdmin() ? "1" : "2";
        Instant now = Instant.now();
        Instant expiresAt = now.plusSeconds(3600);
        String issuer = "https://tianquan.stellar.internal/tenants/" + tenantId;

        String tokenId = TOKEN_ID_PREFIX + tenantId + "-" + UUID.randomUUID();
        IdentityPrincipal identity = new IdentityPrincipal(
                subject,
                tenantId,
                tokenId,
                PROCESS_SCOPES,
                now,
                expiresAt,
                AuthenticationContext.password()
        );

        CatalogScope catalogScope = registryMetadata.resolveScope(tenantId);
        EffectivePermissionSnapshot permissionSnapshot = new EffectivePermissionSnapshot(
                issuer,
                subject,
                catalogScope,
                "1",
                "1",
                "1",
                new EffectivePermissionSnapshot.ActiveRoleContext("tianji", List.of(roleId), List.of(roleId)),
                List.copyOf(PROCESS_PERMISSIONS),
                expiresAt
        );
        DataScopeDecision dataReadScope = meDataScope != null
                ? translateCompiledScope(
                        tenantId,
                        rbac3UserId,
                        TianjiProcessPermissions.DATA_READ,
                        meDataScope.resolveMenuScope("tianji.page.processInstances", "tianji.page.defs"),
                        now)
                : new DataScopeDecision(
                        Decision.ALLOW,
                        "TIANQUAN_SESSION_BRIDGE",
                        tenantId,
                        rbac3UserId,
                        TianjiProcessPermissions.DATA_READ,
                        "ALL",
                        true,
                        Set.of(),
                        true,
                        Set.of(),
                        true,
                        Set.of(),
                        true,
                        rbac3UserId,
                        "1",
                        1L,
                        1L,
                        1L,
                        List.of(),
                        now
                );
        SystemAuthorizationSnapshot snapshot = new SystemAuthorizationSnapshot(
                tenantId,
                subject,
                rbac3UserId,
                "tianji",
                1L,
                1L,
                List.of(roleId),
                List.of(new ActiveRoleDescriptor(roleId, roleCode, "tianji")),
                null,
                PROCESS_PERMISSIONS,
                registryMetadata.resourceCodes(),
                Map.of(TianjiProcessPermissions.DATA_READ, dataReadScope),
                Map.of(),
                "tianquan-session-bridge",
                now,
                expiresAt,
                permissionSnapshot,
                registryMetadata.policyBinding()
        );
        Rbac3UserDetails userDetails = new Rbac3UserDetails(identity, snapshot);
        LinkedHashSet<GrantedAuthority> authorities = new LinkedHashSet<>(userDetails.getAuthorities());
        for (String authority : BRIDGE_AUTHORITIES) {
            authorities.add(new SimpleGrantedAuthority(authority));
        }
        Rbac3AuthenticationToken auth = new Rbac3AuthenticationToken(userDetails, authorities);
        SecurityContextHolder.getContext().setAuthentication(auth);

        HttpServletRequest sanitized = new AuthorizationStrippedRequestWrapper(request);
        VerifiedUserTokenCarrier.set(sanitized, rawBearer);
        ACTIVE_BRIDGED_SNAPSHOTS.put(tokenId, snapshot);
        try {
            if (meDataScope != null) {
                try (var ignored = TianquanDataScopeContext.openActor(meDataScope)) {
                    filterChain.doFilter(sanitized, response);
                }
            } else {
                filterChain.doFilter(sanitized, response);
            }
        } finally {
            ACTIVE_BRIDGED_SNAPSHOTS.remove(tokenId);
            VerifiedUserTokenCarrier.clear(sanitized);
        }
    }

    private TianquanMeDataScopeVO resolveMeDataScope(VerifiedActor resolved, String rawBearer) {
        TianjiProcessTianquanActor actor = resolved.actor();
        if (resolved.serviceAccount()) {
            return TianquanMeDataScopeVO.serviceAll(actor.tenantId(), actor.tenantCode(), resolved.clientId());
        }
        TianquanDataScopeProvider provider = dataScopeProviders == null ? null : dataScopeProviders.getIfAvailable();
        if (provider == null) {
            return null;
        }
        try {
            var scope = provider.load(rawBearer, "tianji").orElse(null);
            if (scope == null && failClosed) {
                throw TianjiProcessTianquanSessionException.forbidden("无法获取天权数据权限快照");
            }
            return scope;
        } catch (TianjiProcessTianquanSessionException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            if (failClosed) {
                log.warn("Failed to load Tianquan DataScope for Tianji (failClosed=true): {}", ex.getClass().getSimpleName());
                throw TianjiProcessTianquanSessionException.forbidden("无法获取天权数据权限快照");
            }
            log.warn("Failed to load Tianquan DataScope for Tianji (failClosed=false): {}", ex.getClass().getSimpleName());
            return null;
        }
    }

    static DataScopeDecision translateCompiledScope(
            String tenantId,
            String rbac3UserId,
            String permissionCode,
            TianquanCompiledScopeVO compiled,
            Instant decidedAt) {
        if (compiled == null || compiled.deny()) {
            return new DataScopeDecision(
                    Decision.DENY,
                    "TIANQUAN_DATA_SCOPE",
                    tenantId,
                    rbac3UserId,
                    permissionCode,
                    "NONE",
                    false,
                    Set.of(),
                    false,
                    Set.of(),
                    false,
                    Set.of(),
                    false,
                    null,
                    "1",
                    1L,
                    1L,
                    1L,
                    List.of(),
                    decidedAt
            );
        }
        boolean allInTenant = compiled.all();
        Set<String> allowedOrgIds = allInTenant || compiled.selfOnly()
                ? Set.of()
                : compiled.orgIds().stream().map(String::valueOf).collect(Collectors.toUnmodifiableSet());
        Set<String> allowedDeptIds = allInTenant || compiled.selfOnly()
                ? Set.of()
                : compiled.deptIds().stream().map(String::valueOf).collect(Collectors.toUnmodifiableSet());
        String scopeType = compiled.scope() != null && !compiled.scope().isBlank() && !"NONE".equalsIgnoreCase(compiled.scope())
                ? compiled.scope()
                : (allInTenant ? "ALL" : "SELF");
        return new DataScopeDecision(
                Decision.ALLOW,
                "TIANQUAN_DATA_SCOPE",
                tenantId,
                rbac3UserId,
                permissionCode,
                scopeType,
                allInTenant,
                allowedOrgIds,
                allInTenant,
                allowedDeptIds,
                allInTenant,
                Set.of(),
                true,
                rbac3UserId,
                "1",
                1L,
                1L,
                1L,
                List.of(),
                decidedAt
        );
    }

    private VerifiedActor verifyTianquanJwtLocally(String rawToken, HttpServletRequest request) {
        final TianquanVerifiedJwtVO verified;
        try {
            verified = jwtVerifier.verifyAccessToken(rawToken);
        } catch (TianquanJwtVerificationException ex) {
            throw TianjiProcessTianquanSessionException.unauthorized(ex.getMessage());
        }
        if (verified.kind() == TianquanVerifiedJwtVO.TokenKind.USER_ACCESS) {
            String headerTenantId = request.getHeader(TianquanClientCredentialsClient.HEADER_TENANT_ID);
            if (headerTenantId != null && !headerTenantId.isBlank()
                    && !headerTenantId.trim().equals(String.valueOf(verified.tenantId()))) {
                throw TianjiProcessTianquanSessionException.forbidden("请求头租户与当前登录令牌租户不匹配");
            }
            return new VerifiedActor(
                    new TianjiProcessTianquanActor(
                            verified.tenantId(),
                            verified.tenantCode() == null ? "" : verified.tenantCode(),
                            verified.superAdmin(),
                            verified.userId(),
                            verified.username() == null ? "" : verified.username(),
                            Set.of("tianji")
                    ),
                    false,
                    null
            );
        }
        if (verified.kind() == TianquanVerifiedJwtVO.TokenKind.SERVICE_ACCESS) {
            if (!verified.audience().contains("tianji") && !verified.audience().contains("stellar-internal")) {
                throw TianjiProcessTianquanSessionException.forbidden("服务客户端令牌未获授访问天机流程资源 (audience=tianji)");
            }
            long tenantId = resolveHeaderLong(request.getHeader(TianquanClientCredentialsClient.HEADER_TENANT_ID), 1L);
            String tenantCode = request.getHeader(TianquanClientCredentialsClient.HEADER_TENANT_CODE);
            Long actingUserId = resolveOptionalLong(request.getHeader(TianquanClientCredentialsClient.HEADER_ACTING_USER_ID));
            return new VerifiedActor(
                    new TianjiProcessTianquanActor(
                            tenantId,
                            tenantCode == null ? "" : tenantCode.trim(),
                            true,
                            actingUserId,
                            "client:" + verified.clientId(),
                            Set.of("tianji")
                    ),
                    true,
                    verified.clientId()
            );
        }
        throw TianjiProcessTianquanSessionException.unauthorized("不支持的天权令牌类型");
    }

    private record VerifiedActor(TianjiProcessTianquanActor actor, boolean serviceAccount, String clientId) {
    }

    private static long resolveHeaderLong(String headerVal, long fallback) {
        Long parsed = resolveOptionalLong(headerVal);
        return parsed != null && parsed > 0L ? parsed : fallback;
    }

    private static Long resolveOptionalLong(String headerVal) {
        if (headerVal == null || headerVal.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(headerVal.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private void writeError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader("Cache-Control", "no-store");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", status == 403 ? "TIANJI_PERMISSION_DENIED" : "TIANJI_UNAUTHENTICATED");
        body.put("message", message);
        response.getWriter().write(objectMapper.writeValueAsString(body));
    }

    private record RegistryMetadata(
            List<CatalogScope> expectedScopes,
            RuntimePolicyBinding policyBinding,
            Map<String, ?> resourceDefinitions
    ) {
        Set<String> resourceCodes() {
            return Set.copyOf(resourceDefinitions.keySet());
        }

        CatalogScope resolveScope(String tenantId) {
            if (!expectedScopes.isEmpty()) {
                for (CatalogScope scope : expectedScopes) {
                    if (tenantId.equals(scope.tenantId())) {
                        return scope;
                    }
                }
                CatalogScope template = expectedScopes.getFirst();
                return new CatalogScope(
                        template.catalogScopeId(),
                        tenantId,
                        template.businessCode(),
                        template.applicationCode(),
                        template.namespaceCode(),
                        template.environment());
            }
            return new CatalogScope("1", tenantId, "xingyuan", "tianji", "default", "test");
        }

        @SuppressWarnings("unchecked")
        static RegistryMetadata extract(PermissionPolicyRegistry registry) {
            if (registry == null) {
                String fallback = "0".repeat(64);
                return new RegistryMetadata(
                        List.of(),
                        new RuntimePolicyBinding("tianji-process-java", "1", fallback, fallback, fallback),
                        Map.of());
            }
            try {
                PermissionManifest manifest = (PermissionManifest) readField(registry, "manifest");
                ManifestDigests digests = (ManifestDigests) readField(registry, "digests");
                String artifactDigest = (String) readField(registry, "artifactDigest");
                // The Starter populates runtimeResources from registered MVC handlers after singleton initialization.
                // Keep that live catalog for manifest-less mode and snapshot its keys for each request.
                // A compiled manifest, when present, remains the exclusive resource catalog.
                boolean manifestLoaded = registry.isManifestLoaded();
                Map<String, ?> resources = (Map<String, ?>) readField(registry, manifestLoaded ? "resources" : "runtimeResources");
                List<CatalogScope> scopes = (List<CatalogScope>) readField(registry, "expectedScopes");
                String safeArtifactDigest = artifactDigest != null && artifactDigest.matches("[0-9a-f]{64}")
                        ? artifactDigest
                        : "0".repeat(64);
                RuntimePolicyBinding binding = manifest != null && digests != null && artifactDigest != null
                        ? new RuntimePolicyBinding(
                                manifest.producer().id(),
                                "1",
                                safeArtifactDigest,
                                digests.policyDigest(),
                                digests.manifestDigest())
                        : new RuntimePolicyBinding(
                                "tianji-process-java",
                                "1",
                                safeArtifactDigest,
                                safeArtifactDigest,
                                safeArtifactDigest);
                Map<String, ?> definitions = resources == null ? Map.of() : resources;
                List<CatalogScope> safeScopes = scopes == null ? List.of() : List.copyOf(scopes);
                log.info("Initialized Tianji Process Tianquan session bridge metadata: scopes={}, manifestLoaded={}, resources={}",
                        safeScopes.size(), manifestLoaded, definitions.size());
                return new RegistryMetadata(safeScopes, binding, definitions);
            } catch (Exception ex) {
                log.warn("Failed to extract PermissionPolicyRegistry metadata for Tianji Process Tianquan session bridge: {}", ex.getMessage());
                String fallback = "0".repeat(64);
                return new RegistryMetadata(
                        List.of(),
                        new RuntimePolicyBinding("tianji-process-java", "1", fallback, fallback, fallback),
                        Map.of());
            }
        }

        private static Object readField(Object target, String name) throws Exception {
            Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        }
    }

    private static final class AuthorizationStrippedRequestWrapper extends HttpServletRequestWrapper {
        AuthorizationStrippedRequestWrapper(HttpServletRequest request) {
            super(request);
        }

        @Override
        public String getHeader(String name) {
            if (HttpHeaders.AUTHORIZATION.equalsIgnoreCase(name)) {
                return null;
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            if (HttpHeaders.AUTHORIZATION.equalsIgnoreCase(name)) {
                return Collections.emptyEnumeration();
            }
            return super.getHeaders(name);
        }
    }
}
