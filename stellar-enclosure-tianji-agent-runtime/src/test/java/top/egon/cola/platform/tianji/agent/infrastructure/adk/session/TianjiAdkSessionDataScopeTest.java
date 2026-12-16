package top.egon.cola.platform.tianji.agent.infrastructure.adk.session;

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

class TianjiAdkSessionDataScopeTest {

    private static final TrustedAgentActor ACTOR = TrustedAgentActor.verified(
            10L, TrustedAgentActor.SubjectType.USER, "alice", "https://tianquan.stellar.internal/tenants/10");

    private static TianquanMeDataScopeVO actorVo(Long orgId, Long deptId, TianquanCompiledScopeVO runsScope) {
        return new TianquanMeDataScopeVO(
                10L, "test", false, false, 42L, 42L, "alice", "Alice",
                orgId, deptId, List.of(), List.of(), List.of(),
                Set.of("TENANT_USER"), Set.of("tianji"), Set.of("tianji.page.runs"), Set.of(),
                Map.of("tianji.page.runs", runsScope), Map.of());
    }

    @Test
    void insertSessionStampsOrgDeptAndCreateUserId() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        JdbcAdkSessionRepository repo = new JdbcAdkSessionRepository(jdbc, ACTOR, "tianji");

        TianquanCompiledScopeVO selfScope = TianquanCompiledScopeVO.selfScope();
        try (var ignored = TianquanDataScopeContext.openScope(actorVo(100L, 200L, selfScope), selfScope, selfScope, "tianji.page.runs", "")) {
            repo.insertSession("sess-1", "{}", 1);
        }

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(sql.capture(), args.capture());
        assertTrue(sql.getValue().contains("org_id, dept_id, create_user_id"), sql.getValue());
        assertEquals(100L, args.getValue()[8]);
        assertEquals(200L, args.getValue()[9]);
        assertEquals("alice", args.getValue()[10]);
    }

    @Test
    @SuppressWarnings("unchecked")
    void sessionsAndSessionApplyReadPredicateAcrossDeptSelfAndAll() {
        TianquanCompiledScopeVO deptScope = TianquanCompiledScopeVO.of("DEPT_AND_SUB", false, false, List.of(100L), List.of(200L, 202L));
        JdbcTemplate deptJdbc = mock(JdbcTemplate.class);
        when(deptJdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        JdbcAdkSessionRepository deptRepo = new JdbcAdkSessionRepository(deptJdbc, ACTOR, "tianji");
        try (var ignored = TianquanDataScopeContext.openScope(actorVo(100L, 200L, deptScope), deptScope, deptScope, "tianji.page.runs", "")) {
            deptRepo.sessions(20);
            deptRepo.session("sess-1", true);
        }
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(deptJdbc, org.mockito.Mockito.times(2)).query(sqlCaptor.capture(), any(RowMapper.class), any(Object[].class));
        assertTrue(sqlCaptor.getAllValues().get(0).contains("dept_id IN (?, ?)"));
        assertTrue(sqlCaptor.getAllValues().get(1).contains("dept_id IN (?, ?)"));
        assertTrue(sqlCaptor.getAllValues().get(1).endsWith(" FOR UPDATE"));

        TianquanCompiledScopeVO allScope = TianquanCompiledScopeVO.allScope();
        JdbcTemplate allJdbc = mock(JdbcTemplate.class);
        when(allJdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        JdbcAdkSessionRepository allRepo = new JdbcAdkSessionRepository(allJdbc, ACTOR, "tianji");
        try (var ignored = TianquanDataScopeContext.openScope(actorVo(100L, 200L, allScope), allScope, allScope, "tianji.page.runs", "")) {
            allRepo.sessions(20);
        }
        ArgumentCaptor<String> allSql = ArgumentCaptor.forClass(String.class);
        verify(allJdbc).query(allSql.capture(), any(RowMapper.class), any(Object[].class));
        assertFalse(allSql.getValue().contains("dept_id"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteBlocksOutOfScopeSessionAndAllowsInScopeSession() throws Exception {
        TianquanCompiledScopeVO selfScope = TianquanCompiledScopeVO.selfScope();
        TianquanMeDataScopeVO me = actorVo(100L, 200L, selfScope);

        JdbcTemplate blockedJdbc = mock(JdbcTemplate.class);
        when(blockedJdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(inv -> {
            RowMapper<?> mapper = inv.getArgument(1, RowMapper.class);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getLong("org_id")).thenReturn(100L);
            when(rs.getLong("dept_id")).thenReturn(200L);
            when(rs.getString("create_user_id")).thenReturn("bob");
            return List.of(mapper.mapRow(rs, 0));
        });
        JdbcAdkSessionRepository blockedRepo = new JdbcAdkSessionRepository(blockedJdbc, ACTOR, "tianji");
        try (var ignored = TianquanDataScopeContext.openScope(me, selfScope, selfScope, "tianji.page.runs", "")) {
            assertThrows(TianquanDataScopeAccessDeniedException.class, () -> blockedRepo.delete("sess-bob"));
        }
        verify(blockedJdbc, never()).update(anyString(), any(Object[].class));

        JdbcTemplate allowedJdbc = mock(JdbcTemplate.class);
        when(allowedJdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(inv -> {
            RowMapper<?> mapper = inv.getArgument(1, RowMapper.class);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getLong("org_id")).thenReturn(100L);
            when(rs.getLong("dept_id")).thenReturn(200L);
            when(rs.getString("create_user_id")).thenReturn("alice");
            return List.of(mapper.mapRow(rs, 0));
        });
        when(allowedJdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        JdbcAdkSessionRepository allowedRepo = new JdbcAdkSessionRepository(allowedJdbc, ACTOR, "tianji");
        try (var ignored = TianquanDataScopeContext.openScope(me, selfScope, selfScope, "tianji.page.runs", "")) {
            assertEquals(1, allowedRepo.delete("sess-alice"));
        }
    }
}
