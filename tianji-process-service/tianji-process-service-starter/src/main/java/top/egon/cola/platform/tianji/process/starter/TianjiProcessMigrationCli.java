package top.egon.cola.platform.tianji.process.starter;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.experimental.UtilityClass;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.StandardEnvironment;
import top.egon.cola.platform.tianji.worker.TianjiSqlMigrationRunner;

/** Runs native Flowable provisioning and the packaged platform histories without starting an API. */
@Slf4j
@UtilityClass
public class TianjiProcessMigrationCli {
    public static void run(String[] args) {
        requireInvocation(args);
        var environment = new StandardEnvironment();
        var config = new HikariConfig();
        config.setJdbcUrl(environment.getRequiredProperty("spring.datasource.url"));
        config.setUsername(environment.getRequiredProperty("spring.datasource.username"));
        config.setPassword(environment.getRequiredProperty("spring.datasource.password"));
        config.setConnectionInitSql("SET ROLE tianji_owner; SET search_path TO tianji_process, public");
        config.setMaximumPoolSize(2);
        config.setMinimumIdle(0);
        try (var source = new HikariDataSource(config)) {
            // Native platform SQL has no Flowable-table dependency and must own a V1-first history.
            var platform = TianjiSqlMigrationRunner.configure().dataSource(source).schemas("tianji_process").defaultSchema("tianji_process")
                    .createSchemas(false).table("tianji_process_schema_history")
                    .baselineOnMigrate(false).locations("classpath:db/tianji-process").cleanDisabled(true).load();
            platform.migrate();
            platform.validate();
            var outbox = TianjiSqlMigrationRunner.configure().dataSource(source).schemas("tianji_process").defaultSchema("tianji_process")
                    .createSchemas(false).baselineOnMigrate(true).baselineVersion("0")
                    .locations("classpath:db/transactional-outbox/postgresql")
                    .cleanDisabled(true).load();
            outbox.migrate();
            outbox.validate();
        }
        try (var ignored = new SpringApplicationBuilder(FlowableMigrationConfiguration.class)
                .web(WebApplicationType.NONE).run(
                        "--spring.profiles.active=tianji-migration",
                        "--spring.main.web-application-type=none",
                        "--spring.datasource.hikari.connection-init-sql=SET ROLE tianji_owner; SET search_path TO tianji_process, public",
                        "--spring.datasource.hikari.maximum-pool-size=2",
                        "--spring.datasource.hikari.minimum-idle=0",
                        "--flowable.database-schema=tianji_process",
                        "--flowable.database-schema-update=true",
                        "--flowable.async-executor-activate=false",
                        "--flowable.async-history-executor-activate=false",
                        "--flowable.check-process-definitions=false",
                        "--flowable.cmmn.deploy-resources=false",
                        "--flowable.dmn.deploy-resources=false",
                        "--flowable.idm.enabled=false",
                        "--flowable.eventregistry.enabled=false",
                        "--egon.cola.component.transactional-outbox.enabled=false",
                        "--egon.cola.component.id.enabled=false",
                        "--egon.cola.platform.tianquan.shoubing.enabled=false",
                        "--egon.cola.platform.tianquan.jianshen.enabled=false")) {
            log.info("Native Flowable migration completed");
        }
        try (var source = new HikariDataSource(config)) {
            var worker = TianjiSqlMigrationRunner.configure().dataSource(source).schemas("tianji_process").defaultSchema("tianji_process")
                    .createSchemas(false).table("tianji_worker_schema_history")
                    .baselineOnMigrate(true).baselineVersion("0")
                    .locations("classpath:db/tianji-worker").cleanDisabled(true).load();
            worker.migrate();
            worker.validate();
            log.info("Tianji Process, Worker and Outbox migrations completed");
        }
    }

    public static void requireInvocation(String[] args) {
        if (args == null || args.length != 1 || !"migrate-only".equals(args[0])) {
            throw new IllegalArgumentException("USAGE: migrate-only");
        }
    }

    @Configuration("tianjiFlowableMigrationConfiguration")
    @EnableAutoConfiguration
    @Profile("tianji-migration")
    public static class FlowableMigrationConfiguration { }
}
