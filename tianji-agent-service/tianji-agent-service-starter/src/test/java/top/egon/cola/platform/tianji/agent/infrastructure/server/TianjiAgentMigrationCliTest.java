package top.egon.cola.platform.tianji.agent.infrastructure.server;


import top.egon.cola.platform.tianji.agent.starter.TianjiAgentMigrationCli;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class TianjiAgentMigrationCliTest {
    @Test
    public void only_the_explicit_migration_invocation_can_reach_database_provisioning() {
        assertDoesNotThrow(() -> TianjiAgentMigrationCli.requireInvocation(new String[] {"migrate-only"}));
        assertThrows(IllegalArgumentException.class, () -> TianjiAgentMigrationCli.run(null));
        assertThrows(IllegalArgumentException.class, () -> TianjiAgentMigrationCli.run(new String[0]));
        assertThrows(IllegalArgumentException.class,
                () -> TianjiAgentMigrationCli.run(new String[] {"migrate-only", "unexpected"}));
    }
}
