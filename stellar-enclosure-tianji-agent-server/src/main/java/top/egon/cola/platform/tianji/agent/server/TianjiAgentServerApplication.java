package top.egon.cola.platform.tianji.agent.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;

@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
public class TianjiAgentServerApplication {

    public static void main(String[] args) {
        if (args.length > 0 && "migrate-only".equals(args[0])) {
            TianjiAgentMigrationCli.run(args);
            return;
        }
        SpringApplication.run(TianjiAgentServerApplication.class, args);
    }
}
