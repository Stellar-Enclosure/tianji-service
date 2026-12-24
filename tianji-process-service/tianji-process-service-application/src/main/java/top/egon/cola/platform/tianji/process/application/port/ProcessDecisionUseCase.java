package top.egon.cola.platform.tianji.process.application.port;

import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public interface ProcessDecisionUseCase {
    Result evaluate(ProcessActor actor, EvaluateCommand command);

    public record EvaluateCommand(String releaseKey, String decisionKey, String requestId, String correlationId,
                                  Map<String, Object> inputs) {
        public EvaluateCommand {
            if (releaseKey == null || !releaseKey.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
                    || decisionKey == null || !decisionKey.matches("[A-Za-z_][A-Za-z0-9_.-]{0,127}")
                    || requestId == null || !requestId.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")
                    || correlationId == null || !correlationId.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}") || inputs == null) throw invalid();
            try { inputs = Map.copyOf(inputs); }
            catch (RuntimeException failure) { throw invalid(); }
        }
    }

    public record Result(String executionId, String releaseKey, String decisionKey, String correlationId,
                         Instant submittedAt, List<Map<String, Object>> outputs, List<String> matchedRuleIds) {
        public Result {
            outputs = outputs.stream().map(Map::copyOf).toList();
            matchedRuleIds = List.copyOf(matchedRuleIds);
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Decision evaluation request is invalid");
    }
}
