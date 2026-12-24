package top.egon.cola.platform.tianji.process.starter;

import jakarta.validation.Validator;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import top.egon.cola.component.common.core.validation.ValidationUtils;

@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class, scanBasePackages = "top.egon.cola.platform.tianji.process")
public class TianjiProcessApplication {

    @Bean("tianjiProcessPrimaryValidationUtils")
    @Primary
    public ValidationUtils tianjiProcessPrimaryValidationUtils(Validator validator) {
        return new ValidationUtils(validator);
    }

    public static void main(String[] args) {
        if (args.length > 0 && "migrate-only".equals(args[0])) {
            TianjiProcessMigrationCli.run(args);
            return;
        }
        SpringApplication.run(TianjiProcessApplication.class, args);
    }
}
