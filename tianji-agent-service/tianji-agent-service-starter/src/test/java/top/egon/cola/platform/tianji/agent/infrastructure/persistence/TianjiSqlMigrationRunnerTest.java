package top.egon.cola.platform.tianji.agent.infrastructure.persistence;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TianjiSqlMigrationRunnerTest {
    @Test
    void checksum_matches_agent_and_memory_verifiers_for_all_packaged_migrations() throws Exception {
        for (String script : List.of(
                "V1__create_agent_ledger.sql",
                "V6__add_execution_grant_evidence.sql",
                "V10__add_memory_facts_and_index.sql",
                "V13__add_tool_execution_journal.sql",
                "V17__add_runtime_safety_receipts.sql",
                "V19__add_datascope_columns.sql")) {
            try (InputStream stream = getClass().getResourceAsStream("/db/tianji-agent/" + script)) {
                assertNotNull(stream, script);
                String raw = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                int runnerChecksum = TianjiSqlMigrationRunner.calculateChecksum(raw);
                assertEquals(AgentStorageVerifier.checksum(script), runnerChecksum, script);
                assertEquals(MemoryStorageVerifier.checksum(raw), runnerChecksum, script);
                assertFalse(TianjiSqlMigrationRunner.splitSqlStatements(raw).isEmpty(), script);
            }
        }
    }

    @Test
    void sql_splitter_handles_dollar_quotes_strings_identifiers_and_nested_comments() {
        String sql = """
                -- header comment; ignored
                /* outer /* nested; comment */ still outer; */
                CREATE TABLE "semi;table" (
                    id bigint PRIMARY KEY,
                    note text DEFAULT 'a; ''b''; c'
                );
                DO $$
                BEGIN
                    PERFORM 1;
                    IF true THEN
                        RAISE NOTICE 'inside; dollar; block';
                    END IF;
                END
                $$;
                CREATE FUNCTION f() RETURNS int LANGUAGE sql AS $fn$
                    SELECT 1;
                $fn$;
                -- trailing comment only;
                """;
        List<String> statements = TianjiSqlMigrationRunner.splitSqlStatements(sql);
        assertEquals(3, statements.size());
        assertTrue(statements.get(0).contains("CREATE TABLE \"semi;table\""));
        assertTrue(statements.get(1).startsWith("DO $$"));
        assertTrue(statements.get(2).startsWith("CREATE FUNCTION f()"));
    }

    @Test
    void version_ordering_is_numeric_across_multi_digit_and_dotted_versions() {
        assertTrue(TianjiSqlMigrationRunner.compareVersions("0", "1") < 0);
        assertTrue(TianjiSqlMigrationRunner.compareVersions("2", "10") < 0);
        assertTrue(TianjiSqlMigrationRunner.compareVersions("9", "17") < 0);
        assertEquals(0, TianjiSqlMigrationRunner.compareVersions("1.0", "1"));
        assertTrue(TianjiSqlMigrationRunner.compareVersions("20260910.001", "20260913.001") < 0);
    }
}
