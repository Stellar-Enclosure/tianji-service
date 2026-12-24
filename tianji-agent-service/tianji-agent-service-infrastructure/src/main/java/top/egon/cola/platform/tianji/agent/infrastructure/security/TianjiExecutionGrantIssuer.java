package top.egon.cola.platform.tianji.agent.infrastructure.security;



import top.egon.cola.platform.tianji.agent.application.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.application.port.AgentExecutionGrantUseCase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.Map;
import java.util.Objects;
import top.egon.cola.platform.tianji.agent.domain.AgentExecutionGrant;
import top.egon.cola.platform.tianji.agent.common.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.domain.AgentRunAuthorization;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentExecutionGrantStore;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.AgentLedgerService;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;
import top.egon.cola.platform.tianji.contract.agent.AgentRunDTO;
import top.egon.cola.platform.tianji.contract.agent.AgentRunStatusEnum;
import top.egon.cola.platform.tianji.contract.agent.GetAgentRunQuery;
import top.egon.cola.platform.tianquan.shoubing.contract.execution.ExecutionGrantContract;
import top.egon.cola.platform.tianquan.shoubing.starter.autoconfigure.IdpStarterProperties;
import top.egon.cola.platform.tianquan.shoubing.starter.client.IdpServiceOAuth2Client;
import top.egon.cola.platform.tianquan.shoubing.starter.execution.HttpExecutionGrantClient;
import top.egon.cola.platform.tianquan.shoubing.starter.security.TrustedIssuerRegistry;
import top.egon.cola.platform.tianquan.shoubing.starter.security.VerifiedUserTokenCarrier;
import top.egon.cola.platform.tianquan.shoubing.starter.state.IdentityAuthorityProperties;

/** Issues one owner-sealed intent outside the ledger transaction; a later attempt fences an older reply. */
public final class TianjiExecutionGrantIssuer implements AgentExecutionGrantUseCase {
    private final AgentLedgerService ledger;
    private final AgentExecutionGrantStore store;
    private final URI resource;
    private final TrustedIssuerRegistry issuers;
    private final Map<URI, HttpExecutionGrantClient> clients;
    private final TianjiMemoryGrantIssuer memory;
    private final TianjiMemoryPreferenceGrantIssuer preferences;
    private final TianjiToolGrantIssuer tools;

    public boolean usesMemoryIssuer(TianjiMemoryGrantIssuer candidate) { return memory == candidate; }
    public boolean usesPreferenceIssuer(TianjiMemoryPreferenceGrantIssuer candidate) { return preferences == candidate; }

    public TianjiExecutionGrantIssuer(AgentLedgerService ledger, AgentExecutionGrantStore store,
            IdpStarterProperties starter, IdentityAuthorityProperties authority, TrustedIssuerRegistry issuers,
            IdpServiceOAuth2Client oauth, ObjectMapper mapper) {
        this(ledger, store, starter, authority, issuers, oauth, mapper, null);
    }

    public TianjiExecutionGrantIssuer(AgentLedgerService ledger, AgentExecutionGrantStore store,
            IdpStarterProperties starter, IdentityAuthorityProperties authority, TrustedIssuerRegistry issuers,
            IdpServiceOAuth2Client oauth, ObjectMapper mapper, TianjiMemoryGrantIssuer memory) {
        this(ledger, store, starter, authority, issuers, oauth, mapper, memory, null);
    }

    public TianjiExecutionGrantIssuer(AgentLedgerService ledger, AgentExecutionGrantStore store,
            IdpStarterProperties starter, IdentityAuthorityProperties authority, TrustedIssuerRegistry issuers,
            IdpServiceOAuth2Client oauth, ObjectMapper mapper, TianjiMemoryGrantIssuer memory, TianjiMemoryPreferenceGrantIssuer preferences) {
        this(ledger, store, TianjiExecutionAuthorityBindings.resource(starter.getResourceUri()), issuers,
                clients(starter, authority, issuers, oauth, mapper), memory, preferences);
    }

    public TianjiExecutionGrantIssuer(AgentLedgerService ledger, AgentExecutionGrantStore store, URI resource,
            TrustedIssuerRegistry issuers, Map<URI, HttpExecutionGrantClient> clients) {
        this(ledger, store, resource, issuers, clients, null);
    }

    public TianjiExecutionGrantIssuer(AgentLedgerService ledger, AgentExecutionGrantStore store, URI resource,
            TrustedIssuerRegistry issuers, Map<URI, HttpExecutionGrantClient> clients, TianjiMemoryGrantIssuer memory) {
        this(ledger, store, resource, issuers, clients, memory, null);
    }

    public TianjiExecutionGrantIssuer(AgentLedgerService ledger, AgentExecutionGrantStore store, URI resource,
            TrustedIssuerRegistry issuers, Map<URI, HttpExecutionGrantClient> clients, TianjiMemoryGrantIssuer memory, TianjiMemoryPreferenceGrantIssuer preferences) {
        this(ledger, store, resource, issuers, clients, memory, preferences, null);
    }

    public boolean usesToolIssuer(TianjiToolGrantIssuer candidate) { return tools == candidate; }

    public TianjiExecutionGrantIssuer(AgentLedgerService ledger, AgentExecutionGrantStore store,
            IdpStarterProperties starter, IdentityAuthorityProperties authority, TrustedIssuerRegistry issuers,
            IdpServiceOAuth2Client oauth, ObjectMapper mapper, TianjiMemoryGrantIssuer memory, TianjiMemoryPreferenceGrantIssuer preferences,
            TianjiToolGrantIssuer tools) {
        this(ledger, store, TianjiExecutionAuthorityBindings.resource(starter.getResourceUri()), issuers,
                clients(starter, authority, issuers, oauth, mapper), memory, preferences, tools);
    }

    public TianjiExecutionGrantIssuer(AgentLedgerService ledger, AgentExecutionGrantStore store, URI resource,
            TrustedIssuerRegistry issuers, Map<URI, HttpExecutionGrantClient> clients, TianjiMemoryGrantIssuer memory,
            TianjiMemoryPreferenceGrantIssuer preferences, TianjiToolGrantIssuer tools) {
        this.ledger = Objects.requireNonNull(ledger, "ledger"); this.store = Objects.requireNonNull(store, "store");
        this.resource = TianjiExecutionAuthorityBindings.resource(resource); this.issuers = Objects.requireNonNull(issuers, "issuers");
        this.clients = Map.copyOf(clients);
        if (memory != null && (!memory.usesLedger(ledger) || !memory.usesIssuerRegistry(issuers) || !memory.usesResource(resource))) throw new IllegalArgumentException("Memory issue authority does not match the run issuer");
        this.memory = memory;
        if (preferences != null && (!preferences.usesLedger(ledger) || !preferences.usesIssuerRegistry(issuers) || !preferences.usesResource(resource))) throw new IllegalArgumentException("Memory preference issue authority does not match the run issuer");
        this.preferences = preferences;
        if (this.clients.isEmpty()) throw new IllegalStateException("TIANJI_EXECUTION_GRANT_BINDINGS_REQUIRED");
        if (tools != null && (!tools.usesLedger(ledger) || !tools.usesIssuerRegistry(issuers) || !tools.usesResource(resource))) throw new IllegalArgumentException("Tool issue authority does not match the run issuer");
        this.tools = tools;
    }

    /** A failed or uncertain issue leaves the run queued; a repeated start with the same key can retry. */
    public AgentRunDTO ensure(TianjiAgentAccess.Authorized authorized, AgentRunDTO run) {
        try {
            var current = ensureInternal(authorized, run);
            if (memory != null) current = memory.ensure(authorized, current);
            if (preferences != null) current = preferences.ensure(authorized, current);
            return tools == null ? current : tools.ensure(authorized, current);
        }
        catch (AgentLedgerException failure) { throw failure; }
        catch (RuntimeException failure) { throw unavailable(); }
    }

    private AgentRunDTO ensureInternal(TianjiAgentAccess.Authorized authorized, AgentRunDTO run) {
        Objects.requireNonNull(authorized, "authorized"); Objects.requireNonNull(run, "run");
        var actor = authorized.actor();
        if (actor.subjectType() != TrustedAgentActor.SubjectType.USER || run.status() != AgentRunStatusEnum.QUEUED) return run;
        URI issuer = authorized.issuer();
        if (issuer == null || !actor.equals(TrustedAgentActor.verified(actor.tenantId(), actor.subjectType(), actor.subjectId(), issuer.toASCIIString()))) {
            throw unavailable();
        }
        var trusted = issuers.findByIssuer(issuer.toASCIIString()).orElseThrow(TianjiExecutionGrantIssuer::unavailable);
        if (trusted.realmType() != TrustedIssuerRegistry.RealmType.TENANT
                || !Long.toString(actor.tenantId()).equals(trusted.tenantId())) throw unavailable();
        var client = clients.get(issuer);
        if (client == null) throw unavailable();
        var query = new GetAgentRunQuery(run.runId());
        var authorization = ledger.executionMaterial(actor, query).authorization();
        if (store.current(authorization, resource).isPresent()) return ledger.get(actor, query);
        var reserved = store.reserve(actor, run.runId(), resource);
        if (reserved.isEmpty()) return ledger.get(actor, query);
        var reservation = reserved.get();
        String userToken = VerifiedUserTokenCarrier.currentOrNull();
        if (userToken == null) throw unavailable();
        ExecutionGrantContract.Issued issued;
        try {
            issued = client.issue(new ExecutionGrantContract.IssueRequest(userToken, AgentRunAuthorization.PURPOSE,
                    run.runId(), reservation.bindingSha256(), reservation.authorization().sessionRequired(),
                    reservation.authorization().deadlineAt()));
        } catch (HttpExecutionGrantClient.ExecutionGrantDeniedException denied) {
            throw new AgentLedgerException(AgentErrorCodeEnum.TIANJI_PERMISSION_DENIED, "Execution authorization was denied");
        } catch (RuntimeException failed) { throw unavailable(); }
        if (!issuers.findByIssuer(issuer.toASCIIString()).filter(trusted::equals).isPresent()) throw unavailable();
        var ticket = new AgentExecutionGrant.Ticket(issued.ticket().grantId(), issued.ticket().ciphertext(), issued.expiresAt());
        if (store.complete(reservation, ticket) || store.current(reservation.authorization(), resource).isPresent()) {
            return ledger.get(actor, query);
        }
        var latest = ledger.get(actor, query);
        if (latest.status() != AgentRunStatusEnum.QUEUED) return latest;
        throw unavailable();
    }

    private static Map<URI, HttpExecutionGrantClient> clients(IdpStarterProperties starter, IdentityAuthorityProperties authority,
            TrustedIssuerRegistry issuers, IdpServiceOAuth2Client oauth, ObjectMapper mapper) {
        var result = new java.util.LinkedHashMap<URI, HttpExecutionGrantClient>();
        TianjiExecutionAuthorityBindings.source(starter, authority, issuers).forEach((issuer, context) -> result.put(issuer,
                new HttpExecutionGrantClient(authority.getBaseUri(), issuer, context, oauth, mapper, authority.getTimeout())));
        return Map.copyOf(result);
    }

    private static AgentLedgerException unavailable() {
        return new AgentLedgerException(AgentErrorCodeEnum.TIANJI_DEPENDENCY_UNAVAILABLE, "Execution authorization is unavailable");
    }
}
