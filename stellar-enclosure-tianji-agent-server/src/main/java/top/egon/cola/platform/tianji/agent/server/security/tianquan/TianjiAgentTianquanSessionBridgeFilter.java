package top.egon.cola.platform.tianji.agent.server.security.tianquan;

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
import top.egon.cola.platform.tianji.agent.server.security.TianjiAgentPermissions;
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
 * Bridges verified Tianquan opaque session tokens (e.g. {@code tq_...}) into Tianji Agent API's
 * {@link Rbac3AuthenticationToken} security context while leaving legacy OAuth2 JWT requests untouched.
 */
@Slf4j
public class TianjiAgentTianquanSessionBridgeFilter extends OncePerRequestFilter {

    public static final String TOKEN_ID_PREFIX = "tq-session-";
    private static final ConcurrentHashMap<String, SystemAuthorizationSnapshot> ACTIVE_BRIDGED_SNAPSHOTS =
            new ConcurrentHashMap<>();

    public static SystemAuthorizationSnapshot getBridgedSnapshot(String tokenId) {
        return tokenId == null ? null : ACTIVE_BRIDGED_SNAPSHOTS.get(tokenId);
    }

    private static final Set<String> AGENT_PERMISSIONS = Set.of(
            TianjiAgentPermissions.READ,
            TianjiAgentPermissions.START,
            TianjiAgentPermissions.CANCEL,
            TianjiAgentPermissions.CHECKPOINT_RESUME,
            TianjiAgentPermissions.SESSION_DELETE,
            TianjiAgentPermissions.MEMORY_READ,
            TianjiAgentPermissions.MEMORY_WRITE,
            TianjiAgentPermissions.MEMORY_FORGET
    );

    private static final Set<String> AGENT_SCOPES = Set.of(
            "tianji:entry",
            TianjiAgentPermissions.READ_SCOPE,
            TianjiAgentPermissions.START_SCOPE,
            TianjiAgentPermissions.CANCEL_SCOPE,
            TianjiAgentPermissions.CHECKPOINT_RESUME_SCOPE,
            TianjiAgentPermissions.SESSION_DELETE_SCOPE,
            TianjiAgentPermissions.MEMORY_READ_SCOPE,
            TianjiAgentPermissions.MEMORY_WRITE_SCOPE,
            TianjiAgentPermissions.MEMORY_FORGET_SCOPE
    );

    private static final List<String> BRIDGE_AUTHORITIES = buildBridgeAuthorities();

    private static List<String> buildBridgeAuthorities() {
        LinkedHashSet<String> authorities = new LinkedHashSet<>();
        for (String scope : AGENT_SCOPES) {
            authorities.add("SCOPE_" + scope);
        }
        for (String perm : AGENT_PERMISSIONS) {
            authorities.add("CAP_" + perm);
            authorities.add("PERM_" + perm);
        }
        return List.copyOf(authorities);
    }

    private final TianjiAgentTianquanActorResolver actorResolver;
    private final RegistryMetadata registryMetadata;
    private final TianquanJwtVerifier jwtVerifier;
    private final ObjectProvider<TianquanDataScopeProvider> dataScopeProviders;
    private final boolean failClosed;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public TianjiAgentTianquanSessionBridgeFilter(
            TianjiAgentTianquanActorResolver actorResolver,
            PermissionPolicyRegistry policyRegistry) {
        this(actorResolver, policyRegistry, null, null);
    }

    public TianjiAgentTianquanSessionBridgeFilter(
            TianjiAgentTianquanActorResolver actorResolver,
            PermissionPolicyRegistry policyRegistry,
            TianquanJwtVerifier jwtVerifier) {
        this(actorResolver, policyRegistry, jwtVerifier, null);
    }

    public TianjiAgentTianquanSessionBridgeFilter(
            TianjiAgentTianquanActorResolver actorResolver,
            PermissionPolicyRegistry policyRegistry,
            TianquanJwtVerifier jwtVerifier,
            ObjectProvider<TianquanDataScopeProvider> dataScopeProviders) {
        this(actorResolver, policyRegistry, jwtVerifier, dataScopeProviders, true);
    }

    public TianjiAgentTianquanSessionBridgeFilter(
            TianjiAgentTianquanActorResolver actorResolver,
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
        } catch (TianjiAgentTianquanSessionException ex) {
            writeError(response, ex.getStatus().value(), ex.getMessage());
            return;
        }
        TianjiAgentTianquanActor actor = resolved.actor();
        boolean portalSharedPath = isPortalSharedAgentPath(request.getRequestURI());

        if (!actor.hasApp("tianji") && !(portalSharedPath && actor.hasApp("portal"))) {
            writeError(response, 403, "当前租户未开通天机智能编排应用权限");
            return;
        }

        TianquanMeDataScopeVO meDataScope;
        try {
            meDataScope = resolveMeDataScope(resolved, rawBearer, portalSharedPath);
        } catch (TianjiAgentTianquanSessionException ex) {
            writeError(response, ex.getStatus().value(), ex.getMessage());
            return;
        }
        if (meDataScope != null && !meDataScope.hasApp("tianji") && !(portalSharedPath && meDataScope.hasApp("portal"))) {
            writeError(response, 403, "当前租户未开通天机智能编排应用权限");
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
                AGENT_SCOPES,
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
                List.copyOf(AGENT_PERMISSIONS),
                expiresAt
        );
        Map<String, DataScopeDecision> bridgedDataScopes;
        if (meDataScope != null) {
            TianquanCompiledScopeVO compiled = meDataScope.resolveMenuScope("tianji.page.runs", "portal.page.agent");
            bridgedDataScopes = Map.of(
                    TianjiAgentPermissions.MEMORY_READ,
                    translateCompiledScope(tenantId, rbac3UserId, TianjiAgentPermissions.MEMORY_READ, compiled, now),
                    TianjiAgentPermissions.MEMORY_WRITE,
                    translateCompiledScope(tenantId, rbac3UserId, TianjiAgentPermissions.MEMORY_WRITE, compiled, now)
            );
        } else {
            bridgedDataScopes = Map.of();
        }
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
                AGENT_PERMISSIONS,
                registryMetadata.resourceCodes(),
                bridgedDataScopes,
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

    private TianquanMeDataScopeVO resolveMeDataScope(VerifiedActor resolved, String rawBearer, boolean portalSharedPath) {
        TianjiAgentTianquanActor actor = resolved.actor();
        if (resolved.serviceAccount()) {
            return TianquanMeDataScopeVO.serviceAll(actor.tenantId(), actor.tenantCode(), resolved.clientId());
        }
        TianquanDataScopeProvider provider = dataScopeProviders == null ? null : dataScopeProviders.getIfAvailable();
        if (provider == null) {
            return null;
        }
        try {
            var scope = provider.load(rawBearer, portalSharedPath ? "tianji,portal,tianshu" : "tianji").orElse(null);
            if (scope == null && failClosed) {
                throw TianjiAgentTianquanSessionException.forbidden("无法获取天权数据权限快照");
            }
            return scope;
        } catch (TianjiAgentTianquanSessionException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            if (failClosed) {
                log.warn("Failed to load Tianquan DataScope for Tianji (failClosed=true): {}", ex.getClass().getSimpleName());
                throw TianjiAgentTianquanSessionException.forbidden("无法获取天权数据权限快照");
            }
            log.warn("Failed to load Tianquan DataScope for Tianji (failClosed=false): {}", ex.getClass().getSimpleName());
            return null;
        }
    }

    private static boolean isPortalSharedAgentPath(String path) {
        return path != null && (path.startsWith("/api/tianji/v1/agent-runs/chats")
                || path.startsWith("/api/tianji/v1/agent-runs/catalog/")
                || path.startsWith("/api/tianji/v1/agent-runs/extensions")
                || path.startsWith("/api/tianji/v1/memories/center"));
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
            throw TianjiAgentTianquanSessionException.unauthorized(ex.getMessage());
        }
        if (verified.kind() == TianquanVerifiedJwtVO.TokenKind.USER_ACCESS) {
            String headerTenantId = request.getHeader(TianquanClientCredentialsClient.HEADER_TENANT_ID);
            if (headerTenantId != null && !headerTenantId.isBlank()
                    && !headerTenantId.trim().equals(String.valueOf(verified.tenantId()))) {
                throw TianjiAgentTianquanSessionException.forbidden("请求头租户与当前登录令牌租户不匹配");
            }
            return new VerifiedActor(
                    new TianjiAgentTianquanActor(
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
                throw TianjiAgentTianquanSessionException.forbidden("服务客户端令牌未获授访问天机 Agent 资源 (audience=tianji)");
            }
            long tenantId = resolveHeaderLong(request.getHeader(TianquanClientCredentialsClient.HEADER_TENANT_ID), 1L);
            String tenantCode = request.getHeader(TianquanClientCredentialsClient.HEADER_TENANT_CODE);
            Long actingUserId = resolveOptionalLong(request.getHeader(TianquanClientCredentialsClient.HEADER_ACTING_USER_ID));
            return new VerifiedActor(
                    new TianjiAgentTianquanActor(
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
        throw TianjiAgentTianquanSessionException.unauthorized("不支持的天权令牌类型");
    }

    private record VerifiedActor(TianjiAgentTianquanActor actor, boolean serviceAccount, String clientId) {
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
            Set<String> resourceCodes
    ) {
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
                        new RuntimePolicyBinding("tianji-agent-java", "1", fallback, fallback, fallback),
                        Set.of());
            }
            try {
                PermissionManifest manifest = (PermissionManifest) readField(registry, "manifest");
                ManifestDigests digests = (ManifestDigests) readField(registry, "digests");
                String artifactDigest = (String) readField(registry, "artifactDigest");
                Map<String, ?> resources = (Map<String, ?>) readField(registry, "resources");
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
                                "tianji-agent-java",
                                "1",
                                safeArtifactDigest,
                                safeArtifactDigest,
                                safeArtifactDigest);
                Set<String> keys = resources == null ? Set.of() : Set.copyOf(resources.keySet());
                List<CatalogScope> safeScopes = scopes == null ? List.of() : List.copyOf(scopes);
                log.info("Initialized Tianji Agent Tianquan session bridge metadata: scopes={}, resources={}",
                        safeScopes.size(), keys.size());
                return new RegistryMetadata(safeScopes, binding, keys);
            } catch (Exception ex) {
                log.warn("Failed to extract PermissionPolicyRegistry metadata for Tianji Agent Tianquan session bridge: {}", ex.getMessage());
                String fallback = "0".repeat(64);
                return new RegistryMetadata(
                        List.of(),
                        new RuntimePolicyBinding("tianji-agent-java", "1", fallback, fallback, fallback),
                        Set.of());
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
