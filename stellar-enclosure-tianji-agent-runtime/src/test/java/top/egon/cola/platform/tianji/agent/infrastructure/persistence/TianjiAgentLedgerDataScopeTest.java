package top.egon.cola.platform.tianji.agent.infrastructure.persistence;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import top.egon.cola.platform.tianji.agent.domain.TrustedAgentActor;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanCompiledScopeVO;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeAccessDeniedException;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanMeDataScopeVO;

import java.sql.ResultSet;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TianjiAgentLedgerDataScopeTest {

    private static final TrustedAgentActor ACTOR = TrustedAgentActor.verified(
            10L, TrustedAgentActor.SubjectType.USER, "alice", "https://tianquan.stellar.internal/tenants/10");
    private static final Instant NOW = Instant.parse("2026-12-16T00:00:00Z");

    private static TianquanMeDataScopeVO actorVo(Long orgId, Long deptId, TianquanCompiledScopeVO runsScope) {
        return new TianquanMeDataScopeVO(
                10L, "test", false, false, 42L, 42L, "alice", "Alice",
                orgId, deptId, List.of(), List.of(), List.of(),
                Set.of("TENANT_USER"), Set.of("tianji"), Set.of("tianji.page.runs"), Set.of(),
                Map.of("tianji.page.runs", runsScope), Map.of());
    }

    @Test
    void insertDefinitionFamilyAndInsertRunStampDataScopeColumns() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        JdbcAgentLedgerRepository repo = new JdbcAgentLedgerRepository(jdbc, new AgentJsonCodec());

        TianquanCompiledScopeVO deptScope = TianquanCompiledScopeVO.of("DEPT_AND_SUB", false, false, List.of(100L), List.of(200L, 201L));
        TianquanMeDataScopeVO me = actorVo(100L, 200L, deptScope);

        try (var ignored = TianquanDataScopeContext.openScope(me, deptScope, deptScope, "tianji.page.runs", "")) {
            repo.insertDefinitionFamily(ACTOR, "research", NOW);
            repo.insertRun(ACTOR, "run-1", "research", 1L, "idem-1", "a".repeat(64),
                    null, "corr-1", NOW.plusSeconds(60), "{}", 1L, NOW);
        }

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc, org.mockito.Mockito.times(2)).update(sqlCaptor.capture(), argsCaptor.capture());

        String defSql = sqlCaptor.getAllValues().get(0);
        Object[] defArgs = argsCaptor.getAllValues().get(0);
        assertTrue(defSql.contains("org_id, dept_id, create_user_id"), defSql);
        assertEquals(100L, defArgs[2]);
        assertEquals(200L, defArgs[3]);
        assertEquals("alice", defArgs[4]);

        String runSql = sqlCaptor.getAllValues().get(1);
        Object[] runArgs = argsCaptor.getAllValues().get(1);
        assertTrue(runSql.contains("org_id, dept_id, create_user_id"), runSql);
        assertEquals(100L, runArgs[14]);
        assertEquals(200L, runArgs[15]);
        assertEquals("alice", runArgs[16]);
    }

    @Test
    void listAppendsReadPredicatesForDeptAndSubSelfAllAndNoOpWhenUnscoped() {
        TianquanCompiledScopeVO deptScope = TianquanCompiledScopeVO.of("DEPT_AND_SUB", false, false, List.of(100L), List.of(200L, 201L));
        TianquanCompiledScopeVO selfScope = TianquanCompiledScopeVO.selfScope();
        TianquanCompiledScopeVO allScope = TianquanCompiledScopeVO.allScope();

        // 1. DEPT_AND_SUB
        JdbcTemplate deptJdbc = mock(JdbcTemplate.class);
        when(deptJdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        JdbcAgentLedgerRepository deptRepo = new JdbcAgentLedgerRepository(deptJdbc, new AgentJsonCodec());
        try (var ignored = TianquanDataScopeContext.openScope(actorVo(100L, 200L, deptScope), deptScope, deptScope, "tianji.page.runs", "")) {
            deptRepo.list(ACTOR, null, null, 20);
        }
        ArgumentCaptor<String> deptSql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> deptArgs = ArgumentCaptor.forClass(Object[].class);
        verify(deptJdbc).query(deptSql.capture(), any(RowMapper.class), deptArgs.capture());
        assertTrue(deptSql.getValue().contains("dept_id IN (?, ?)"), deptSql.getValue());
        assertTrue(deptSql.getValue().contains("create_user_id"), deptSql.getValue());
        assertTrue(List.of(deptArgs.getValue()).containsAll(List.of(200L, 201L, "alice")));

        // 2. SELF
        JdbcTemplate selfJdbc = mock(JdbcTemplate.class);
        when(selfJdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        JdbcAgentLedgerRepository selfRepo = new JdbcAgentLedgerRepository(selfJdbc, new AgentJsonCodec());
        try (var ignored = TianquanDataScopeContext.openScope(actorVo(100L, 200L, selfScope), selfScope, selfScope, "tianji.page.runs", "")) {
            selfRepo.list(ACTOR, null, null, 20);
        }
        ArgumentCaptor<String> selfSql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> selfArgs = ArgumentCaptor.forClass(Object[].class);
        verify(selfJdbc).query(selfSql.capture(), any(RowMapper.class), selfArgs.capture());
        assertTrue(selfSql.getValue().contains("create_user_id"), selfSql.getValue());
        assertFalse(selfSql.getValue().contains("dept_id IN"), selfSql.getValue());
        assertTrue(List.of(selfArgs.getValue()).contains("alice"));

        // 3. ALL -> no predicate added
        JdbcTemplate allJdbc = mock(JdbcTemplate.class);
        when(allJdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        JdbcAgentLedgerRepository allRepo = new JdbcAgentLedgerRepository(allJdbc, new AgentJsonCodec());
        try (var ignored = TianquanDataScopeContext.openScope(actorVo(100L, 200L, allScope), allScope, allScope, "tianji.page.runs", "")) {
            allRepo.list(ACTOR, null, null, 20);
        }
        ArgumentCaptor<String> allSql = ArgumentCaptor.forClass(String.class);
        verify(allJdbc).query(allSql.capture(), any(RowMapper.class), any(Object[].class));
        assertFalse(allSql.getValue().contains("dept_id"), allSql.getValue());
        assertFalse(allSql.getValue().contains("create_user_id"), allSql.getValue());

        // 4. No active DataScope context (legacy Jianshen) -> clean no-op
        JdbcTemplate legacyJdbc = mock(JdbcTemplate.class);
        when(legacyJdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        JdbcAgentLedgerRepository legacyRepo = new JdbcAgentLedgerRepository(legacyJdbc, new AgentJsonCodec());
        legacyRepo.list(ACTOR, null, null, 20);
        ArgumentCaptor<String> legacySql = ArgumentCaptor.forClass(String.class);
        verify(legacyJdbc).query(legacySql.capture(), any(RowMapper.class), any(Object[].class));
        assertFalse(legacySql.getValue().contains("dept_id"), legacySql.getValue());
        assertFalse(legacySql.getValue().contains("create_user_id"), legacySql.getValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void cancellationWriteGuardBlocksOutOfScopeRowAndAllowsInScopeRow() throws Exception {
        TianquanCompiledScopeVO deptScope = TianquanCompiledScopeVO.of("DEPT_AND_SUB", false, false, List.of(100L), List.of(200L));
        TianquanMeDataScopeVO me = actorVo(100L, 200L, deptScope);

        // Out-of-scope row (org=999, dept=999, create_user_id="bob") -> blocked with 403 exception before UPDATE!
        JdbcTemplate blockedJdbc = mock(JdbcTemplate.class);
        when(blockedJdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0, String.class);
            if (sql.contains("SELECT org_id, dept_id, create_user_id")) {
                RowMapper<?> mapper = inv.getArgument(1, RowMapper.class);
                ResultSet rs = mock(ResultSet.class);
                when(rs.getLong("org_id")).thenReturn(999L);
                when(rs.getLong("dept_id")).thenReturn(999L);
                when(rs.getString("create_user_id")).thenReturn("bob");
                return List.of(mapper.mapRow(rs, 0));
            }
            return List.of();
        });
        JdbcAgentLedgerRepository blockedRepo = new JdbcAgentLedgerRepository(blockedJdbc, new AgentJsonCodec());
        try (var ignored = TianquanDataScopeContext.openScope(me, deptScope, deptScope, "tianji.page.runs", "")) {
            assertThrows(TianquanDataScopeAccessDeniedException.class,
                    () -> blockedRepo.requestRunningCancellation(ACTOR, "run-foreign", 1L));
            assertThrows(TianquanDataScopeAccessDeniedException.class,
                    () -> blockedRepo.runForUpdate(ACTOR, "run-foreign"));
        }
        verify(blockedJdbc, never()).update(anyString(), any(Object[].class));

        // In-scope row (org=100, dept=200, create_user_id="colleague") -> allowed!
        JdbcTemplate allowedJdbc = mock(JdbcTemplate.class);
        when(allowedJdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0, String.class);
            if (sql.contains("SELECT org_id, dept_id, create_user_id")) {
                RowMapper<?> mapper = inv.getArgument(1, RowMapper.class);
                ResultSet rs = mock(ResultSet.class);
                when(rs.getLong("org_id")).thenReturn(100L);
                when(rs.getLong("dept_id")).thenReturn(200L);
                when(rs.getString("create_user_id")).thenReturn("colleague");
                return List.of(mapper.mapRow(rs, 0));
            }
            return List.of();
        });
        JdbcAgentLedgerRepository allowedRepo = new JdbcAgentLedgerRepository(allowedJdbc, new AgentJsonCodec());
        try (var ignored = TianquanDataScopeContext.openScope(me, deptScope, deptScope, "tianji.page.runs", "")) {
            allowedRepo.requestRunningCancellation(ACTOR, "run-dept", 1L);
        }
        ArgumentCaptor<String> executedSqls = ArgumentCaptor.forClass(String.class);
        verify(allowedJdbc, org.mockito.Mockito.times(2)).query(executedSqls.capture(), any(RowMapper.class), any(Object[].class));
        assertTrue(executedSqls.getAllValues().get(1).contains("UPDATE tianji_agent.agent_run"));
    }
}
