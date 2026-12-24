package top.egon.cola.platform.tianji.openapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springdoc.core.configuration.SpringDocConfiguration;
import org.springdoc.core.properties.SpringDocConfigProperties;
import org.springdoc.webmvc.core.configuration.MultipleOpenApiSupportConfiguration;
import org.springdoc.webmvc.core.configuration.SpringDocWebMvcConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import top.egon.cola.component.yuheng.openapi.config.GatewayOpenApiAutoConfiguration;
import top.egon.cola.component.yuheng.openapi.reporting.GatewayOpenApiDocumentGenerator;
import top.egon.cola.component.yuheng.openapi.webmvc.GatewayOpenApiWebMvcAutoConfiguration;
import top.egon.cola.platform.tianji.process.adapter.api.ProcessCurrentPermissionController;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.CurrentEffectivePermissionView;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class TianjiProcessOpenApiPushContractTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class TestMvcConfig {
    }

    @Test
    void generatesOpenApi31DocumentForTianjiProcessGroupInMemory() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        ConfigurationPropertiesAutoConfiguration.class,
                        SpringDocConfiguration.class,
                        SpringDocConfigProperties.class,
                        SpringDocWebMvcConfiguration.class,
                        MultipleOpenApiSupportConfiguration.class,
                        GatewayOpenApiAutoConfiguration.class,
                        GatewayOpenApiWebMvcAutoConfiguration.class
                ))
                .withUserConfiguration(TestMvcConfig.class, ProcessCurrentPermissionController.class)
                .withBean("currentEffectivePermissionView", CurrentEffectivePermissionView.class,
                        () -> mock(CurrentEffectivePermissionView.class))
                .withPropertyValues(
                        "stellar.tianji.process.api.enabled=true",
                        "egon.cola.platform.tianquan.jianshen.enabled=true",
                        "springdoc.api-docs.enabled=true",
                        "springdoc.api-docs.version=OPENAPI_3_1",
                        "egon.cola.component.yuheng.openapi.enabled=true",
                        "egon.cola.component.yuheng.openapi.published-groups[0]=tianji-process",
                        "egon.cola.component.yuheng.openapi.biz-code=xingyuan",
                        "egon.cola.component.yuheng.openapi.application-code=tianji-process-server",
                        "egon.cola.component.yuheng.openapi.env=test",
                        "egon.cola.component.yuheng.openapi.namespace=ziwei-test",
                        "egon.cola.component.yuheng.openapi.artifact-version=0.0.1",
                        "egon.cola.component.yuheng.openapi.build-id=test-build"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    GatewayOpenApiDocumentGenerator generator = context.getBean(GatewayOpenApiDocumentGenerator.class);
                    String raw = generator.generate(List.of("tianji-process")).get("tianji-process");
                    assertThat(raw).isNotBlank();
                    JsonNode root = mapper.readTree(raw);
                    assertThat(root.path("openapi").asText()).startsWith("3.1");
                    assertThat(root.path("x-egon-service").path("applicationCode").asText())
                            .isEqualTo("tianji-process-server");
                    assertThat(root.path("paths").path("/api/tianji/v1/authorization/effective-permissions")
                            .path("get").path("operationId").asText())
                            .isEqualTo("tianji.process.auth.currentPermissions");
                });
    }
}
