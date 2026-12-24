package top.egon.cola.platform.tianji.agent.starter;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.experimental.UtilityClass;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.StandardEnvironment;
import top.egon.cola.platform.tianji.agent.infrastructure.persistence.TianjiSqlMigrationRunner;

import java.util.Map;

/** Applies the packaged Agent and JDBC Outbox histories using the deployment migration identity. */
@Slf4j
@UtilityClass
public class TianjiAgentMigrationCli {
    public static void run(String[] args) {
        requireInvocation(args);
        var environment = new StandardEnvironment();
        int dimensions = environment.getRequiredProperty("stellar.tianji.memory.dimensions", Integer.class);
        if (dimensions < 1 || dimensions > 16000) {
            throw new IllegalArgumentException("TIANJI_MEMORY_DIMENSIONS_INVALID");
        }
        var config = new HikariConfig();
        config.setJdbcUrl(environment.getRequiredProperty("spring.datasource.url"));
        config.setUsername(environment.getRequiredProperty("spring.datasource.username"));
        config.setPassword(environment.getRequiredProperty("spring.datasource.password"));
        config.setConnectionInitSql("SET ROLE tianji_owner");
        config.setMaximumPoolSize(2);
        config.setMinimumIdle(0);
        try (var source = new HikariDataSource(config)) {
            var agent = TianjiSqlMigrationRunner.configure().dataSource(source).schemas("tianji_agent").defaultSchema("tianji_agent")
                    .createSchemas(false).locations("classpath:db/tianji-agent")
                    .placeholders(Map.of("tianjiMemoryDimensions", Integer.toString(dimensions)))
                    .cleanDisabled(true).load();
            agent.migrate();
            agent.validate();
            var outbox = TianjiSqlMigrationRunner.configure().dataSource(source).schemas("tianji_agent").defaultSchema("tianji_agent")
                    .createSchemas(false).table("tianji_agent_outbox_schema_history")
                    .baselineOnMigrate(true).baselineVersion("0")
                    .locations("classpath:db/transactional-outbox/postgresql").cleanDisabled(true).load();
            outbox.migrate();
            outbox.validate();
            var memory = TianjiSqlMigrationRunner.configure().dataSource(source).schemas("egon_agent_memory")
                    .defaultSchema("egon_agent_memory").locations("classpath:db/egon-agent-memory")
                    .cleanDisabled(true).load();
            memory.migrate();
            memory.validate();
            log.info("Tianji Agent, Memory and Outbox migrations completed");
        }
    }

    public static void requireInvocation(String[] args) {
        if (args == null || args.length != 1 || !"migrate-only".equals(args[0])) {
            throw new IllegalArgumentException("USAGE: migrate-only");
        }
    }
}
