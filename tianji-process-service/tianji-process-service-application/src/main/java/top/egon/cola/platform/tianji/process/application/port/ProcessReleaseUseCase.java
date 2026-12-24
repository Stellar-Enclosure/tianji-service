package top.egon.cola.platform.tianji.process.application.port;

import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;
import top.egon.cola.platform.tianji.process.domain.release.SafeModelXml;
import top.egon.cola.platform.tianji.process.domain.release.ValidatedProcessModel.Type;
import top.egon.cola.platform.tianji.process.domain.release.ValidatedProcessModel.ValueType;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

public interface ProcessReleaseUseCase {
    Pattern VARIABLE_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");
    Set<String> RESERVED_VARIABLES = Set.of("true", "false", "null", "empty", "and", "or", "not", "div", "mod",
            "eq", "ne", "lt", "gt", "le", "ge", "instanceof", "execution", "task", "authenticatedUserId");

    Release publish(ProcessActor actor, String releaseKey, List<ModelResource> resources);
    Release get(ProcessActor actor, String releaseKey);

    public record ModelResource(Type type, String definitionKey, byte[] xml, Map<String, ValueType> inputs) {
        public ModelResource {
            if (type == null || definitionKey == null || xml == null || xml.length == 0
                    || xml.length > SafeModelXml.MAX_BYTES || inputs == null) throw invalid();
            xml = xml.clone();
            inputs = checkedSchema(inputs);
        }
        @Override public byte[] xml() { return xml.clone(); }
    }

    public record Definition(Type type, String definitionKey, String engineDefinitionId, String engineDeploymentId,
                             int engineVersion, String modelSha256, Map<String, ValueType> inputs) {
        public Definition { inputs = Map.copyOf(inputs); }
    }

    public record Release(String releaseKey, String manifestSha256, Instant createdAt, List<Definition> definitions) {
        public Release { definitions = List.copyOf(definitions); }
    }

    static Map<String, ValueType> checkedSchema(Map<String, ValueType> schema) {
        if (schema == null || schema.size() > 16) throw invalid();
        Map<String, ValueType> checked = new TreeMap<>();
        schema.forEach((key, value) -> {
            if (key == null || !VARIABLE_NAME.matcher(key).matches() || RESERVED_VARIABLES.contains(key) || value == null) {
                throw invalid();
            }
            checked.put(key, value);
        });
        return Map.copyOf(checked);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Process release request is invalid");
    }
}
