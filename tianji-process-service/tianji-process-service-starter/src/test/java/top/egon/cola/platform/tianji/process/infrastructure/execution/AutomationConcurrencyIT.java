package top.egon.cola.platform.tianji.process.infrastructure.execution;



import top.egon.cola.platform.tianji.process.application.execution.GovernedStartPilotProperties;
import top.egon.cola.platform.tianji.process.application.execution.AutomationInstanceConverter;
import top.egon.cola.platform.tianji.worker.TianjiSqlMigrationRunner;
import org.flowable.common.engine.impl.interceptor.AbstractCommandInterceptor;
import org.flowable.common.engine.impl.interceptor.Command;
import org.flowable.common.engine.impl.interceptor.CommandConfig;
import org.flowable.common.engine.impl.interceptor.CommandExecutor;
import org.flowable.dmn.spring.SpringDmnEngineConfiguration;
import org.flowable.job.api.Job;
import org.flowable.job.api.JobNotFoundException;
import org.flowable.spring.SpringProcessEngineConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;
import org.mapstruct.factory.Mappers;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AutomationStartCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.CompleteEngineHumanTaskCommand;
import top.egon.cola.platform.tianji.contract.orchestration.ClaimHumanTaskCommand;
import top.egon.cola.platform.tianji.contract.orchestration.CancelProcessCommand;
import top.egon.cola.platform.tianji.contract.orchestration.CancelProcessResult;
import top.egon.cola.platform.tianji.contract.orchestration.GetProcessInstanceQuery;
import top.egon.cola.platform.tianji.contract.orchestration.LinkedAgentSubmissionDTO;
import top.egon.cola.platform.tianji.contract.orchestration.ProcessInstanceStatusEnum;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AutomationModelSourceVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AutomationNodeBindingVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.EngineHumanTaskCompletionDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.NodePolicyVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.ProcessSchemaVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.activation.ActivationCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.CreateProcessDraftCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DraftContentVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DraftModelSourceVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.PublishProcessDraftCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.SaveProcessDraftCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.worker.AutomationWorkerReportDTO;
import top.egon.cola.platform.tianji.process.infrastructure.server.AutomationControlFlowIT;
import top.egon.cola.platform.tianji.process.infrastructure.server.AutomationControlFlowIT.Harness;
import top.egon.cola.platform.tianji.process.infrastructure.server.ProcessApiSchemaVerifier;
import top.egon.cola.platform.tianji.process.infrastructure.bridge.AgentDispatchBinding;
import top.egon.cola.platform.tianji.process.infrastructure.bridge.AgentDispatchStore;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;
import top.egon.cola.platform.tianji.process.common.error.ProcessResourceNotFoundException;
import top.egon.cola.platform.tianji.process.common.error.WorkerLeaseLostException;
import top.egon.cola.platform.tianji.process.common.error.ProcessVersionConflictException;
import top.egon.cola.platform.tianji.process.application.release.AutomationActivationConverter;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationActivationService;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationActivationStore;
import top.egon.cola.platform.tianji.process.domain.release.AutomationAdmissionAuthority;
import top.egon.cola.platform.tianji.process.domain.release.AutomationAdmissionProofVO;
import top.egon.cola.platform.tianji.process.domain.release.AutomationAdmissionQuery;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationModelCompiler;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationModelValidator;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationReleaseStore;
import top.egon.cola.platform.tianji.process.infrastructure.release.AutomationReleaseTrustVerifier;
import top.egon.cola.platform.tianji.process.infrastructure.release.ProcessModelValidator;
import top.egon.cola.platform.tianji.process.infrastructure.release.ProcessReleaseService;
import top.egon.cola.platform.tianji.process.infrastructure.release.draft.ProcessDraftCommandReceiptStore;
import top.egon.cola.platform.tianji.process.application.release.draft.ProcessDraftContentCodec;
import top.egon.cola.platform.tianji.process.application.release.draft.ProcessDraftConverter;
import top.egon.cola.platform.tianji.process.infrastructure.release.draft.ProcessDraftService;
import top.egon.cola.platform.tianji.process.infrastructure.release.draft.ProcessDraftStore;

import top.egon.cola.platform.tianji.process.infrastructure.task.FlowableHumanTaskService;

import top.egon.cola.platform.tianji.process.infrastructure.task.HumanTaskReceiptStore;

import top.egon.cola.platform.tianji.process.common.identity.HumanTaskContext;

import top.egon.cola.platform.tianji.process.infrastructure.task.HumanTaskCompletionObservation;

import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

@Isolated("Owns one explicitly provisioned empty Process database")
@Timeout(240)
public class AutomationConcurrencyIT {
    private static final String SCHEMA = "tianji_process";
    private static final String ENABLED = "stellar.tianji.process.automation.enabled";
    private static final String DEFINITION = "review";
    private static final ProcessActor OWNER = ProcessActor.verified(20, ProcessActor.SubjectType.USER, "starter", "https://idp.test/main");
    private static final String XML = """
            <definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL" targetNamespace="urn:step25">
              <process id="review" isExecutable="true">
                <startEvent id="start"/>
                <endEvent id="end"/>
                <sequenceFlow id="done" sourceRef="start" targetRef="end"/>
              </process>
            </definitions>
            """;
    private static final String INPUT = """
            {"type":"object","properties":{"amount":{"type":"string","format":"decimal:2"}},
            "required":["amount"],"additionalProperties":false}
            """;
    private static final String EMPTY = """
            {"type":"object","properties":{},"required":[],"additionalProperties":false}
            """;

    @Test
    public void native_cancel_and_async_execution_cannot_enter_before_the_same_root_guard() throws Exception {
        var database = provision();
        var environment = new MockEnvironment().withProperty(ENABLED, "true");
        var authority = new FixtureAuthority(database.owner());
        try (var application = context(database.url(), database.role(), false)) {
            var services = components(application, environment, authority);
            publish(services.drafts(), "review-v2");
            services.activation().activate(OWNER, DEFINITION, new ActivationCommand("review-v2", 0L, "activate-review"));
            var first = services.execution().startAutomation(OWNER, start("start-cancel"));
            var second = services.execution().startAutomation(OWNER, start("start-job"));
            var process = application.getBean(SpringProcessEngineConfiguration.class);
            var nativeProbe = application.getBean(NativeEntryProbe.class);
            var job = process.getManagementService().createJobQuery().processInstanceId(second.getInstanceId()).singleResult();
            assertNotNull(job);
            var transaction = new TransactionTemplate(process.getTransactionManager());
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                assertWaitsBeforeNativeCommand(database, transaction, pool, nativeProbe, first.getInstanceId(),
                        "DeleteProcessInstanceCmd", () -> process.getRuntimeService().deleteProcessInstance(first.getInstanceId(), "fixture cancel"));
                assertWaitsBeforeNativeCommand(database, transaction, pool, nativeProbe, second.getInstanceId(),
                        "ExecuteJobCmd", () -> process.getManagementService().executeJob(job.getId()));
            }
            publishHuman(services.drafts());
            services.activation().activate(OWNER, "approval", new ActivationCommand("human-v2", 0L, "activate-human"));
            var wiring = application.getBean(NativeWiring.class);
            verifyFailedJobAccounting(database, services.execution(), process, wiring);
            for (boolean attempt : List.of(true, false)) {
                verifyRealGeneratedTimeout(database, services.execution(), process, attempt);
            }
            var taskRoot = services.execution().startAutomation(OWNER, new AutomationStartCommand("approval", "approval-1",
                    "start-human-race", "trace-human", Map.of(), Map.of()));
            var bootstrap = process.getManagementService().createJobQuery().processInstanceId(taskRoot.getInstanceId()).singleResult();
            process.getManagementService().executeJob(bootstrap.getId());
            var task = process.getTaskService().createTaskQuery().processInstanceId(taskRoot.getInstanceId()).singleResult();
            assertNotNull(task);
            assertTrue(process.getTaskService().getIdentityLinksForTask(task.getId()).stream().anyMatch(link -> "role:901".equals(link.getGroupId())));
            var timer = process.getManagementService().createTimerJobQuery().processInstanceId(taskRoot.getInstanceId()).list().getFirst();
            assertNotNull(timer);
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                assertWaitsBeforeNativeCommand(database, transaction, pool, nativeProbe, taskRoot.getInstanceId(),
                        "MoveTimerToExecutableJobCmd", () -> process.getManagementService().moveTimerToExecutableJob(timer.getId()));
                assertWaitsBeforeNativeCommand(database, transaction, pool, nativeProbe, taskRoot.getInstanceId(),
                        "CompleteTaskCmd", () -> assertThrows(RuntimeException.class, () -> process.getTaskService().complete(task.getId())));
            }
            assertNotNull(process.getTaskService().createTaskQuery().taskId(task.getId()).singleResult(),
                    "Raw Flowable completion cannot bypass typed ACTION");
            var humanReceipts = new HumanTaskReceiptStore(((DataSourceTransactionManager) process.getTransactionManager()).getDataSource(), SCHEMA);
            humanReceipts.verifyStorage();
            var dmn = application.getBean(SpringDmnEngineConfiguration.class);
            var human = new FlowableHumanTaskService(process, null, dmn,
                    new ProcessModelValidator(), humanReceipts, null, HumanTaskCompletionObservation.disabled(),
                    new FlowableHumanTaskService.AutomationTaskParticipants(wiring.bindings, wiring.releases, wiring.guard, wiring.nodes, wiring.lifecycle));
            var expires = Instant.now().plusSeconds(60);
            var reader = new HumanTaskContext(OWNER, "tianji.api.process.task.get.v2", Set.of("901"), expires, 1, 1);
            var claimant = new HumanTaskContext(OWNER, "tianji.api.process.task.claim", Set.of("901"), expires, 1, 1);
            var completer = new HumanTaskContext(OWNER, "tianji.api.process.task.complete.v2", Set.of("901"), expires, 1, 1);
            var wrong = new HumanTaskContext(ProcessActor.verified(20, ProcessActor.SubjectType.USER, "wrong", "https://idp.test/main"),
                    "tianji.api.process.task.complete.v2", Set.of("902"), expires, 1, 1);
            var initial = human.observeAction(reader, task.getId());
            assertEquals(List.of("CLAIM"), initial.getAvailableActions());
            human.claim(claimant, new ClaimHumanTaskCommand("claim-human", task.getId(), initial.getVersion()));
            var current = human.observeAction(reader, task.getId());
            var complete = new CompleteEngineHumanTaskCommand("complete-human", current.getVersion(), Map.of("resultRef", "accepted"));
            assertThrows(ProcessResourceNotFoundException.class, () -> human.completeAction(wrong, task.getId(), complete));
            assertThrows(ProcessVersionConflictException.class, () -> human.completeAction(completer, task.getId(),
                    new CompleteEngineHumanTaskCommand("stale-human", initial.getVersion(), Map.of("resultRef", "accepted"))));
            var applied = human.completeAction(completer, task.getId(), complete);
            assertEquals(applied, human.completeAction(completer, task.getId(), complete));
            assertThrows(ProcessResourceNotFoundException.class, () -> human.completeAction(wrong, task.getId(), complete));
            var revoked = new HumanTaskContext(OWNER, "tianji.api.process.task.complete.v2", Set.of("902"), expires, 2, 1);
            assertThrows(ProcessResourceNotFoundException.class, () -> human.completeAction(revoked, task.getId(), complete));
            assertNull(process.getTaskService().createTaskQuery().taskId(task.getId()).singleResult());
            assertEquals(1, database.owner().queryForObject("""
                    SELECT count(*) FROM tianji_process.tianji_process_node_execution
                    WHERE instance_id=? AND state='COMPLETED' AND output_sha256 IS NOT NULL AND output_json->>'resultRef'='accepted'
                    """, Integer.class, taskRoot.getInstanceId()));
            var cancellation = cancellationFixture(process, dmn, wiring);
            verifyTypedCancellation(database, services.execution(), process, cancellation, wiring, nativeProbe, human, reader, claimant, completer);
            verifyHardDeadlineMicros(database, services.execution(), process, human, wiring.clock);
            verifyTerminalRaces(database, services.execution(), process, human, cancellation.control(), wiring.clock, nativeProbe);
            assertNotNull(process.getHistoryService().createHistoricProcessInstanceQuery().processInstanceId(first.getInstanceId())
                    .singleResult().getDeleteReason());
            assertNotNull(process.getHistoryService().createHistoricProcessInstanceQuery().processInstanceId(second.getInstanceId())
                    .singleResult().getEndTime());
        }
        try (var workerHarness = Harness.openOnProvisionedDatabase(database.owner(), database.url(), database.role())) {
            verifyAcceptedWorkerResultOrdering(workerHarness);
        }
    }

    private static void verifyHardDeadlineMicros(DatabaseVO database, ProcessExecutionService execution,
            SpringProcessEngineConfiguration process, FlowableHumanTaskService human, BoundaryClockJdbcTemplate clock) {
        var before = startHumanRace(execution, process, human, "before-hard-deadline");
        var exact = startHumanRace(execution, process, human, "at-hard-deadline");
        // The database requires attempt <= hard. Align these two attempts so the earlier attempt deadline
        // cannot decide either case independently of the hard deadline.
        for (var waiting : List.of(before, exact)) {
            assertEquals(1, database.owner().update("""
                    UPDATE tianji_process.tianji_process_node_execution SET attempt_deadline_at=node_deadline_at
                    WHERE tenant_id=? AND instance_id=? AND node_id='approve' AND attempt=1 AND state='WAITING'
                    """, OWNER.tenantId(), waiting.root()));
        }
        var beforeDeadline = deadlineSample(database, before.root(), -1);
        var accepted = new AtomicReference<EngineHumanTaskCompletionDTO>();
        clock.atDeadline(beforeDeadline, () -> accepted.set(human.completeAction(before.completer(), before.taskId(), before.command())));
        assertNotNull(accepted.get());
        assertEquals(accepted.get(), human.completeAction(before.completer(), before.taskId(), before.command()));
        assertEquals(1, database.owner().queryForObject("""
                SELECT count(*) FROM tianji_process.tianji_process_node_execution
                WHERE tenant_id=? AND instance_id=? AND state='COMPLETED' AND accepted_at=?
                    AND accepted_at=node_deadline_at-interval '1 microsecond'
                """, Integer.class, OWNER.tenantId(), before.root(), beforeDeadline.at()));

        var exactDeadline = deadlineSample(database, exact.root(), 0);
        clock.atDeadline(exactDeadline, () -> assertThrows(ProcessVersionConflictException.class,
                () -> human.completeAction(exact.completer(), exact.taskId(), exact.command())));
        assertEquals(1, database.owner().queryForObject("""
                SELECT count(*) FROM tianji_process.tianji_process_node_execution
                WHERE tenant_id=? AND instance_id=? AND state='WAITING' AND output_json IS NULL AND accepted_at IS NULL
                    AND node_deadline_at=?
                """, Integer.class, OWNER.tenantId(), exact.root(), exactDeadline.at()));
        assertEquals(0, completionReceipts(database, exact.taskId()));
        String timerId = executableHardTimer(process, exact.root());
        clock.atDeadline(exactDeadline, () -> process.getManagementService().executeJob(timerId));
        assertEquals(1, database.owner().queryForObject("""
                SELECT count(*) FROM tianji_process.tianji_process_node_execution
                WHERE tenant_id=? AND instance_id=? AND state='TIMED_OUT' AND finished_at=node_deadline_at
                """, Integer.class, OWNER.tenantId(), exact.root()));
        assertTerminalFacts(database, exact, TerminalAction.TIMER);
    }

    private static void verifyTerminalRaces(DatabaseVO database, ProcessExecutionService execution,
            SpringProcessEngineConfiguration process, FlowableHumanTaskService human, ProcessControlService control,
            BoundaryClockJdbcTemplate clock, NativeEntryProbe probe) throws Exception {
        long initialDeadlocks = deadlocks(database);
        var contenders = TerminalAction.values();
        var winners = new EnumMap<TerminalAction, Integer>(TerminalAction.class);
        var runtime = new JdbcTemplate(((DataSourceTransactionManager) process.getTransactionManager()).getDataSource());
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int index = 0; index < 100; index++) {
                var winner = contenders[index % contenders.length];
                var waiting = startHumanRace(execution, process, human, "terminal-" + index);
                String jobId = executableHardTimer(process, waiting.root());
                var snapshot = control.control(OWNER, new GetProcessInstanceQuery(waiting.root()));
                var cancel = new CancelProcessCommand(waiting.root(), "cancel-terminal-" + index, snapshot.version(), "fixture terminal race");
                var cancelled = new AtomicReference<CancelProcessResult>();
                var completed = new AtomicReference<EngineHumanTaskCompletionDTO>();
                Runnable cancellation = () -> cancelled.set(control.cancel(OWNER, cancel));
                Runnable completion = () -> {
                    if (winner == TerminalAction.COMPLETE) {
                        completed.set(human.completeAction(waiting.completer(), waiting.taskId(), waiting.command()));
                    } else {
                        assertThrows(ProcessResourceNotFoundException.class,
                                () -> human.completeAction(waiting.completer(), waiting.taskId(), waiting.command()));
                    }
                };
                Runnable timer = () -> process.getManagementService().executeJob(jobId);
                Runnable timerCommand = winner == TerminalAction.TIMER
                        ? atPersistedDeadline(database, clock, waiting.root(), timer)
                        : () -> assertEquals(jobId, assertThrows(JobNotFoundException.class, timer::run).getJobId());
                raceOnRoot(database, runtime, pool, probe, waiting.root(), winner,
                        Map.of(TerminalAction.CANCEL, cancellation, TerminalAction.COMPLETE, completion, TerminalAction.TIMER, timerCommand));

                assertNotNull(cancelled.get());
                assertEquals(winner == TerminalAction.CANCEL, cancelled.get().accepted());
                assertEquals(winner == TerminalAction.COMPLETE ? ProcessInstanceStatusEnum.COMPLETED : ProcessInstanceStatusEnum.CANCELLED,
                        cancelled.get().status());
                assertEquals(cancelled.get(), control.cancel(OWNER, cancel));
                var terminal = control.control(OWNER, new GetProcessInstanceQuery(waiting.root()));
                assertEquals(cancelled.get().resultingVersion(), terminal.version());
                if (winner == TerminalAction.COMPLETE) {
                    assertNotNull(completed.get());
                    assertEquals(completed.get(), human.completeAction(waiting.completer(), waiting.taskId(), waiting.command()));
                }
                var late = new CompleteEngineHumanTaskCommand("late-terminal-" + index,
                        waiting.expectedVersion(), Map.of("resultRef", "late"));
                assertThrows(ProcessResourceNotFoundException.class,
                        () -> human.completeAction(waiting.completer(), waiting.taskId(), late));
                assertTerminalFacts(database, waiting, winner);
                winners.merge(winner, 1, Integer::sum);
            }
        }
        assertEquals(Map.of(TerminalAction.CANCEL, 34, TerminalAction.COMPLETE, 33, TerminalAction.TIMER, 33), winners);
        assertEquals(initialDeadlocks, deadlocks(database), "The independent PostgreSQL transactions must not deadlock");
    }

    private static Runnable atPersistedDeadline(DatabaseVO database, BoundaryClockJdbcTemplate clock, String root, Runnable timer) {
        var deadline = deadlineSample(database, root, 0);
        return () -> clock.atDeadline(deadline, timer);
    }

    private static void raceOnRoot(DatabaseVO database, JdbcTemplate runtime, ExecutorService pool, NativeEntryProbe probe,
            String root, TerminalAction winner, Map<TerminalAction, Runnable> actions) throws Exception {
        var entered = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var ownerPid = new AtomicInteger();
        var pending = new EnumMap<TerminalAction, Future<?>>(TerminalAction.class);
        probe.observe(winner.nativeCommand, entered, proceed, () -> {
            AutomationInstanceGuardCommandInterceptor.requireHeld(OWNER.tenantId(), root);
            ownerPid.set(runtime.queryForObject("SELECT pg_backend_pid()", Integer.class));
        });
        try {
            pending.put(winner, pool.submit(actions.get(winner)));
            try {
                assertTrue(entered.await(4, TimeUnit.SECONDS), () -> "The first " + winner + " never entered its guarded native command");
                for (var action : actions.entrySet()) {
                    if (action.getKey() != winner) pending.put(action.getKey(), pool.submit(action.getValue()));
                }
                await().alias("two PostgreSQL backends blocked by " + winner + " on " + root)
                        .pollInterval(Duration.ofMillis(10)).atMost(Duration.ofSeconds(2)).until(() ->
                                blockedBackends(database, ownerPid.get()) == 2L);
                assertTrue(pending.values().stream().noneMatch(Future::isDone));
            } finally {
                proceed.countDown();
            }
            for (var action : pending.entrySet()) action.getValue().get(8, TimeUnit.SECONDS);
        } finally {
            probe.stop();
        }
    }

    private static long blockedBackends(DatabaseVO database, int rootLockPid) {
        return database.owner().queryForObject("""
                WITH RECURSIVE waiting AS (
                    SELECT DISTINCT pid FROM pg_catalog.pg_locks WHERE NOT granted AND pid IS NOT NULL
                ), blockers(pid) AS (
                    SELECT ?::integer
                    UNION
                    SELECT waiting.pid FROM waiting JOIN blockers
                      ON blockers.pid=ANY(pg_catalog.pg_blocking_pids(waiting.pid))
                )
                SELECT count(*)-1 FROM blockers
                """, Long.class, rootLockPid);
    }

    private static long deadlocks(DatabaseVO database) {
        return database.owner().queryForObject("""
                SELECT deadlocks FROM pg_catalog.pg_stat_database WHERE datname=current_database()
                """, Long.class);
    }

    private static WaitingHumanTaskVO startHumanRace(ProcessExecutionService execution, SpringProcessEngineConfiguration process,
            FlowableHumanTaskService human, String key) {
        var instance = execution.startAutomation(OWNER, new AutomationStartCommand("approval", "business-" + key,
                "start-" + key, "trace-" + key, Map.of(), Map.of()));
        String root = instance.getInstanceId();
        var jobs = process.getManagementService();
        jobs.executeJob(jobs.createJobQuery().processInstanceId(root).singleResult().getId());
        var task = process.getTaskService().createTaskQuery().processInstanceId(root).singleResult();
        assertNotNull(task);
        var expires = Instant.now().plusSeconds(60);
        var reader = new HumanTaskContext(OWNER, "tianji.api.process.task.get.v2", Set.of("901"), expires, 1, 1);
        var claimant = new HumanTaskContext(OWNER, "tianji.api.process.task.claim", Set.of("901"), expires, 1, 1);
        var completer = new HumanTaskContext(OWNER, "tianji.api.process.task.complete.v2", Set.of("901"), expires, 1, 1);
        var ready = human.observeAction(reader, task.getId());
        human.claim(claimant, new ClaimHumanTaskCommand("claim-" + key, task.getId(), ready.getVersion()));
        var claimed = human.observeAction(reader, task.getId());
        return new WaitingHumanTaskVO(root, task.getId(), completer, "complete-" + key, claimed.getVersion(), "result-" + key);
    }

    private static String executableHardTimer(SpringProcessEngineConfiguration process, String root) {
        var jobs = process.getManagementService();
        var timers = jobs.createTimerJobQuery().processInstanceId(root).list().stream().sorted(Comparator.comparing(Job::getDuedate)).toList();
        assertEquals(2, timers.size());
        assertTrue(timers.getFirst().getDuedate().before(timers.getLast().getDuedate()));
        return jobs.moveTimerToExecutableJob(timers.getLast().getId()).getId();
    }

    private static DeadlineSampleVO deadlineSample(DatabaseVO database, String root, int offsetMicros) {
        var deadline = database.owner().queryForObject("""
                SELECT node_deadline_at::timestamptz(6) FROM tianji_process.tianji_process_node_execution
                WHERE tenant_id=? AND instance_id=? AND node_id='approve' AND attempt=1
                """, OffsetDateTime.class, OWNER.tenantId(), root);
        assertNotNull(deadline);
        assertEquals(0, deadline.getNano() % 1000);
        return new DeadlineSampleVO(root, offsetMicros, deadline.plus(offsetMicros, ChronoUnit.MICROS));
    }

    private static void assertTerminalFacts(DatabaseVO database, WaitingHumanTaskVO waiting, TerminalAction winner) {
        boolean completed = winner == TerminalAction.COMPLETE;
        database.owner().queryForObject("""
                SELECT n.state, n.output_json->>'resultRef', n.output_sha256, n.accepted_at, n.finished_at,
                    (SELECT count(*) FROM tianji_process.act_hi_procinst p WHERE p.proc_inst_id_=n.instance_id AND p.end_time_ IS NOT NULL),
                    (SELECT count(*) FROM tianji_process.act_hi_taskinst t WHERE t.proc_inst_id_=n.instance_id AND t.end_time_ IS NOT NULL),
                    (SELECT count(*) FROM tianji_process.act_ru_execution e WHERE e.proc_inst_id_=n.instance_id)
                    + (SELECT count(*) FROM tianji_process.act_ru_task t WHERE t.proc_inst_id_=n.instance_id)
                    + (SELECT count(*) FROM tianji_process.act_ru_job j WHERE j.process_instance_id_=n.instance_id)
                    + (SELECT count(*) FROM tianji_process.act_ru_timer_job j WHERE j.process_instance_id_=n.instance_id)
                    + (SELECT count(*) FROM tianji_process.act_ru_deadletter_job j WHERE j.process_instance_id_=n.instance_id)
                    + (SELECT count(*) FROM tianji_process.act_ru_suspended_job j WHERE j.process_instance_id_=n.instance_id),
                    history.delete_reason_, history.end_act_id_, n.output_schema_sha256
                FROM tianji_process.tianji_process_node_execution n
                JOIN tianji_process.act_hi_procinst history ON history.proc_inst_id_=n.instance_id
                WHERE n.tenant_id=? AND n.instance_id=?
                """, (row, index) -> {
            assertEquals(winner.nodeState, row.getString(1));
            assertEquals(completed ? waiting.resultRef() : null, row.getString(2));
            String resultSha = completed ? ProcessNodeExecutionStore.digest("AUTOMATION_NODE_OUTPUT_V2", row.getString(11),
                    Map.of("resultRef", waiting.resultRef())) : null;
            assertEquals(resultSha, row.getString(3));
            assertEquals(completed, row.getObject(4) != null);
            assertNotNull(row.getObject(5));
            assertEquals(1L, row.getLong(6));
            assertEquals(1L, row.getLong(7));
            assertEquals(0L, row.getLong(8));
            switch (winner) {
                case CANCEL -> assertEquals("TIANJI_PROCESS_CANCELLED", row.getString(9));
                case COMPLETE -> assertNull(row.getString(9));
                case TIMER -> {
                    assertNotNull(row.getString(10));
                    assertEquals("terminate end event (" + row.getString(10) + ")", row.getString(9));
                }
            }
            return true;
        }, OWNER.tenantId(), waiting.root());
        assertEquals(completed ? 1 : 0, completionReceipts(database, waiting.taskId()));
    }

    private static int completionReceipts(DatabaseVO database, String taskId) {
        return database.owner().queryForObject("""
                SELECT count(*) FROM tianji_process.tianji_human_task_receipt
                WHERE tenant_id=? AND task_id=? AND command_type='TASK_COMPLETE'
                """, Integer.class, OWNER.tenantId(), taskId);
    }

    private enum TerminalAction {
        CANCEL("DeleteProcessInstanceCmd", "CANCELLED"), COMPLETE("CompleteTaskCmd", "COMPLETED"), TIMER("ExecuteJobCmd", "TIMED_OUT");

        private final String nativeCommand;
        private final String nodeState;

        TerminalAction(String nativeCommand, String nodeState) {
            this.nativeCommand = nativeCommand;
            this.nodeState = nodeState;
        }
    }

    private record WaitingHumanTaskVO(String root, String taskId, HumanTaskContext completer,
                                      String commandId, String expectedVersion, String resultRef) {
        CompleteEngineHumanTaskCommand command() {
            return new CompleteEngineHumanTaskCommand(commandId, expectedVersion, Map.of("resultRef", resultRef));
        }
    }

    private record DeadlineSampleVO(String root, int offsetMicros, OffsetDateTime at) { }

    private static void verifyAcceptedWorkerResultOrdering(Harness fixture) {
        String definition = "workerDeadlineRace";
        fixture.publishService(definition, fixture.transactional, false);
        for (boolean cancel : List.of(false, true)) {
            String root = fixture.start(definition, "accepted-race-" + cancel, 12);
            // Shorten the pending attempt before any lease binds its immutable deadline.
            assertEquals(1, fixture.owner.update("""
                    UPDATE tianji_process.tianji_process_node_execution
                       SET attempt_deadline_at=clock_timestamp()+interval '4 seconds'
                     WHERE instance_id=? AND node_id='work' AND state='WAITING'
                    """, root));
            var task = fixture.acquire(fixture.transactional);
            var request = AutomationControlFlowIT.complete(task, "accept-race-" + cancel, "business-race-" + cancel,
                    Map.of("approved", true));
            var accepted = fixture.worker.completeAutomation(fixture.transactional.actor(), request);
            assertEquals(AutomationWorkerReportDTO.OutcomeEnum.COMPLETED, accepted.getOutcome());
            assertEquals("RESULT_ACCEPTED", fixture.nodeState(root, "work"));
            await().atMost(Duration.ofSeconds(8)).until(() -> fixture.owner.queryForObject("""
                    SELECT attempt_deadline_at<=clock_timestamp()
                    FROM tianji_process.tianji_process_node_execution WHERE instance_id=? AND node_id='work'
                    """, Boolean.class, root));
            fixture.fireTimeout(root, false);
            assertEquals("RESULT_ACCEPTED", fixture.nodeState(root, "work"), "A committed result wins over the elapsed attempt timer");
            if (cancel) fixture.cancel(root);
            else fixture.runJob(root);
            assertEquals(cancel ? "CANCELLED" : "COMPLETED", fixture.nodeState(root, "work"));
            assertEquals(accepted, fixture.worker.completeAutomation(fixture.transactional.actor(), request));
            assertEquals(1, fixture.count("tianji_process.tianji_process_node_execution",
                    "WHERE instance_id=? AND output_json->>'approved'='true' AND output_sha256 IS NOT NULL", root));
            assertEquals(0, fixture.process.getManagementService().createTimerJobQuery().processInstanceId(root).count());
        }
        String overdue = fixture.start(definition, "late-report-race", 12);
        var late = fixture.acquire(fixture.transactional);
        assertEquals(1, fixture.owner.update("""
                UPDATE tianji_process.tianji_process_node_execution
                   SET started_at=clock_timestamp()-interval '5 seconds',
                       attempt_deadline_at=clock_timestamp()-interval '2 seconds'
                 WHERE instance_id=? AND node_id='work' AND state='WAITING'
                """, overdue));
        assertThrows(WorkerLeaseLostException.class, () -> fixture.worker.completeAutomation(fixture.transactional.actor(),
                AutomationControlFlowIT.complete(late, "late-complete", "late-receipt", Map.of("approved", true))));
        assertEquals("WAITING", fixture.nodeState(overdue, "work"));
        assertEquals(0, fixture.count("tianji_process.tianji_process_node_execution",
                "WHERE instance_id=? AND output_sha256 IS NOT NULL", overdue));
        fixture.fireTimeout(overdue, false);
        assertEquals("WAIT_RECOVERY", fixture.nodeState(overdue, "work"));
        fixture.cancel(overdue);
    }

    private static void verifyTypedCancellation(DatabaseVO database, ProcessExecutionService execution,
            SpringProcessEngineConfiguration process, CancellationFixtureVO cancellationFixture, NativeWiring wiring,
            NativeEntryProbe probe, FlowableHumanTaskService human, HumanTaskContext reader,
            HumanTaskContext claimant, HumanTaskContext completer) throws Exception {
        var root = execution.startAutomation(OWNER, new AutomationStartCommand("approval", "approval-cancel",
                "start-human-cancel", "trace-human-cancel", Map.of(), Map.of()));
        var jobs = process.getManagementService();
        jobs.executeJob(jobs.createJobQuery().processInstanceId(root.getInstanceId()).singleResult().getId());
        var nativeTask = process.getTaskService().createTaskQuery().processInstanceId(root.getInstanceId()).singleResult();
        var unclaimed = human.observeAction(reader, nativeTask.getId());
        human.claim(claimant, new ClaimHumanTaskCommand("claim-for-cancel", nativeTask.getId(), unclaimed.getVersion()));
        var claimed = human.observeAction(reader, nativeTask.getId());
        var control = cancellationFixture.control();
        var nativeAccess = cancellationFixture.nativeAccess();
        var dispatch = cancellationFixture.dispatch();
        var transactions = cancellationFixture.transactions();
        var snapshot = control.control(OWNER, new GetProcessInstanceQuery(root.getInstanceId()));
        var cancel = new CancelProcessCommand(root.getInstanceId(), "cancel-human", snapshot.version(), "fixture cancellation");
        var worker = ProcessActor.verified(OWNER.tenantId(), ProcessActor.SubjectType.SERVICE, "legacy-dispatch", "https://idp.test/main");
        var route = new AgentDispatchBinding(worker, "legacy-process", "agent", "1", "legacy-agent", 1,
                "5".repeat(64), "Fixture legacy intent", Duration.ofMinutes(5));
        var first = new TransactionTemplate(transactions).execute(status -> {
            var bound = wiring.guard.lockKnownRoot(OWNER.tenantId(), root.getInstanceId());
            var definition = nativeAccess.automationDefinition(bound);
            AgentDispatchStore.Intent singleton = null;
            for (int index = 0; index < 257; index++) {
                var intent = dispatch.prepare(new AgentDispatchStore.Seed(route, root.getInstanceId(), "intent-" + index,
                        root.getReleaseVersion(), definition.engineDefinitionId(), definition.modelSha256(), "approve",
                        "6".repeat(64), root.getBusinessKey(), root.getCorrelationId(), Map.of()));
                if (index == 0) singleton = intent;
            }
            return singleton;
        });
        assertNotNull(first);
        assertThrows(IllegalStateException.class, () -> control.cancel(OWNER, cancel), "The owned cancel rejects 257 open V5 intents");
        assertNotNull(process.getTaskService().createTaskQuery().taskId(nativeTask.getId()).singleResult(),
                "An over-capacity cancellation must roll back the native deletion");
        assertEquals(257, openAgentDispatch(database, root.getInstanceId(), "PENDING"));
        assertEquals(AgentDispatchStore.State.CLOSED, new TransactionTemplate(transactions).execute(status -> {
            wiring.guard.lockKnownRoot(OWNER.tenantId(), root.getInstanceId());
            return dispatch.record(first.seed().key(), first.query(), new LinkedAgentSubmissionDTO(true, null)).state();
        }));
        var complete = new CompleteEngineHumanTaskCommand("complete-after-cancel", claimed.getVersion(), Map.of("resultRef", "late"));
        var cancelInNative = new CountDownLatch(1);
        var allowCancel = new CountDownLatch(1);
        CancelProcessResult applied;
        probe.observe("DeleteProcessInstanceCmd", cancelInNative, allowCancel);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var cancellation = pool.submit(() -> control.cancel(OWNER, cancel));
            try {
                assertTrue(cancelInNative.await(5, TimeUnit.SECONDS), "Owned cancellation must reach the native command");
                var completion = pool.submit(() -> assertThrows(ProcessResourceNotFoundException.class,
                        () -> human.completeAction(completer, nativeTask.getId(), complete)));
                waitForNativeOrLock(database, new CountDownLatch(1));
                assertFalse(completion.isDone(), "Concurrent ACTION must wait while the cancellation owns the root");
                allowCancel.countDown();
                applied = cancellation.get(10, TimeUnit.SECONDS);
                completion.get(10, TimeUnit.SECONDS);
            } finally {
                allowCancel.countDown();
            }
        } finally {
            probe.stop();
        }
        assertTrue(applied.accepted());
        assertTrue(applied.linkedAgentClosureScheduled());
        assertEquals(applied, control.cancel(OWNER, cancel));
        assertEquals(0, openAgentDispatch(database, root.getInstanceId(), "PENDING"));
        assertEquals(256, openAgentDispatch(database, root.getInstanceId(), "CLOSING"));
        assertEquals(1, openAgentDispatch(database, root.getInstanceId(), "CLOSED"));
        assertThrows(ProcessResourceNotFoundException.class, () -> human.completeAction(completer, nativeTask.getId(), complete));
        assertEquals("CANCELLED", database.owner().queryForObject("""
                SELECT state FROM tianji_process.tianji_process_node_execution WHERE tenant_id=? AND instance_id=?
                """, String.class, OWNER.tenantId(), root.getInstanceId()));
        assertNull(process.getTaskService().createTaskQuery().taskId(nativeTask.getId()).singleResult());
    }

    private static int openAgentDispatch(DatabaseVO database, String instanceId, String state) {
        return database.owner().queryForObject("""
                SELECT count(*) FROM tianji_process.tianji_process_agent_dispatch
                WHERE tenant_id=? AND scope_type='BPMN' AND scope_id=? AND state=?
                """, Integer.class, OWNER.tenantId(), instanceId, state);
    }

    private static CancellationFixtureVO cancellationFixture(SpringProcessEngineConfiguration process, SpringDmnEngineConfiguration dmn,
                                                              NativeWiring wiring) {
        var transactions = (DataSourceTransactionManager) process.getTransactionManager();
        var source = transactions.getDataSource();
        var receiptStore = new ProcessCancellationReceiptStore(source, SCHEMA);
        receiptStore.verifyStorage();
        var validator = new ProcessModelValidator();
        var releaseService = new ProcessReleaseService(process, dmn, validator);
        var nativeAccess = new ProcessControlNativeAccess(source, process);
        var dispatch = new AgentDispatchStore(source, transactions, SCHEMA);
        var control = new ProcessControlService(process, dmn, validator, releaseService, nativeAccess, receiptStore, dispatch,
                new ProcessControlService.AutomationControlParticipants(wiring.bindings, wiring.releases, wiring.guard, wiring.nodes));
        return new CancellationFixtureVO(transactions, nativeAccess, dispatch, control);
    }

    private record CancellationFixtureVO(DataSourceTransactionManager transactions, ProcessControlNativeAccess nativeAccess,
                                         AgentDispatchStore dispatch, ProcessControlService control) { }

    private static void verifyFailedJobAccounting(DatabaseVO database, ProcessExecutionService execution,
                                                  SpringProcessEngineConfiguration process, NativeWiring wiring) {
        var root = execution.startAutomation(OWNER, new AutomationStartCommand("approval", "approval-failure",
                "start-failure", "trace-failure", Map.of(), Map.of()));
        var jobs = process.getManagementService();
        var job = jobs.createJobQuery().processInstanceId(root.getInstanceId()).singleResult();
        assertNotNull(job);
        wiring.rejectFixtureCandidate.set(true);
        try {
            assertThrows(RuntimeException.class, () -> jobs.executeJob(job.getId()));
        } finally {
            wiring.rejectFixtureCandidate.set(false);
        }
        var retry = jobs.createTimerJobQuery().processInstanceId(root.getInstanceId()).singleResult();
        assertNotNull(retry, "Flowable must account for the original native failure after releasing the root lock");
        assertEquals(job.getRetries() - 1, retry.getRetries());
        assertNotNull(retry.getExceptionMessage());
        assertEquals(0, database.owner().queryForObject("""
                SELECT count(*) FROM tianji_process.tianji_process_node_execution WHERE tenant_id=? AND instance_id=?
                """, Integer.class, OWNER.tenantId(), root.getInstanceId()));
        assertNull(process.getTaskService().createTaskQuery().processInstanceId(root.getInstanceId()).singleResult());
    }

    private static void verifyRealGeneratedTimeout(DatabaseVO database, ProcessExecutionService execution,
                                                   SpringProcessEngineConfiguration process, boolean attempt) {
        String suffix = attempt ? "attempt" : "node";
        var root = execution.startAutomation(OWNER, new AutomationStartCommand("approval", "approval-" + suffix,
                "start-" + suffix, "trace-" + suffix, Map.of(), Map.of()));
        var jobs = process.getManagementService();
        jobs.executeJob(jobs.createJobQuery().processInstanceId(root.getInstanceId()).singleResult().getId());
        var ordered = jobs.createTimerJobQuery().processInstanceId(root.getInstanceId()).list().stream()
                .sorted(java.util.Comparator.comparing(org.flowable.job.api.Job::getDuedate)).toList();
        assertEquals(2, ordered.size());
        var timer = attempt ? ordered.getFirst() : ordered.getLast();
        // Advance the SQL fixture's stored deadlines without waiting minutes. The production timer
        // still executes the real nested or outer BPMN boundary and reads its strict database clock.
        assertEquals(1, database.owner().update("""
                UPDATE tianji_process.tianji_process_node_execution
                   SET started_at=clock_timestamp()-interval '5 seconds',
                       attempt_deadline_at=clock_timestamp()-interval '2 seconds',
                       node_deadline_at=clock_timestamp()-interval '1 second'
                 WHERE tenant_id=? AND instance_id=? AND state='WAITING'
                """, OWNER.tenantId(), root.getInstanceId()));
        var executable = jobs.moveTimerToExecutableJob(timer.getId());
        jobs.executeJob(executable.getId());
        assertEquals("TIMED_OUT", database.owner().queryForObject("""
                SELECT state FROM tianji_process.tianji_process_node_execution WHERE tenant_id=? AND instance_id=?
                """, String.class, OWNER.tenantId(), root.getInstanceId()));
        assertNull(process.getTaskService().createTaskQuery().processInstanceId(root.getInstanceId()).singleResult());
        assertNotNull(process.getHistoryService().createHistoricProcessInstanceQuery().processInstanceId(root.getInstanceId())
                .singleResult().getEndTime());
    }

    private static void assertWaitsBeforeNativeCommand(DatabaseVO database, TransactionTemplate transaction,
            java.util.concurrent.ExecutorService pool, NativeEntryProbe probe, String instanceId, String command, Runnable operation)
            throws Exception {
        var reached = new CountDownLatch(1);
        var result = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<?>>();
        probe.observe(command, reached);
        transaction.executeWithoutResult(status -> {
            var source = ((DataSourceTransactionManager) transaction.getTransactionManager()).getDataSource();
            assertEquals(instanceId, new JdbcTemplate(source).queryForObject("""
                    SELECT instance_id FROM tianji_process.tianji_process_instance_binding WHERE tenant_id=? AND instance_id=? FOR UPDATE
                    """, String.class, OWNER.tenantId(), instanceId));
            result.set(pool.submit(operation));
            waitForNativeOrLock(database, reached);
            assertEquals(1L, reached.getCount(), "A V2 native command reached Flowable mutation before the root guard");
        });
        result.get().get(10, TimeUnit.SECONDS);
        assertEquals(0L, reached.getCount(), "The actual native command must advance once the root lock releases");
        probe.stop();
    }

    private static void waitForNativeOrLock(DatabaseVO database, CountDownLatch nativeEntry) {
        Instant until = Instant.now().plusSeconds(6);
        while (nativeEntry.getCount() == 1L && Instant.now().isBefore(until)) {
            if (Boolean.TRUE.equals(database.owner().queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM pg_locks WHERE NOT granted AND locktype='transactionid'
                      AND pid IN (SELECT pid FROM pg_stat_activity WHERE datname=current_database()))
                    """, Boolean.class))) return;
            try {
                Thread.sleep(15);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        }
        assertEquals(0L, nativeEntry.getCount(), "Neither the actual native command nor its database lock was reached");
    }

    private static AutomationStartCommand start(String commandId) {
        return new AutomationStartCommand(DEFINITION, "order-42", commandId, "correlation-42", Map.of("amount", "1.25"), Map.of());
    }

    private static void publish(ProcessDraftService drafts, String version) {
        var draft = drafts.create(OWNER, DEFINITION, new CreateProcessDraftCommand("Review", null, "draft-" + version));
        var content = new DraftContentVO(List.of(new DraftModelSourceVO("BPMN", DEFINITION, XML)), INPUT, EMPTY, "[]", "[]");
        var ready = drafts.save(OWNER, draft.getDraftId(), new SaveProcessDraftCommand("save-" + version, 1, "Review", content));
        var request = new PublishProcessDraftCommand(ready.getDraftId(), ready.getRevision(), ready.getContentSha256(), version, "publish-" + version);
        assertEquals(version, drafts.publish(OWNER, request, Instant.now().plusSeconds(60)).releaseVersion());
    }

    private static void publishHuman(ProcessDraftService drafts) {
        String xml = XML.replace("id=\"review\"", "id=\"approval\"").replace("<endEvent id=\"end\"/>", """
                <userTask id="approve"/>
                <endEvent id="end"/>
                <sequenceFlow id="approved" sourceRef="approve" targetRef="end"/>
                """).replace("sourceRef=\"start\" targetRef=\"end\"", "sourceRef=\"start\" targetRef=\"approve\"");
        var empty = ProcessSchemaVO.fromWire(Map.of("type", "object", "properties", Map.of(), "required", List.of(),
                "additionalProperties", false));
        var end = new NodePolicyVO.PolicyActionVO("END", null);
        var policy = new NodePolicyVO(Duration.ofMinutes(5), Duration.ofMinutes(2), Duration.ofSeconds(30),
                end, end, end, new NodePolicyVO.RetryPolicyVO(1, Duration.ZERO, List.of()), "BEST_EFFORT_STOP", "WAIT_RECOVERY");
        var result = ProcessSchemaVO.fromWire(Map.of("type", "object", "properties", Map.of("resultRef", Map.of("type", "string")),
                "required", List.of("resultRef"), "additionalProperties", false));
        var human = new AutomationNodeBindingVO("approve", "HUMAN", empty, result, List.of(),
                List.of(new AutomationNodeBindingVO.MappingVO("resultRef", "nodes.approve.output.resultRef")), policy,
                null, null, null, new AutomationNodeBindingVO.HumanBindingVO("approvers", result, Duration.ofMinutes(1)), null, null);
        var model = new AutomationModelSourceVO("AUTOMATION_V2",
                List.of(new AutomationModelSourceVO.ModelSourceVO("BPMN", "approval", xml)), empty, result, List.of(human), List.of());
        var draft = drafts.create(OWNER, "approval", new CreateProcessDraftCommand("Approval", null, "draft-human"));
        var saved = drafts.save(OWNER, draft.getDraftId(),
                new SaveProcessDraftCommand("save-human", 1, "Approval", AutomationReleaseStore.copyContent(model)));
        assertEquals("human-v2", drafts.publish(OWNER, new PublishProcessDraftCommand(saved.getDraftId(), saved.getRevision(),
                saved.getContentSha256(), "human-v2", "publish-human"), Instant.now().plusSeconds(60)).releaseVersion());
    }

    private static ComponentsVO components(ConfigurableApplicationContext context, MockEnvironment environment, FixtureAuthority fixture) {
        var process = context.getBean(SpringProcessEngineConfiguration.class);
        var dmn = context.getBean(SpringDmnEngineConfiguration.class);
        process.setBeans(Map.of());
        dmn.setBeans(Map.of());
        var manager = (DataSourceTransactionManager) process.getTransactionManager();
        var source = manager.getDataSource();
        var jdbc = new JdbcTemplate(source);
        jdbc.setQueryTimeout(10);
        var transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        var releases = new ProcessReleaseService(process, dmn, new ProcessModelValidator());
        var sealed = new AutomationReleaseStore(jdbc, SCHEMA);
        var ver = new ProcessApiSchemaVerifier(source, SCHEMA);
        var activations = new AutomationActivationStore(jdbc, SCHEMA);
        var provider = new StaticListableBeanFactory(Map.of("admission", (AutomationAdmissionAuthority) fixture::proof,
                "trust", (AutomationReleaseTrustVerifier.TrustAuthority) fixture::signed));
        var permission = provider.getBeanProvider(AutomationAdmissionAuthority.class);
        var trust = provider.getBeanProvider(AutomationReleaseTrustVerifier.TrustAuthority.class);
        var drafts = new ProcessDraftService(new ProcessDraftStore(jdbc, SCHEMA), new ProcessDraftCommandReceiptStore(jdbc, SCHEMA),
                new ProcessDraftContentCodec(), Mappers.getMapper(ProcessDraftConverter.class), ver, transaction, environment, releases,
                sealed, new AutomationModelValidator(), new AutomationModelCompiler(),
                new AutomationReleaseStore.DependencyResolver() {
                    @Override
                    public AutomationModelValidator.DependencySnapshotVO resolve(ProcessActor actor, AutomationModelSourceVO model) {
                        return new AutomationModelValidator.DependencySnapshotVO(actor.tenantId(), Map.of(), Map.of(), Set.of(),
                                Map.of("approvers", "a".repeat(64)), Map.of());
                    }

                    @Override
                    public boolean isCurrent(ProcessActor actor, AutomationModelSourceVO model,
                                             AutomationModelValidator.DependencySnapshotVO observed) {
                        return actor.tenantId() == observed.tenantId();
                    }
                });
        var activation = new AutomationActivationService(activations, sealed, releases, Mappers.getMapper(AutomationActivationConverter.class),
                ver, transaction, environment, permission, trust);
        var bindingStore = new ProcessInstanceBindingStore(jdbc, SCHEMA);
        var dependencies = new ProcessExecutionService.AutomationDependenciesVO(activations, sealed, bindingStore,
                Mappers.getMapper(AutomationInstanceConverter.class), ver, environment, permission, trust);
        var execution = new ProcessExecutionService(process, dmn, new ProcessModelValidator(), new GovernedStartPilotProperties(List.of()), null, dependencies);
        fixture.releases = sealed;
        return new ComponentsVO(drafts, activation, execution);
    }

    private record ComponentsVO(ProcessDraftService drafts, AutomationActivationService activation, ProcessExecutionService execution) { }
    private record DatabaseVO(JdbcTemplate owner, String url, String role) { }

    private static final class FixtureAuthority {
        private final JdbcTemplate observer;
        private final java.security.KeyPair key;
        private final Instant keyIssued = Instant.now().truncatedTo(ChronoUnit.MICROS).minusSeconds(30);
        private AutomationReleaseStore releases;

        private FixtureAuthority(JdbcTemplate observer) throws Exception {
            this.observer = observer;
            key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        }

        private AutomationAdmissionProofVO proof(AutomationAdmissionQuery query) {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            Instant now = observer.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
            if (query.getPurpose() == AutomationAdmissionQuery.Purpose.REPLAY_START) {
                return new AutomationAdmissionProofVO(query.sha256(), "replay-permit", "a".repeat(64), now, now.plusSeconds(25),
                        1L, "b".repeat(64), "c".repeat(64), "d".repeat(64), Map.of());
            }
            var material = signed(query, releases.find(query.getActor().tenantId(), query.getReleaseVersion()).orElseThrow());
            return new AutomationAdmissionProofVO(query.sha256(), "start-permit", "a".repeat(64), now, now.plusSeconds(25),
                    material.currentGeneration(), material.envelopeSha256(), material.payloadSha256(),
                    material.dependencyEvidenceSha256(query), Map.of());
        }

        private AutomationReleaseTrustVerifier.TrustObservationVO signed(
                AutomationAdmissionQuery query, AutomationReleaseStore.ImmutableReleaseVO release) {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            try {
                byte[] encoded = key.getPublic().getEncoded();
                String keyId = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(encoded));
                Instant expires = keyIssued.plusSeconds(300);
                var trusted = new AutomationReleaseTrustVerifier.TrustedKeyVO(keyId, release.tenantId(), 1,
                        Base64.getEncoder().encodeToString(encoded), keyIssued.minusSeconds(1), expires);
                var signer = Signature.getInstance("Ed25519");
                signer.initSign(key.getPrivate());
                signer.update(AutomationReleaseTrustVerifier.signingPayload(release, keyId, keyIssued, expires));
                var envelope = new AutomationReleaseTrustVerifier.SignedEnvelopeVO(keyId, keyIssued, expires,
                        Base64.getEncoder().encodeToString(signer.sign()));
                return new AutomationReleaseTrustVerifier.TrustObservationVO(trusted, 1, envelope, release.dependencies(),
                        AutomationReleaseTrustVerifier.payloadSha256(AutomationReleaseTrustVerifier.canonicalPayload(release)));
            } catch (java.security.GeneralSecurityException failure) {
                throw new AssertionError(failure);
            }
        }
    }

    private static DatabaseVO provision() {
        String url = System.getProperty("tianji.process.postgres.test.url", "");
        String role = System.getProperty("tianji.process.postgres.test.runtime-user", "");
        if (!url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]{1,5}/tianji_it_[a-z0-9_]{1,40}")
                || !role.matches("tianji_it_runtime_[0-9a-f]{12}")) {
            throw new IllegalArgumentException("Automation concurrency requires an empty loopback database with a dedicated role");
        }
        var ownerSource = new DriverManagerDataSource(url);
        var properties = new Properties();
        properties.setProperty("connectTimeout", "5");
        properties.setProperty("socketTimeout", "20");
        ownerSource.setConnectionProperties(properties);
        var owner = new JdbcTemplate(ownerSource);
        owner.setQueryTimeout(10);
        assertTrue(Boolean.TRUE.equals(owner.queryForObject("""
                SELECT current_database() LIKE 'tianji_it_%' AND NOT pg_is_in_recovery()
                   AND current_setting('server_encoding')='UTF8' AND current_setting('session_replication_role')='origin'
                """, Boolean.class)));
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM pg_namespace WHERE nspname=?", Integer.class, SCHEMA));
        assertTrue(Boolean.TRUE.equals(owner.queryForObject("""
                SELECT rolcanlogin AND NOT rolsuper AND NOT rolcreaterole AND NOT rolcreatedb
                    AND NOT rolreplication AND NOT rolbypassrls
                    AND NOT has_database_privilege(rolname,current_database(),'CREATE')
                    AND NOT has_schema_privilege(rolname,'public','CREATE')
                FROM pg_roles WHERE rolname=?
                """, Boolean.class, role)));
        assertEquals(0, owner.queryForObject("""
                SELECT count(*) FROM pg_auth_members WHERE member=(SELECT oid FROM pg_roles WHERE rolname=?)
                """, Integer.class, role));
        owner.execute("CREATE SCHEMA " + SCHEMA);
        var flyway = TianjiSqlMigrationRunner.configure().dataSource(ownerSource).schemas(SCHEMA).defaultSchema(SCHEMA)
                .table("tianji_process_schema_history").createSchemas(false).baselineOnMigrate(false)
                .locations("classpath:db/tianji-process").target("14").cleanDisabled(true).load();
        assertEquals(14, flyway.migrate().migrationsExecuted);
        flyway.validate();
        String scoped = url + "?currentSchema=" + SCHEMA;
        try (var installing = context(scoped, System.getProperty("user.name"), true)) {
            assertNotNull(installing.getBean(org.flowable.engine.RepositoryService.class));
        }
        String quoted = "\"" + role + "\"";
        owner.execute("GRANT USAGE ON SCHEMA " + SCHEMA + " TO " + quoted);
        grant(owner, quoted, "SELECT", "tianji_process_schema_history", "tianji_platform_release_activation", "tianji_case_start_provenance");
        grant(owner, quoted, "SELECT,INSERT,UPDATE", "tianji_process_release", "tianji_process_release_definition",
                "tianji_process_command_receipt", "tianji_process_draft", "tianji_process_node_execution", "tianji_process_agent_dispatch",
                "tianji_worker_lease_receipt");
        grant(owner, quoted, "SELECT,INSERT", "tianji_governed_process_start", "tianji_process_automation_release",
                "tianji_process_draft_command", "tianji_process_automation_activation", "tianji_process_instance_binding",
                "tianji_human_task_receipt", "tianji_process_cancel_receipt");
        owner.execute("GRANT UPDATE (created_at) ON " + SCHEMA + ".tianji_process_instance_binding TO " + quoted);
        var nativeTables = owner.queryForList("""
                SELECT tablename FROM pg_catalog.pg_tables WHERE schemaname=? AND tablename LIKE 'act#_%' ESCAPE '#'
                """, String.class, SCHEMA);
        assertTrue(nativeTables.contains("act_re_deployment"));
        for (String table : nativeTables) {
            assertTrue(table.matches("act_[a-z0-9_]+"));
            grant(owner, quoted, "SELECT,INSERT,UPDATE,DELETE", table);
        }
        return new DatabaseVO(owner, scoped, role);
    }

    private static void grant(JdbcTemplate jdbc, String role, String privilege, String... names) {
        for (String name : names) jdbc.execute("GRANT " + privilege + " ON " + SCHEMA + "." + name + " TO " + role);
    }

    private static ConfigurableApplicationContext context(String url, String user, boolean install) {
        return new SpringApplicationBuilder(NativeTestConfiguration.class).web(WebApplicationType.NONE).run(
                "--spring.datasource.url=" + url, "--spring.datasource.username=" + user, "--spring.main.banner-mode=off",
                "--flowable.database-schema-update=" + install, "--egon.cola.component.transactional-outbox.enabled=false");
    }

    public static final class NativeEntryProbe extends AbstractCommandInterceptor {
        private volatile NativeProbeVO observation;

        void observe(String command, CountDownLatch reached) {
            observe(command, reached, null);
        }

        void observe(String command, CountDownLatch reached, CountDownLatch continueNative) {
            observe(command, reached, continueNative, () -> { });
        }

        void observe(String command, CountDownLatch reached, CountDownLatch continueNative, Runnable onEntry) {
            observation = new NativeProbeVO(command, reached, continueNative, onEntry);
        }

        void stop() {
            observation = null;
        }

        @Override
        public <T> T execute(CommandConfig config, Command<T> command, CommandExecutor executor) {
            var active = observation;
            if (active != null && command.getClass().getSimpleName().equals(active.command())) {
                assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                active.onEntry().run();
                active.entered().countDown();
                if (active.proceed() != null) {
                    try {
                        assertTrue(active.proceed().await(8, TimeUnit.SECONDS), "Native fixture command was not released");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                }
            }
            return next.execute(config, command, executor);
        }

        private record NativeProbeVO(String command, CountDownLatch entered, CountDownLatch proceed, Runnable onEntry) { }
    }

    private static final class BoundaryClockJdbcTemplate extends JdbcTemplate {
        private static final String NODE_CLOCK = "SELECT pg_catalog.clock_timestamp()::timestamptz(6)";
        private final ThreadLocal<DeadlineSampleVO> deadline = new ThreadLocal<>();
        private final ThreadLocal<AtomicInteger> samples = new ThreadLocal<>();

        BoundaryClockJdbcTemplate(DataSource source) {
            super(source);
        }

        void atDeadline(DeadlineSampleVO selection, Runnable command) {
            assertNull(deadline.get());
            var observations = new AtomicInteger();
            deadline.set(selection);
            samples.set(observations);
            try {
                command.run();
                assertTrue(observations.get() > 0, "The production node clock must observe the persisted deadline");
            } finally {
                samples.remove();
                deadline.remove();
            }
        }

        @Override
        public <T> T queryForObject(String sql, Class<T> requiredType) {
            var selection = deadline.get();
            if (selection == null || !NODE_CLOCK.equals(sql)) return super.queryForObject(sql, requiredType);

            // Override only this operation's node clock. Use the same transaction connection and the
            // actual persisted PostgreSQL timestamptz rather than guessing when two wall reads will coincide.
            AutomationInstanceGuardCommandInterceptor.requireHeld(OWNER.tenantId(), selection.root());
            assertEquals(OffsetDateTime.class, requiredType);
            T instant = super.queryForObject("""
                    SELECT (node_deadline_at + (?::integer * interval '1 microsecond'))::timestamptz(6)
                    FROM tianji_process.tianji_process_node_execution
                    WHERE tenant_id=? AND instance_id=? AND node_id='approve' AND attempt=1
                    """, requiredType, selection.offsetMicros(), OWNER.tenantId(), selection.root());
            assertEquals(selection.at(), instant);
            samples.get().incrementAndGet();
            return instant;
        }
    }

    public static final class NativeWiring {
        final java.util.concurrent.atomic.AtomicBoolean rejectFixtureCandidate = new java.util.concurrent.atomic.AtomicBoolean();
        ProcessInstanceBindingStore bindings;
        AutomationReleaseStore releases;
        AutomationInstanceGuardCommandInterceptor guard;
        ProcessNodeExecutionStore nodes;
        ProcessNodeLifecycleListener lifecycle;
        BoundaryClockJdbcTemplate clock;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    public static class NativeTestConfiguration {
        @Bean
        NativeEntryProbe nativeEntryProbe() {
            return new NativeEntryProbe();
        }

        @Bean
        NativeWiring nativeWiring() {
            return new NativeWiring();
        }

        @Bean
        org.flowable.spring.boot.EngineConfigurationConfigurer<SpringProcessEngineConfiguration> bootstrap(NativeEntryProbe probe,
                                                                                              NativeWiring wiring) {
            return config -> {
                config.setEnabledJobCategories(List.of("fixture-manual-jobs"));
                var source = ((DataSourceTransactionManager) config.getTransactionManager()).getDataSource();
                var jdbc = new JdbcTemplate(source);
                var bindings = new ProcessInstanceBindingStore(jdbc, SCHEMA);
                var releaseStore = new AutomationReleaseStore(jdbc, SCHEMA);
                AutomationBootstrapBehavior.register(config, () -> new AutomationBootstrapBehavior(bindings, releaseStore));
                var fixtureDirectory = new StaticListableBeanFactory(Map.of("automationHumanCandidateDirectory",
                        (ProcessNodeLifecycleListener.HumanCandidateDirectory) (tenant, ref, hash) ->
                                !wiring.rejectFixtureCandidate.get() && tenant == OWNER.tenantId()
                                        && "approvers".equals(ref) && "a".repeat(64).equals(hash)
                                        ? Optional.of(new ProcessNodeLifecycleListener.HumanCandidatePolicyVO(Set.of("901"), hash))
                                        : Optional.empty()));
                wiring.clock = new BoundaryClockJdbcTemplate(source);
                var nodeStore = new ProcessNodeExecutionStore(wiring.clock, SCHEMA);
                wiring.bindings = bindings;
                wiring.releases = releaseStore;
                wiring.nodes = nodeStore;
                wiring.guard = new AutomationInstanceGuardCommandInterceptor(jdbc, SCHEMA, bindings);
                wiring.lifecycle = new ProcessNodeLifecycleListener(bindings, nodeStore, releaseStore,
                        fixtureDirectory.getBeanProvider(ProcessNodeLifecycleListener.HumanCandidateDirectory.class));
                ProcessNodeLifecycleListener.register(config, () -> wiring.lifecycle);
                config.setCustomPostCommandInterceptors(List.of(wiring.guard, probe));
                AutomationInstanceGuardCommandInterceptor.registerFailedJobHandling(config);
            };
        }
    }
}
