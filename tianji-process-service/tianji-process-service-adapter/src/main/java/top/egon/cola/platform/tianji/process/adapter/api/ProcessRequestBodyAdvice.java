package top.egon.cola.platform.tianji.process.adapter.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.EnumFeature;
import top.egon.cola.platform.tianji.contract.orchestration.EvaluateDecisionCommand;
import top.egon.cola.platform.tianji.contract.orchestration.PublishProcessReleaseCommand;
import top.egon.cola.platform.tianji.contract.orchestration.StartProcessCommand;
import top.egon.cola.platform.tianji.contract.orchestration.AcquireWorkerTaskCommand;
import top.egon.cola.platform.tianji.contract.orchestration.CompleteWorkerTaskCommand;
import top.egon.cola.platform.tianji.contract.orchestration.FailWorkerTaskCommand;
import top.egon.cola.platform.tianji.contract.orchestration.AgentTerminalEvent;
import top.egon.cola.platform.tianji.contract.orchestration.CancelProcessCommand;
import top.egon.cola.platform.tianji.contract.orchestration.RecoverProcessWorkerCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.NodeRetryCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AutomationStartCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.CompleteEngineHumanTaskCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AgentTerminalEventV2;
import top.egon.cola.platform.tianji.contract.orchestration.automation.ProcessTypedJson;
import top.egon.cola.platform.tianji.contract.orchestration.automation.ProcessEventCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.activation.ActivationCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.CreateProcessDraftCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DiscardProcessDraftCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.PublishProcessDraftCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.SaveProcessDraftCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.ValidateProcessDraftQuery;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.BindProcessDefinitionClassificationCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.CreateProcessGroupCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.CreateProcessTypeCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.UpdateProcessGroupCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.UpdateProcessTypeCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.worker.AutomationWorkerAcquireCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.worker.AutomationWorkerCompletionCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.worker.AutomationWorkerFailureCommand;
import top.egon.cola.platform.tianji.process.application.release.draft.ProcessDraftContentCodec;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.Map;
import java.util.regex.Pattern;

/** Applies the same bound to fixed-length and streamed JSON command bodies. */
@ControllerAdvice(basePackageClasses = ProcessController.class)
@ConditionalOnProperty(prefix = "stellar.tianji.process.api", name = "enabled", havingValue = "true")
public final class ProcessRequestBodyAdvice extends RequestBodyAdviceAdapter {
    static final int MAX_BYTES = 9 * 1_048_576;
    static final int MAX_WORKER_BYTES = 256 * 1024;
    static final int MAX_AGENT_RESULT_BYTES = 64 * 1024;
    static final int MAX_AGENT_RESULT_V2_BYTES = 16 * 1024;
    static final int MAX_AGENT_INLINE_RESULT_BYTES = 8 * 1024;
    static final int MAX_PROCESS_CANCEL_BYTES = 4096;
    static final int MAX_PROCESS_WORKER_RECOVERY_BYTES = 8192;
    static final int MAX_DRAFT_SAVE_BYTES = 5 * 1024 * 1024;
    private static final int MAX_DRAFT_COMMAND_BYTES = 4 * 1024;
    private static final int MAX_ACTIVATION_COMMAND_BYTES = 4 * 1024;
    private static final int MAX_AUTOMATION_START_BYTES = 384 * 1024;
    private static final int MAX_ENGINE_TASK_COMPLETION_BYTES = 68 * 1024;
    private static final int MAX_EVENT_BYTES = 68 * 1024;
    private static final int MAX_AUTOMATION_WORKER_ACQUIRE_BYTES = 4 * 1024;
    private static final int MAX_AUTOMATION_WORKER_REPORT_BYTES = 68 * 1024;
    private static final Set<String> WORKER_ACQUIRE_FIELDS = Set.of("capabilityKey", "capabilityVersion");
    private static final Set<String> WORKER_COMPLETE_FIELDS = Set.of("taskId", "activityOccurrenceId", "nodeExecutionRef",
            "leaseToken", "commandId", "effectKey", "businessReceiptId", "output");
    private static final Set<String> WORKER_FAIL_FIELDS = Set.of("taskId", "activityOccurrenceId", "nodeExecutionRef",
            "leaseToken", "commandId", "kind", "errorCode", "businessReceiptId");
    private static final Set<String> ENGINE_TASK_COMPLETION_FIELDS = Set.of("commandId", "expectedVersion", "result");
    private static final Set<String> ACTIVATION_FIELDS = Set.of("releaseVersion", "expectedActivationRevision", "commandId");
    private static final Set<String> EVENT_STRING_FIELDS = Set.of("eventId", "definitionKey", "routeKey", "type", "occurredAt", "correlationKey");
    private static final Set<String> EVENT_FIELDS = Set.of("eventId", "definitionKey", "routeKey", "type", "occurredAt", "correlationKey",
            "routeVersion", "waitToken", "payload");
    private static final Pattern EVENT_INSTANT = Pattern.compile(
            "[0-9]{4}-[0-9]{2}-[0-9]{2}T(?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](?:[.][0-9]{1,6})?Z");
    private static final Set<String> AGENT_FIELDS = Set.of("schemaVersion", "producerId", "eventId", "tenantId",
            "ownerIssuerSha256", "ownerSubjectId", "idempotencyKey", "link", "definitionKey", "definitionVersion",
            "runId", "terminalRevision", "status", "finishedAt", "resultSha256", "sideEffectOutcome");
    private static final Set<String> AGENT_V2_FIELDS = agentV2Fields();
    private static final Set<String> AGENT_INTEGER_FIELDS = Set.of("schemaVersion", "tenantId", "definitionVersion", "terminalRevision");
    private static final Set<String> AGENT_STRING_FIELDS = Set.of("producerId", "eventId", "ownerIssuerSha256", "ownerSubjectId",
            "idempotencyKey", "definitionKey", "runId", "status", "finishedAt", "resultSha256", "sideEffectOutcome");
    private static final Set<String> AGENT_LINK_FIELDS = Set.of("sourceId", "scopeType", "scopeInstanceId", "activityOccurrenceId",
            "definitionContentSha256", "dispatchNotAfter");
    private static final Set<String> AGENT_V2_PROVENANCE_FIELDS = Set.of("nodeExecutionRef", "configurationSha256", "inputSha256", "outputSchemaSha256");
    private static final Set<String> AGENT_ARTIFACT_STRINGS = Set.of("resourceKey", "contentSha256", "mediaType");
    private static final Set<String> AGENT_ARTIFACT_FIELDS = Set.of("resourceKey", "contentSha256", "mediaType", "sizeBytes");
    private static final JsonMapper STRICT_WORKER_JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final JsonMapper STRICT_AGENT_RESULT_JSON = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(8).maxStringLength(4096)
                            .maxNameLength(64).maxNumberLength(20).maxTokenCount(256).build()).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS).disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).build();
    private static final int MAX_NODE_RETRY_BYTES = 8192;
    private static final Set<String> NODE_RETRY_FIELDS = Set.of("commandId", "nodeExecutionRef", "expectedVersion", "reason");
    private static final String BUSINESS_RECEIPT_REF = "businessReceiptRef";
    private static final JsonMapper STRICT_FLAT_PROCESS_JSON = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(2).maxStringLength(4096)
                            .maxNameLength(64).maxNumberLength(20).maxTokenCount(32).build()).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).build();
    private static final JsonMapper STRICT_AUTOMATION_START_JSON = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(16)
                            .maxStringLength(MAX_AUTOMATION_START_BYTES).maxNameLength(MAX_AUTOMATION_START_BYTES)
                            .maxNumberLength(32).maxTokenCount(MAX_AUTOMATION_START_BYTES).build()).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).build();

    @Override
    public boolean supports(MethodParameter parameter, Type type, Class<? extends HttpMessageConverter<?>> converter) {
        return type == PublishProcessReleaseCommand.class || type == StartProcessCommand.class || type == EvaluateDecisionCommand.class
                || workerCommand(type) || type == AgentTerminalEvent.class || agentResultUnion(parameter, type) || type == CancelProcessCommand.class
                || type == RecoverProcessWorkerCommand.class || draftCommand(type) || taxonomyCommand(type)
                || type == ActivationCommand.class
                || type == AutomationStartCommand.class || type == CompleteEngineHumanTaskCommand.class
                || type == NodeRetryCommand.class || type == ProcessEventCommand.class || automationWorkerCommand(type);
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage input, MethodParameter parameter, Type type,
                                           Class<? extends HttpMessageConverter<?>> converter) throws IOException {
        boolean agentUnion = agentResultUnion(parameter, type);
        if (draftCommand(type) || taxonomyCommand(type) || type == ActivationCommand.class || type == AutomationStartCommand.class
                || type == CompleteEngineHumanTaskCommand.class || type == NodeRetryCommand.class
                || type == ProcessEventCommand.class || automationWorkerCommand(type)) {
            var contentType = input.getHeaders().getContentType();
            if (contentType != null && contentType.getCharset() != null
                    && !StandardCharsets.UTF_8.equals(contentType.getCharset())) {
                throw new IllegalArgumentException("Process automation request must use UTF-8");
            }
        }
        int maxBytes = type == SaveProcessDraftCommand.class ? MAX_DRAFT_SAVE_BYTES
                : draftCommand(type) || taxonomyCommand(type) ? MAX_DRAFT_COMMAND_BYTES
                : type == AutomationStartCommand.class ? MAX_AUTOMATION_START_BYTES
                : type == CompleteEngineHumanTaskCommand.class ? MAX_ENGINE_TASK_COMPLETION_BYTES
                : type == ProcessEventCommand.class ? MAX_EVENT_BYTES
                : type == NodeRetryCommand.class ? MAX_NODE_RETRY_BYTES
                : type == AutomationWorkerAcquireCommand.class ? MAX_AUTOMATION_WORKER_ACQUIRE_BYTES
                : automationWorkerCommand(type) ? MAX_AUTOMATION_WORKER_REPORT_BYTES
                : type == ActivationCommand.class ? MAX_ACTIVATION_COMMAND_BYTES
                : type == RecoverProcessWorkerCommand.class ? MAX_PROCESS_WORKER_RECOVERY_BYTES
                : type == CancelProcessCommand.class ? MAX_PROCESS_CANCEL_BYTES
                : type == AgentTerminalEvent.class || agentUnion ? MAX_AGENT_RESULT_BYTES : workerCommand(type) ? MAX_WORKER_BYTES : MAX_BYTES;
        if (input.getHeaders().getContentLength() > maxBytes) throw new TooLarge();
        byte[] body = input.getBody().readNBytes(maxBytes + 1);
        if (body.length > maxBytes) throw new TooLarge();
        if (workerCommand(type)) validateWorkerBody(body, type);
        if (automationWorkerCommand(type)) validateAutomationWorkerBody(body, type);
        if (type == AgentTerminalEvent.class) validateAgentResult(body);
        if (agentUnion) validateAgentResultUnion(body, input.getHeaders());
        if (type == CancelProcessCommand.class) validateProcessCancel(body);
        if (type == RecoverProcessWorkerCommand.class) validateProcessWorkerRecovery(body);
        if (type == CreateProcessDraftCommand.class) ProcessDraftContentCodec.validateCreateWire(body);
        if (type == SaveProcessDraftCommand.class) ProcessDraftContentCodec.validateSaveWire(body);
        if (type == DiscardProcessDraftCommand.class) ProcessDraftContentCodec.validateDiscardWire(body);
        if (type == PublishProcessDraftCommand.class || type == ValidateProcessDraftQuery.class) validatePublicationBody(body, type);
        if (taxonomyCommand(type)) validateTaxonomyBody(body, type);
        if (type == ActivationCommand.class) validateActivationBody(body);
        if (type == AutomationStartCommand.class) validateAutomationStartBody(body);
        if (type == CompleteEngineHumanTaskCommand.class) validateEngineTaskCompletionBody(body);
        if (type == NodeRetryCommand.class) validateNodeRetryBody(body);
        if (type == ProcessEventCommand.class) validateEventBody(body);
        return new HttpInputMessage() {
            @Override public InputStream getBody() { return new ByteArrayInputStream(body); }
            @Override public HttpHeaders getHeaders() { return input.getHeaders(); }
        };
    }

    private static void validateEventBody(byte[] body) {
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            var root = STRICT_AUTOMATION_START_JSON.readTree(json);
            if (root == null || !root.isObject() || !EVENT_FIELDS.equals(Set.copyOf(root.propertyNames()))
                    || EVENT_STRING_FIELDS.stream().anyMatch(field -> !root.path(field).isString())
                    || !EVENT_INSTANT.matcher(root.path("occurredAt").asString()).matches()
                    || !root.path("routeVersion").isIntegralNumber() || !root.path("routeVersion").canConvertToLong()
                    || !root.path("payload").isObject()
                    || !root.path("waitToken").isNull() && !root.path("waitToken").isString()) {
                throw invalidPublicationBody();
            }
        } catch (CharacterCodingException | RuntimeException malformed) {
            throw invalidPublicationBody();
        }
    }

    private static void validateNodeRetryBody(byte[] body) {
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            var root = STRICT_FLAT_PROCESS_JSON.readTree(json);
            if (root == null || !root.isObject()
                    || !root.propertyNames().stream().allMatch(name -> NODE_RETRY_FIELDS.contains(name) || BUSINESS_RECEIPT_REF.equals(name))
                    || NODE_RETRY_FIELDS.stream().anyMatch(name -> !root.path(name).isString())) {
                throw invalidPublicationBody();
            }
            var reason = root.get("reason").asString();
            var receipt = root.get(BUSINESS_RECEIPT_REF);
            if (!safeNodeRetryText(reason, 512)
                    || receipt != null && !receipt.isNull() && (!receipt.isString() || !safeNodeRetryText(receipt.asString(), 255))) {
                throw invalidPublicationBody();
            }
        } catch (CharacterCodingException | RuntimeException malformed) {
            throw invalidPublicationBody();
        }
    }

    private static boolean safeNodeRetryText(String value, int maxLength) {
        return !value.isBlank() && value.length() <= maxLength && value.chars().noneMatch(Character::isISOControl);
    }

    private static boolean workerCommand(Type type) {
        return type == AcquireWorkerTaskCommand.class || type == CompleteWorkerTaskCommand.class || type == FailWorkerTaskCommand.class;
    }

    private static boolean automationWorkerCommand(Type type) {
        return type == AutomationWorkerAcquireCommand.class || type == AutomationWorkerCompletionCommand.class
                || type == AutomationWorkerFailureCommand.class;
    }

    private static void validateAutomationWorkerBody(byte[] body, Type type) {
        Set<String> expected = type == AutomationWorkerAcquireCommand.class ? WORKER_ACQUIRE_FIELDS
                : type == AutomationWorkerCompletionCommand.class ? WORKER_COMPLETE_FIELDS : WORKER_FAIL_FIELDS;
        try {
            var json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            var root = STRICT_AUTOMATION_START_JSON.readTree(json);
            if (root == null || !root.isObject() || !Set.copyOf(root.propertyNames()).equals(expected)) {
                throw invalidWorkerBody();
            }
            for (String name : expected) {
                var field = root.path(name);
                if ("capabilityVersion".equals(name)) {
                    if (!field.isIntegralNumber() || !field.canConvertToLong()
                            || field.longValue() < 1 || field.longValue() > ProcessTypedJson.V2_MAX_WIRE_INTEGER) {
                        throw invalidWorkerBody();
                    }
                } else if ("output".equals(name)) {
                    if (!field.isObject()) throw invalidWorkerBody();
                    validateAutomationWorkerOutput(field);
                } else if (!(type == AutomationWorkerFailureCommand.class && "businessReceiptId".equals(name) && field.isNull())
                        && !field.isString()) {
                    throw invalidWorkerBody();
                }
            }
        } catch (CharacterCodingException | RuntimeException invalid) {
            throw invalidWorkerBody();
        }
    }

    @SuppressWarnings("unchecked")
    private static void validateAutomationWorkerOutput(JsonNode output) {
        var values = (Map<String, Object>) STRICT_AUTOMATION_START_JSON.treeToValue(output, Map.class);
        ProcessTypedJson.validateTypedIntegerLeaves(values);
        ProcessTypedJson.canonicalBytes(values, 64 * 1024);
    }

    private static IllegalArgumentException invalidWorkerBody() {
        return new IllegalArgumentException("Invalid automation Worker request");
    }

    private static boolean draftCommand(Type type) {
        return type == CreateProcessDraftCommand.class || type == SaveProcessDraftCommand.class || type == DiscardProcessDraftCommand.class
                || type == PublishProcessDraftCommand.class || type == ValidateProcessDraftQuery.class;
    }

    private static boolean taxonomyCommand(Type type) {
        return type == CreateProcessGroupCommand.class || type == UpdateProcessGroupCommand.class
                || type == CreateProcessTypeCommand.class || type == UpdateProcessTypeCommand.class
                || type == BindProcessDefinitionClassificationCommand.class;
    }

    private static void validateTaxonomyBody(byte[] body, Type type) {
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            var root = STRICT_FLAT_PROCESS_JSON.readTree(json);
            if (root == null || !root.isObject()) throw invalidPublicationBody();
            Set<String> names = Set.copyOf(root.propertyNames());
            if (type == BindProcessDefinitionClassificationCommand.class) {
                Set<String> required = Set.of("groupCode", "typeCode", "commandId");
                if (!names.equals(required) || required.stream().anyMatch(key -> !root.get(key).isString())) {
                    throw invalidPublicationBody();
                }
                return;
            }
            boolean updating = type == UpdateProcessGroupCommand.class || type == UpdateProcessTypeCommand.class;
            Set<String> required = updating ? Set.of("name", "enabled", "commandId") : Set.of("name", "commandId");
            Set<String> allowed = updating ? Set.of("name", "description", "enabled", "commandId")
                    : Set.of("name", "description", "commandId");
            if (!names.containsAll(required) || !allowed.containsAll(names)
                    || !root.get("name").isString() || !root.get("commandId").isString()
                    || (updating && !root.get("enabled").isBoolean())
                    || (root.has("description") && !root.get("description").isNull() && !root.get("description").isString())) {
                throw invalidPublicationBody();
            }
        } catch (CharacterCodingException | RuntimeException invalid) {
            throw invalidPublicationBody();
        }
    }

    private static void validatePublicationBody(byte[] body, Type type) {
        boolean publishing = type == PublishProcessDraftCommand.class;
        Set<String> fields = publishing
                ? Set.of("draftId", "expectedRevision", "expectedContentSha256", "releaseVersion", "commandId")
                : Set.of("draftId", "expectedRevision", "expectedContentSha256");
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            var root = STRICT_FLAT_PROCESS_JSON.readTree(json);
            if (root == null || !root.isObject() || !Set.copyOf(root.propertyNames()).equals(fields)
                    || !root.get("expectedRevision").isIntegralNumber() || !root.get("expectedRevision").canConvertToLong()) {
                throw invalidPublicationBody();
            }
            for (String field : fields) {
                if (!"expectedRevision".equals(field) && !root.get(field).isString()) throw invalidPublicationBody();
            }
        } catch (CharacterCodingException | RuntimeException invalid) {
            throw invalidPublicationBody();
        }
    }

    private static IllegalArgumentException invalidPublicationBody() {
        return new IllegalArgumentException("Invalid process automation request");
    }

    private static void validateActivationBody(byte[] body) {
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            var root = STRICT_FLAT_PROCESS_JSON.readTree(json);
            if (root == null || !root.isObject() || !Set.copyOf(root.propertyNames()).equals(ACTIVATION_FIELDS)
                    || !root.get("releaseVersion").isString() || !root.get("commandId").isString()) {
                throw invalidActivationBody();
            }
            var revision = root.get("expectedActivationRevision");
            if (!revision.isIntegralNumber() || !revision.canConvertToLong()
                    || revision.longValue() < 0 || revision.longValue() > ProcessTypedJson.V2_MAX_WIRE_INTEGER) {
                throw invalidActivationBody();
            }
        } catch (CharacterCodingException | RuntimeException invalid) {
            throw invalidActivationBody();
        }
    }

    private static IllegalArgumentException invalidActivationBody() {
        return new IllegalArgumentException("Invalid process activation request");
    }

    @SuppressWarnings("unchecked")
    private static void validateAutomationStartBody(byte[] body) {
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            Map<String, Object> wire = STRICT_AUTOMATION_START_JSON.readValue(json, Map.class);
            ProcessTypedJson.startRequestSha256(wire);
            if (((String) wire.get("commandId")).startsWith("evt-v2-")) throw new IllegalArgumentException();
        } catch (CharacterCodingException | RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid process automation START request");
        }
    }

    @SuppressWarnings("unchecked")
    private static void validateEngineTaskCompletionBody(byte[] body) {
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            var wire = STRICT_AUTOMATION_START_JSON.readValue(json, Map.class);
            if (wire == null || !wire.keySet().equals(ENGINE_TASK_COMPLETION_FIELDS)
                    || !(wire.get("commandId") instanceof String command) || !command.matches("[A-Za-z][A-Za-z0-9_.:-]{0,127}")
                    || !(wire.get("expectedVersion") instanceof String version)
                    || version.length() > 128 || version.isBlank() || !version.matches("[^\\p{Cc}]{1,128}")
                    || !(wire.get("result") instanceof Map<?, ?> result)
                    || !new CompleteEngineHumanTaskCommand(command, version, (Map<String, Object>) result).isScalarResultValid()) {
                throw new IllegalArgumentException();
            }
        } catch (CharacterCodingException | RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid automation task completion request");
        }
    }

    private static void validateWorkerBody(byte[] body, Type type) {
        Set<String> expected = type == AcquireWorkerTaskCommand.class ? Set.of("topic", "schemaVersion")
                : type == CompleteWorkerTaskCommand.class ? Set.of("taskId", "activityOccurrenceId", "leaseToken", "businessReceiptId", "output")
                : Set.of("taskId", "activityOccurrenceId", "leaseToken", "kind", "errorCode");
        try {
            var root = STRICT_WORKER_JSON.readTree(body);
            if (root == null || !root.isObject() || !Set.copyOf(root.propertyNames()).equals(expected)) {
                throw new IllegalArgumentException("Worker request is invalid");
            }
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Worker request is invalid");
        }
    }

    private static void validateAgentResult(byte[] body) {
        try {
            validateAgentV1Fields(STRICT_AGENT_RESULT_JSON.readTree(body));
            STRICT_AGENT_RESULT_JSON.readValue(body, AgentTerminalEvent.class);
        } catch (RuntimeException invalid) { throw invalidAgentResult(); }
    }

    private static boolean agentResultUnion(MethodParameter parameter, Type type) {
        return type == JsonNode.class && parameter != null && parameter.getContainingClass() == AgentResultInboxController.class;
    }

    private static void validateAgentResultUnion(byte[] body, HttpHeaders headers) {
        try {
            var root = STRICT_AUTOMATION_START_JSON.readTree(body);
            int version = agentVersion(root);
            if (version == 1) {
                validateAgentResult(body);
                return;
            }
            if (body.length > MAX_AGENT_RESULT_V2_BYTES) throw new TooLarge();
            var contentType = headers.getContentType();
            if (contentType != null && contentType.getCharset() != null && !StandardCharsets.UTF_8.equals(contentType.getCharset())) {
                throw invalidAgentResult();
            }
            String utf8 = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            decodeAgentResult(STRICT_AUTOMATION_START_JSON.readTree(utf8));
        } catch (TooLarge oversized) {
            throw oversized;
        } catch (CharacterCodingException | RuntimeException invalid) {
            throw invalidAgentResult();
        }
    }

    static AgentTerminalRequestVO decodeAgentResult(JsonNode root) {
        try {
            return switch (agentVersion(root)) {
                case 1 -> {
                    validateAgentV1Fields(root);
                    yield new AgentTerminalRequestVO(STRICT_AGENT_RESULT_JSON.treeToValue(root, AgentTerminalEvent.class), null);
                }
                case 2 -> new AgentTerminalRequestVO(null, decodeAgentResultV2(root));
                default -> throw invalidAgentResult();
            };
        } catch (TooLarge oversized) {
            throw oversized;
        } catch (RuntimeException invalid) {
            throw invalidAgentResult();
        }
    }

    private static int agentVersion(JsonNode root) {
        if (root == null || !root.isObject()) throw invalidAgentResult();
        var version = root.path("schemaVersion");
        if (!version.isIntegralNumber() || !version.canConvertToLong()) throw invalidAgentResult();
        long value = version.longValue();
        if (value != 1 && value != 2) throw invalidAgentResult();
        return (int) value;
    }

    private static void validateAgentV1Fields(JsonNode root) {
        if (root == null || !root.isObject()) throw invalidAgentResult();
        var fields = Set.copyOf(root.propertyNames());
        if (!fields.containsAll(AGENT_FIELDS)
                || fields.stream().anyMatch(name -> !AGENT_FIELDS.contains(name) && !"errorCode".equals(name))) throw invalidAgentResult();
        validateAgentCommonFields(root);
        var error = root.get("errorCode");
        if (error != null && !error.isNull() && !error.isString()) throw invalidAgentResult();
    }

    private static JsonNode validateAgentCommonFields(JsonNode root) {
        for (String name : AGENT_INTEGER_FIELDS) {
            var number = root.path(name);
            if (!number.isIntegralNumber() || !number.canConvertToLong()) throw invalidAgentResult();
        }
        strings(root, AGENT_STRING_FIELDS);
        var link = root.path("link");
        if (!link.isObject() || !Set.copyOf(link.propertyNames()).equals(AGENT_LINK_FIELDS)) throw invalidAgentResult();
        strings(link, AGENT_LINK_FIELDS);
        return link;
    }

    private static AgentTerminalEventV2 decodeAgentResultV2(JsonNode root) {
        if (!Set.copyOf(root.propertyNames()).equals(AGENT_V2_FIELDS)) throw invalidAgentResult();
        var link = validateAgentCommonFields(root);
        strings(root, AGENT_V2_PROVENANCE_FIELDS);
        if (!EVENT_INSTANT.matcher(root.path("finishedAt").asString()).matches()
                || !EVENT_INSTANT.matcher(link.path("dispatchNotAfter").asString()).matches()) throw invalidAgentResult();
        var error = root.get("errorCode");
        if (!error.isNull() && !error.isString()) throw invalidAgentResult();
        var artifact = root.get("artifactRef");
        if (!artifact.isNull()) {
            if (!artifact.isObject() || !Set.copyOf(artifact.propertyNames()).equals(AGENT_ARTIFACT_FIELDS)
                    || !artifact.path("sizeBytes").isIntegralNumber() || !artifact.path("sizeBytes").canConvertToLong()) throw invalidAgentResult();
            strings(artifact, AGENT_ARTIFACT_STRINGS);
        }
        var output = root.get("output");
        if (!output.isNull()) {
            if (!output.isObject()) throw invalidAgentResult();
            Object typedOutput = STRICT_AUTOMATION_START_JSON.treeToValue(output, Map.class);
            ProcessTypedJson.validateTypedIntegerLeaves(typedOutput);
            if (ProcessTypedJson.canonicalBytes(typedOutput).length > MAX_AGENT_INLINE_RESULT_BYTES) throw new TooLarge();
        }
        // The record checks terminal shape, immutable output and both identities after exact wire validation.
        var event = STRICT_AUTOMATION_START_JSON.treeToValue(root, AgentTerminalEventV2.class);
        if (ProcessTypedJson.canonicalBytes(event.toWire()).length > MAX_AGENT_RESULT_V2_BYTES) throw new TooLarge();
        return event;
    }

    private static Set<String> agentV2Fields() {
        var fields = new HashSet<>(AGENT_FIELDS);
        fields.addAll(Set.of("nodeExecutionRef", "configurationSha256", "inputSha256", "outputSchemaSha256", "output", "artifactRef", "errorCode"));
        return Set.copyOf(fields);
    }

    record AgentTerminalRequestVO(AgentTerminalEvent v1, AgentTerminalEventV2 v2) {
        AgentTerminalRequestVO {
            if ((v1 == null) == (v2 == null)) throw invalidAgentResult();
        }
    }

    private static void validateProcessCancel(byte[] body) {
        Set<String> fields = Set.of("instanceId", "commandId", "expectedVersion", "reason");
        try {
            var root = STRICT_FLAT_PROCESS_JSON.readTree(body);
            if (root == null || !root.isObject() || !Set.copyOf(root.propertyNames()).equals(fields)) {
                throw invalidProcessCancel();
            }
            strings(root, fields);
            STRICT_FLAT_PROCESS_JSON.readValue(body, CancelProcessCommand.class);
        } catch (RuntimeException invalid) {
            throw invalidProcessCancel();
        }
    }

    private static void validateProcessWorkerRecovery(byte[] body) {
        Set<String> fields = Set.of("instanceId", "jobId", "commandId", "expectedVersion", "reason");
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            var root = STRICT_FLAT_PROCESS_JSON.readTree(json);
            if (root == null || !root.isObject() || !Set.copyOf(root.propertyNames()).equals(fields)) {
                throw invalidProcessWorkerRecovery();
            }
            strings(root, fields);
            STRICT_FLAT_PROCESS_JSON.readValue(json, RecoverProcessWorkerCommand.class);
        } catch (CharacterCodingException | RuntimeException invalid) {
            throw invalidProcessWorkerRecovery();
        }
    }

    private static void strings(JsonNode node, Set<String> names) {
        for (String name : names) if (node.get(name) == null || !node.get(name).isString()) throw invalidAgentResult();
    }
    private static IllegalArgumentException invalidAgentResult() { return new IllegalArgumentException("Agent result event is invalid"); }
    private static IllegalArgumentException invalidProcessCancel() { return new IllegalArgumentException("Process cancellation request is invalid"); }

    private static IllegalArgumentException invalidProcessWorkerRecovery() {
        return new IllegalArgumentException("Process Worker recovery request is invalid");
    }

    static final class TooLarge extends RuntimeException { }
}
