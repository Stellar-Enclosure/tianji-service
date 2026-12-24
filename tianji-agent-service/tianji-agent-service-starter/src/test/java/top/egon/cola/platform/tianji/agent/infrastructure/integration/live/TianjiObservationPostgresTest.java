package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import top.egon.cola.component.outbox.api.TransactionalOutbox;
import top.egon.cola.component.outbox.autoconfigure.OutboxInfrastructure;
import top.egon.cola.component.outbox.autoconfigure.OutboxJdbcAutoConfiguration;
import top.egon.cola.component.outbox.autoconfigure.OutboxStateMachineAutoConfiguration;
import top.egon.cola.component.outbox.autoconfigure.TransactionalOutboxAutoConfiguration;
import top.egon.cola.component.outbox.autoconfigure.TransactionalOutboxProperties;
import top.egon.cola.component.outbox.delivery.DeliveryContext;
import top.egon.cola.component.outbox.delivery.DeliveryResult;
import top.egon.cola.component.outbox.store.OutboxRecord;
import top.egon.cola.component.outbox.store.OutboxStore;
import top.egon.cola.component.outbox.transaction.OutboxAfterCommitBuffer;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.TianjiSqlMigrationRunner;
import top.egon.cola.platform.tianquan.auth.starter.TianquanClientCredentialsClient;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanCompiledScopeVO;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeAccessDeniedException;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanMeDataScopeVO;

import javax.sql.DataSource;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Real PostgreSQL session/CAS and transactional Outbox verification. Requires a
 * fresh dedicated loopback database with vector installed and a restricted runtime role.
 * The object store uses the real INLINE implementation, and the receiver is loopback only.
 */
@Timeout(120)
public class TianjiObservationPostgresTest {

    private static final String URL_PROPERTY = "tianji.agent.observation.postgres.test.url";
    private static final String ROLE_PROPERTY = "tianji.agent.observation.postgres.test.runtime-user";
    private static final String ENDPOINT_PATH = "/api/v1/tianxuan/agent-observations/events";
    private static final String CHAT_ID = "observation-fixture-chat";
    private static final long TENANT_ID = 73;
    private static final TrustedAgentActor OWNER = TrustedAgentActor.verified(
            TENANT_ID, TrustedAgentActor.SubjectType.USER, "701", "https://identity.example.test/73");
    private static final TianquanMeDataScopeVO OWNER_SCOPE = new TianquanMeDataScopeVO(
            TENANT_ID, "fixture", false, false, 701L, 702L, "fixture-user", "Fixture User",
            71L, 72L, List.of(), List.of(), List.of(), Set.of(), Set.of(), Set.of(), Set.of(), Map.of(), Map.of());

    @Test
    @EnabledIfSystemProperty(named = URL_PROPERTY, matches = ".+")
    public void workspaceCasAndOutboxDeliveryAreDurableThroughRealPostgres() throws Exception {
        var source = provision();
        var jdbc = new JdbcTemplate(source);
        var json = new ObjectMapper().findAndRegisterModules();
        var properties = new TianjiIntegratedRuntimeProperties();
        properties.setStorageMode("INLINE");
        var storage = new TianjiAgentObjectStorageService(jdbc, properties,
                mock(YaoguangKnowledgeHttpClient.class), mock(YuhengCapabilitiesHttpClient.class), json);

        try {
            verifyWorkspace(jdbc, json, storage);
            verifyObservationDelivery(source, jdbc, json);
        } finally {
            storage.destroy();
        }
    }

    private static void verifyWorkspace(JdbcTemplate jdbc, ObjectMapper json,
                                        TianjiAgentObjectStorageService storage) throws Exception {
        var repository = new TianjiSiAgentChatRepository(jdbc, json);
        var workspace = storage.workspaces();
        try (var scope = allowedScope()) {
            repository.insert(OWNER, CHAT_ID,
                    new TianjiSiAgentChatRepository.ChatStateRecordVO("Fixture", "fixture-agent", List.of(), List.of()),
                    Instant.now());
            assertThat(workspace.open(OWNER, CHAT_ID).revision()).isZero();
            assertThat(workspace.commit(OWNER, CHAT_ID, 0, files("first"), () -> false)).isEqualTo(1);
            assertThat(workspace.createCheckpoint(OWNER, CHAT_ID, "before-edit", 1, () -> false)).isEqualTo(2);
            assertThat(workspace.commit(OWNER, CHAT_ID, 2, files("second"), () -> false)).isEqualTo(3);
            assertThat(workspace.diff(OWNER, CHAT_ID, "before-edit").before().get("report.txt"))
                    .isEqualTo(bytes("first"));
            assertWorkspaceRevision(jdbc, 3);
        }

        // Different subject, issuer and tenant cannot open the owner's workspace.
        for (var other : List.of(
                TrustedAgentActor.verified(TENANT_ID, TrustedAgentActor.SubjectType.USER, "703", "https://identity.example.test/73"),
                TrustedAgentActor.verified(TENANT_ID, TrustedAgentActor.SubjectType.USER, "701", "https://other.example.test/73"),
                TrustedAgentActor.verified(74, TrustedAgentActor.SubjectType.USER, "701", "https://identity.example.test/74"))) {
            assertThatThrownBy(() -> workspace.open(other, CHAT_ID))
                    .isInstanceOf(TianjiWorkspaceService.WorkspaceException.class)
                    .satisfies(failure -> assertThat(((TianjiWorkspaceService.WorkspaceException) failure).code())
                            .isEqualTo("WORKSPACE_UNAVAILABLE"));
        }
        try (var deniedRead = TianquanDataScopeContext.openScope(OWNER_SCOPE,
                TianquanCompiledScopeVO.denyScope(), TianquanCompiledScopeVO.denyScope(), "fixture", "read")) {
            assertThatThrownBy(() -> workspace.open(OWNER, CHAT_ID))
                    .isInstanceOf(TianjiWorkspaceService.WorkspaceException.class);
        }
        var deniedStorage = spy(storage);
        var deniedWorkspace = new TianjiWorkspaceService(jdbc, deniedStorage, json);
        try (var deniedWrite = TianquanDataScopeContext.openScope(OWNER_SCOPE,
                TianquanCompiledScopeVO.allScope(), TianquanCompiledScopeVO.denyScope(), "fixture", "write")) {
            assertThatThrownBy(() -> deniedWorkspace.commit(OWNER, CHAT_ID, 3, files("denied"), () -> false))
                    .isInstanceOf(TianquanDataScopeAccessDeniedException.class);
            verify(deniedStorage, never()).storeWorkspaceSnapshot(eq(OWNER), eq(CHAT_ID), any(byte[].class));
            assertThat(workspace.open(OWNER, CHAT_ID).files().get("report.txt")).isEqualTo(bytes("second"));
        }
        assertWorkspaceRevision(jdbc, 3);

        // Two contenders both finish writing their immutable snapshot before racing the actual SQL CAS.
        var barrier = new CyclicBarrier(2);
        var contenderSnapshots = new CopyOnWriteArrayList<TianjiWorkspaceService.SnapshotRefVO>();
        var storageSpy = spy(storage);
        doAnswer(invocation -> {
            var reference = (TianjiWorkspaceService.SnapshotRefVO) invocation.callRealMethod();
            contenderSnapshots.add(reference);
            barrier.await(10, TimeUnit.SECONDS);
            return reference;
        }).when(storageSpy).storeWorkspaceSnapshot(eq(OWNER), eq(CHAT_ID), any(byte[].class));
        var contenderA = new TianjiWorkspaceService(jdbc, storageSpy, json);
        var contenderB = new TianjiWorkspaceService(jdbc, storageSpy, json);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> commitOutcome(contenderA, "candidate-a"));
            var second = executor.submit(() -> commitOutcome(contenderB, "candidate-b"));
            assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("4", "WORKSPACE_CONFLICT");
        }
        assertWorkspaceRevision(jdbc, 4);
        String winningSnapshot = jdbc.queryForObject("""
                SELECT session_state->'current'->>'snapshotId' FROM tianji_agent.agent_session
                WHERE app_name=? AND session_id=? AND tenant_id=?
                """, String.class, TianjiWorkspaceService.APP_NAME, CHAT_ID, TENANT_ID);
        assertThat(contenderSnapshots).hasSize(2);
        assertThat(contenderSnapshots.stream().map(TianjiWorkspaceService.SnapshotRefVO::snapshotId))
                .contains(winningSnapshot);
        var losingSnapshot = contenderSnapshots.stream().filter(ref -> !ref.snapshotId().equals(winningSnapshot))
                .findFirst().orElseThrow();
        verify(storageSpy).deleteWorkspaceSnapshot(OWNER, CHAT_ID, losingSnapshot);

        // Reconstruct the metadata service to prove recovery from PostgreSQL, retaining the fixture blob store.
        var recovered = new TianjiWorkspaceService(new JdbcTemplate(jdbc.getDataSource()), storage, json);
        try (var scope = allowedScope()) {
            var loaded = recovered.open(OWNER, CHAT_ID);
            assertThat(loaded.revision()).isEqualTo(4);
            assertThat(new String(loaded.files().get("report.txt"), StandardCharsets.UTF_8))
                    .isIn("candidate-a", "candidate-b");
            assertThatThrownBy(() -> recovered.commit(OWNER, CHAT_ID, 3, files("stale"), () -> false))
                    .isInstanceOf(TianjiWorkspaceService.WorkspaceException.class)
                    .satisfies(failure -> assertThat(((TianjiWorkspaceService.WorkspaceException) failure).code())
                            .isEqualTo("WORKSPACE_CONFLICT"));
            assertThat(recovered.restoreCheckpoint(OWNER, CHAT_ID, "before-edit", 4, () -> false)).isEqualTo(5);
            assertThat(recovered.inspect(OWNER, CHAT_ID, "report.txt").preview().text()).isEqualTo("first");
            assertWorkspaceRevision(jdbc, 5);
            assertThat(repository.delete(OWNER, CHAT_ID)).isTrue();
            recovered.delete(OWNER, CHAT_ID);
            assertThat(workspaceRowCount(jdbc)).isZero();
            assertThatThrownBy(() -> recovered.open(OWNER, CHAT_ID))
                    .isInstanceOf(TianjiWorkspaceService.WorkspaceException.class);
        }
    }

    private static String commitOutcome(TianjiWorkspaceService workspace, String value) {
        try (var scope = allowedScope()) {
            try {
                return Long.toString(workspace.commit(OWNER, CHAT_ID, 3, files(value), () -> false));
            } catch (TianjiWorkspaceService.WorkspaceException failure) {
                return failure.code();
            }
        }
    }

    private static TianquanDataScopeContext.ScopeToken allowedScope() {
        return TianquanDataScopeContext.openScope(OWNER_SCOPE, TianquanCompiledScopeVO.allScope(),
                TianquanCompiledScopeVO.allScope(), "fixture", "write");
    }

    private static Map<String, byte[]> files(String value) {
        return Map.of("report.txt", bytes(value));
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void assertWorkspaceRevision(JdbcTemplate jdbc, long expected) {
        assertThat(workspaceRowCount(jdbc)).isEqualTo(1);
        var row = jdbc.queryForMap("""
                SELECT revision, jsonb_typeof(session_state) AS json_type, org_id, dept_id, create_user_id
                FROM tianji_agent.agent_session WHERE app_name=? AND session_id=? AND tenant_id=?
                """, TianjiWorkspaceService.APP_NAME, CHAT_ID, TENANT_ID);
        assertThat(row.get("revision")).isEqualTo(expected);
        assertThat(row.get("json_type")).isEqualTo("object");
        assertThat(row.get("org_id")).isEqualTo(71L);
        assertThat(row.get("dept_id")).isEqualTo(72L);
        assertThat(row.get("create_user_id")).isEqualTo(OWNER_SCOPE.username());
    }

    private static int workspaceRowCount(JdbcTemplate jdbc) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM tianji_agent.agent_session WHERE app_name=? AND session_id=?
                """, Integer.class, TianjiWorkspaceService.APP_NAME, CHAT_ID);
    }

    private static void verifyObservationDelivery(DataSource source, JdbcTemplate jdbc, ObjectMapper json)
            throws Exception {
        var requests = new CopyOnWriteArrayList<ReceivedVO>();
        var calls = new AtomicInteger();
        var receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext(ENDPOINT_PATH, exchange -> {
            try {
                requests.add(new ReceivedVO(exchange.getRequestMethod(),
                        exchange.getRequestHeaders().getFirst("Idempotency-Key"),
                        exchange.getRequestHeaders().getFirst("Content-Type"), exchange.getRequestBody().readAllBytes()));
                exchange.sendResponseHeaders(calls.incrementAndGet() == 1 ? 503 : 204, -1);
            } finally {
                exchange.close();
            }
        });
        receiver.start();

        var identity = mock(TianquanClientCredentialsClient.class);
        when(identity.buildOutboundHeaders(eq("tianxuan"), eq(List.of("tianxuan:agent:ingest")),
                eq(TENANT_ID), eq(null), eq(null))).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return Map.of();
        });
        var manager = new DataSourceTransactionManager(source);
        var transactions = new TransactionTemplate(manager);
        try {
            // The service and delivery handler must be absent when observations are disabled.
            new ApplicationContextRunner().withUserConfiguration(ObservationProperties.class, TianjiObservationConfiguration.class)
                    .withPropertyValues("stellar.tianji.agent.integrated-runtime.enabled=true",
                            "stellar.tianji.agent.integrated-runtime.observations-enabled=false")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        assertThat(context).doesNotHaveBean(TianjiObservationService.class)
                                .doesNotHaveBean(TianjiObservationDeliveryHandler.class);
                    });
            var endpoint = "http://127.0.0.1:" + receiver.getAddress().getPort() + ENDPOINT_PATH;
            observationContext(source, manager, identity, endpoint).run(context -> assertDoesNotThrow(() -> {
                assertThat(context).hasNotFailed().hasSingleBean(TianjiObservationService.class)
                        .hasSingleBean(TianjiObservationDeliveryHandler.class).hasSingleBean(TransactionalOutbox.class)
                        .hasSingleBean(OutboxInfrastructure.class);
                var observation = context.getBean(TianjiObservationService.class);
                var handler = context.getBean(TianjiObservationDeliveryHandler.class);
                var store = context.getBean(OutboxStore.class);
                var configuration = context.getBean(TransactionalOutboxProperties.class);
                assertThat(configuration.getStorage().isValidateSchema()).isTrue();
                assertThat(configuration.getDispatch().getMode()).isEqualTo(TransactionalOutboxProperties.DispatchMode.LEGACY);
                store.validateSchema();
                assertThat(context.getBean(TianjiIntegratedRuntimeProperties.class).getObservationEndpoint().toString())
                        .isEqualTo(endpoint);

                assertThatThrownBy(() -> transactions.executeWithoutResult(status -> {
                    observation.begin(OWNER, "CHAT", "fixture-agent", CHAT_ID, "rollback-only", null);
                    assertThat(outboxCount(jdbc)).isEqualTo(1);
                    throw new IllegalStateException("controlled local rollback");
                })).isInstanceOf(IllegalStateException.class).hasMessage("controlled local rollback");
                assertThat(outboxCount(jdbc)).isZero();

                var run = observation.begin(OWNER, "CHAT", "fixture-agent", CHAT_ID,
                        "sum numbers password=synthetic-fixture-marker", null);
                assertThat(outboxCount(jdbc)).isEqualTo(1);
                var claimed = store.claimDue(1, "fixture-worker", Duration.ofSeconds(20)).getFirst();
                JsonNode event = json.readTree(claimed.payload());
                assertThat(event.isObject()).isTrue();
                assertThat(event.path("eventId").asText()).isEqualTo(claimed.messageId());
                assertThat(event.path("runId").asText()).isEqualTo(run.id().toString());
                assertThat(event.path("phase").asText()).isEqualTo("START");
                assertThat(event.path("content").path("userInput").asText()).contains("sum numbers")
                        .doesNotContain("synthetic-fixture-marker");
                assertThat(claimed.headers()).containsEntry("tenantId", Long.toString(TENANT_ID));
                assertThat(claimed.schemaVersion()).isEqualTo("1");
                assertThat(claimed.maxAttempts()).isEqualTo(30);

                var unavailable = handler.deliver(delivery(claimed));
                assertThat(unavailable.kind()).isEqualTo(DeliveryResult.Kind.RETRYABLE_FAILURE);
                assertThat(store.markRetry(claimed.id(), "fixture-worker", Duration.ofMillis(1),
                        unavailable.code(), unavailable.message())).isTrue();
                assertThat(status(jdbc, claimed.messageId())).isEqualTo("RETRY_WAIT");
                var retry = claimRetry(store);
                assertThat(retry.messageId()).isEqualTo(claimed.messageId());
                assertThat(retry.idempotencyKey()).isEqualTo(claimed.idempotencyKey());
                assertThat(retry.payload()).isEqualTo(claimed.payload());
                assertThat(retry.attemptCount()).isGreaterThan(claimed.attemptCount());
                assertThat(handler.deliver(delivery(retry)).kind()).isEqualTo(DeliveryResult.Kind.SUCCESS);
                assertThat(store.markSucceeded(retry.id(), "fixture-worker")).isTrue();
                assertThat(status(jdbc, retry.messageId())).isEqualTo("SUCCEEDED");
                assertThat(requests).hasSize(2);
                for (ReceivedVO request : requests) {
                    assertThat(request.method()).isEqualTo("POST");
                    assertThat(request.messageId()).isEqualTo(claimed.messageId());
                    assertThat(request.contentType()).isEqualTo("application/json");
                    assertThat(json.readTree(request.body())).isEqualTo(event);
                }
                verify(identity, times(2)).buildOutboundHeaders("tianxuan", List.of("tianxuan:agent:ingest"),
                        TENANT_ID, null, null);

                run.finish("COMPLETED", "answer", null);
                var terminal = store.claimDue(1, "fixture-worker", Duration.ofSeconds(20)).getFirst();
                var end = json.readTree(terminal.payload());
                assertThat(end.path("phase").asText()).isEqualTo("END");
                assertThat(end.path("content").path("answer").asText()).isEqualTo("answer");
                assertThat(end.path("runId").asText()).isEqualTo(run.id().toString());
                assertThat(end.path("sequence").asLong()).isGreaterThan(event.path("sequence").asLong());
                assertThat(handler.deliver(delivery(terminal)).kind()).isEqualTo(DeliveryResult.Kind.SUCCESS);
                assertThat(store.markSucceeded(terminal.id(), "fixture-worker")).isTrue();
                assertThat(outboxCount(jdbc)).isEqualTo(2);
                assertThat(store.claimDue(5, "fixture-worker", Duration.ofSeconds(20))).isEmpty();
                // Production cleanup uses DELETE on the message table. Exercise that privilege
                // explicitly on the fixture's two successfully delivered synthetic events.
                int removed = 0;
                for (int attempt = 0; attempt < 20 && removed < 2; attempt++) {
                    removed += store.deleteSucceeded(Duration.ofMillis(1), 10);
                    if (removed < 2) Thread.sleep(10);
                }
                assertThat(removed).isEqualTo(2);
                assertThat(outboxCount(jdbc)).isZero();
            }));
        } finally {
            receiver.stop(0);
        }
    }

    private static OutboxRecord claimRetry(OutboxStore store) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(4).toNanos();
        do {
            var claimed = store.claimDue(1, "fixture-worker", Duration.ofSeconds(20));
            if (!claimed.isEmpty()) return claimed.getFirst();
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Retry was not made available by PostgreSQL outbox");
    }

    private static DeliveryContext delivery(OutboxRecord record) {
        return new DeliveryContext(record.messageId(), record.channel(), record.destination(), record.payload(),
                record.contentType(), record.schemaVersion(), record.headers(), record.traceId(),
                record.attemptCount(), record.maxAttempts(), Instant.now().plusSeconds(10));
    }

    private static int outboxCount(JdbcTemplate jdbc) {
        return jdbc.queryForObject("SELECT count(*) FROM tianji_agent.egon_cola_outbox_message", Integer.class);
    }

    private static String status(JdbcTemplate jdbc, String messageId) {
        return jdbc.queryForObject("""
                SELECT status FROM tianji_agent.egon_cola_outbox_message WHERE message_id=?
                """, String.class, messageId);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(TianjiIntegratedRuntimeProperties.class)
    public static class ObservationProperties { }

    private static ApplicationContextRunner observationContext(DataSource source,
            DataSourceTransactionManager manager, TianquanClientCredentialsClient identity, String endpoint) {
        return new ApplicationContextRunner()
                .withUserConfiguration(ObservationProperties.class, TianjiObservationConfiguration.class)
                .withConfiguration(AutoConfigurations.of(TransactionalOutboxAutoConfiguration.class,
                        OutboxJdbcAutoConfiguration.class, OutboxStateMachineAutoConfiguration.class))
                .withBean(DataSource.class, () -> source)
                .withBean(PlatformTransactionManager.class, () -> manager)
                .withBean(TianquanClientCredentialsClient.class, () -> identity)
                .withBean(OutboxAfterCommitBuffer.class, () -> mock(OutboxAfterCommitBuffer.class))
                .withPropertyValues("stellar.tianji.agent.integrated-runtime.enabled=true",
                        "stellar.tianji.agent.integrated-runtime.observations-enabled=true",
                        "stellar.tianji.agent.integrated-runtime.observation-endpoint=" + endpoint,
                        "egon.cola.component.transactional-outbox.enabled=true",
                        "egon.cola.component.transactional-outbox.storage.type=JDBC",
                        "egon.cola.component.transactional-outbox.storage.jdbc.schema=tianji_agent",
                        "egon.cola.component.transactional-outbox.storage.validate-schema=true",
                        "egon.cola.component.transactional-outbox.dispatch.mode=LEGACY",
                        "egon.cola.component.transactional-outbox.retry.max-attempts=30",
                        "egon.cola.component.transactional-outbox.polling.enabled=false",
                        "egon.cola.component.transactional-outbox.cleanup.enabled=false",
                        "egon.cola.component.transactional-outbox.annotation.enabled=false",
                        "egon.cola.component.transactional-outbox.state-machine.execution-timeout=PT1S",
                        "egon.cola.component.transactional-outbox.state-machine.claim-evaluation-timeout=PT3S");
    }

    private static DataSource provision() {
        String url = System.getProperty(URL_PROPERTY);
        String role = System.getProperty(ROLE_PROPERTY);
        if (url == null || !url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]{1,5}/tianji_it_obs_[a-z0-9_]{1,32}")
                || role == null || !role.matches("tianji_it_obs_[a-z0-9_]{1,32}")) {
            throw new IllegalArgumentException("Observation test requires a dedicated fresh loopback database and restricted runtime role");
        }
        var owner = new DriverManagerDataSource(url);
        var admin = new JdbcTemplate(owner);
        assertThat(admin.queryForObject("SELECT count(*) FROM pg_namespace WHERE nspname='tianji_agent'", Integer.class))
                .isZero();
        assertThat(admin.queryForObject("""
                SELECT count(*) FROM pg_extension e JOIN pg_namespace n ON n.oid=e.extnamespace
                WHERE e.extname='vector' AND n.nspname='public'
                """, Integer.class)).isEqualTo(1);
        var runtime = new DriverManagerDataSource(url);
        runtime.setUsername(role);
        var runtimeJdbc = new JdbcTemplate(runtime);
        assertThat(runtimeJdbc.queryForObject("""
                SELECT current_user=? AND NOT r.rolsuper AND NOT r.rolbypassrls AND NOT r.rolcreaterole
                    AND NOT r.rolcreatedb AND NOT r.rolreplication AND NOT pg_has_role(d.datdba,'MEMBER')
                    AND NOT has_database_privilege(d.oid,'CREATE') AND NOT has_schema_privilege('public','CREATE')
                FROM pg_roles r CROSS JOIN pg_database d WHERE r.rolname=current_user AND d.datname=current_database()
                """, Boolean.class, role)).isTrue();

        var agent = TianjiSqlMigrationRunner.configure().dataSource(owner).schemas("tianji_agent")
                .defaultSchema("tianji_agent").locations("classpath:db/tianji-agent")
                .placeholders(Map.of("tianjiMemoryDimensions", "2")).target("19").cleanDisabled(true).load();
        assertThat(agent.migrate().migrationsExecuted).isEqualTo(19);
        agent.validate();
        var component = TianjiSqlMigrationRunner.configure().dataSource(owner).schemas("tianji_agent")
                .defaultSchema("tianji_agent").table("tianji_agent_outbox_schema_history")
                .baselineOnMigrate(true).baselineVersion("0")
                .locations("classpath:db/transactional-outbox/postgresql").cleanDisabled(true).load();
        assertThat(component.migrate().migrationsExecuted).isEqualTo(2);
        component.validate();
        String grantee = '"' + role + '"';
        admin.execute("GRANT USAGE ON SCHEMA tianji_agent TO " + grantee);
        admin.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON tianji_agent.agent_session TO " + grantee);
        admin.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON tianji_agent.egon_cola_outbox_message TO " + grantee);
        admin.execute("GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA tianji_agent TO " + grantee);
        return runtime;
    }

    private record ReceivedVO(String method, String messageId, String contentType, byte[] body) { }
}
