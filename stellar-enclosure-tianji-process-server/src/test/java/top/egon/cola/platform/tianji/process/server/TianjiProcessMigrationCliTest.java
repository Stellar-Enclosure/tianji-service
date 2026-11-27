package top.egon.cola.platform.tianji.process.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TianjiProcessMigrationCliTest {
    @Test
    void only_the_explicit_migration_invocation_can_reach_database_provisioning() {
        assertDoesNotThrow(() -> TianjiProcessMigrationCli.requireInvocation(new String[] {"migrate-only"}));
        assertThrows(IllegalArgumentException.class, () -> TianjiProcessMigrationCli.run(null));
        assertThrows(IllegalArgumentException.class, () -> TianjiProcessMigrationCli.run(new String[0]));
        assertThrows(IllegalArgumentException.class,
                () -> TianjiProcessMigrationCli.run(new String[] {"migrate-only", "unexpected"}));
    }
}
