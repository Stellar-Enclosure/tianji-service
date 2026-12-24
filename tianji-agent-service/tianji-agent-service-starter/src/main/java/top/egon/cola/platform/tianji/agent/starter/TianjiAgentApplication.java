package top.egon.cola.platform.tianji.agent.starter;



import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;

@SpringBootApplication(exclude = DataSourceAutoConfiguration.class, scanBasePackages = "top.egon.cola.platform.tianji.agent")
@ComponentScan(
        basePackages = "top.egon.cola.platform.tianji.agent",
        excludeFilters = @ComponentScan.Filter(
                type = FilterType.REGEX,
                pattern = "top\\.egon\\.cola\\.platform\\.tianji\\.agent\\.(application\\.(context|run|tool)|infrastructure\\.(autoconfigure|recovery|persistence|memory|adk|si))\\..*"
        )
)
public class TianjiAgentApplication {

    public static void main(String[] args) {
        if (args.length > 0 && "migrate-only".equals(args[0])) {
            TianjiAgentMigrationCli.run(args);
            return;
        }
        SpringApplication.run(TianjiAgentApplication.class, args);
    }
}
