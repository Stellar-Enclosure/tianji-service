package top.egon.cola.platform.tianji.process.infrastructure.integration.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import top.egon.cola.platform.tianji.contract.orchestration.automation.ProcessSchemaVO;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TianjiLiveAgentNodeBridgeTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void mapsJsonAndTextAgentAnswerToClosedProcessOutputSchema() {
        ProcessSchemaVO schema = ProcessSchemaVO.fromWire(Map.of(
                "type", "object",
                "additionalProperties", false,
                "properties", Map.of(
                        "answer", Map.of("type", "string", "maxLength", 200),
                        "approved", Map.of("type", "boolean"),
                        "severity", Map.of("type", "integer", "minimum", 1, "maximum", 5)
                ),
                "required", List.of("answer", "approved", "severity")
        ));

        Map<String, Object> mapped = TianjiLiveAgentNodeBridge.mapOutputToSchema(
                schema,
                "分析完成：{\"answer\":\"建议回滚发布\",\"approved\":false,\"severity\":4}",
                Map.of("answer", "fallback"),
                objectMapper
        );

        assertThat(mapped).containsEntry("answer", "建议回滚发布");
        assertThat(mapped).containsEntry("approved", false);
        assertThat(mapped).containsEntry("severity", 4L);
    }

    @Test
    void mapsEmptyObjectSchemaToEmptyMap() {
        ProcessSchemaVO empty = ProcessSchemaVO.fromWire(Map.of(
                "type", "object",
                "additionalProperties", false,
                "properties", Map.of(),
                "required", List.of()
        ));

        Map<String, Object> mapped = TianjiLiveAgentNodeBridge.mapOutputToSchema(
                empty, "任意回答", Map.of("answer", "任意回答"), objectMapper);

        assertThat(mapped).isEmpty();
    }
}
