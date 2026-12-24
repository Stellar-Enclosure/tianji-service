package top.egon.cola.platform.tianji.process.infrastructure.release;



import top.egon.cola.platform.tianji.process.domain.release.ValidatedProcessModel;
import top.egon.cola.platform.tianji.process.domain.release.SafeModelXml;
import org.flowable.bpmn.converter.BpmnXMLConverter;
import org.flowable.bpmn.model.BoundaryEvent;
import org.flowable.bpmn.model.ErrorEventDefinition;
import org.flowable.bpmn.model.EventGateway;
import org.flowable.bpmn.model.IntermediateCatchEvent;
import org.flowable.bpmn.model.MessageEventDefinition;
import org.flowable.bpmn.model.TimerEventDefinition;
import org.flowable.engine.runtime.ExternalWorkerCompletionBuilder;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static top.egon.cola.platform.tianji.process.domain.release.ValidatedProcessModel.ValueType.INTEGER;
import static top.egon.cola.platform.tianji.process.domain.release.ValidatedProcessModel.ValueType.STRING;
import static top.egon.cola.platform.tianji.process.domain.release.ValidatedProcessModel.ValueType.BOOLEAN;

public class ProcessModelValidatorTest {
    private final ProcessModelValidator validator = new ProcessModelValidator();

    @Test
    public void preserves_the_legacy_worker_artifact_and_rejects_reserved_v2_native_input() throws Exception {
        byte[] original = fixture("worker-mapping.bpmn20.xml");
        var model = validator.validateBpmn(original, "workerMapping");
        assertArrayEquals(original, model.xml());
        assertEquals("919512377f5410336915d1bf95ba2855eb08478e1bec3eb12253159958ccc157",
                java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(model.xml())));
        assertEquals("riskCheck", model.workerTasks().get("worker").topic());

        String xml = new String(original, StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(
                xml.replace("riskCheck:1", "tianji-v2:worker:" + "a".repeat(64))), "workerMapping"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(
                xml.replace("flowable:type=\"external-worker\"",
                        "flowable:class=\"top.egon.cola.platform.tianji.ProcessBootstrap\"")), "workerMapping"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(
                xml + "<!--" + "x".repeat(SafeModelXml.MAX_BYTES) + "-->"), "workerMapping"));
    }

    @Test
    public void worker_business_error_symbols_and_fixture_are_present() {
        assertAll(
                () -> assertDoesNotThrow(() -> ValidatedProcessModel.class.getDeclaredMethod("workerBusinessErrors")),
                () -> assertDoesNotThrow(() -> Class.forName(ValidatedProcessModel.class.getName() + "$WorkerBusinessError")),
                () -> assertNotNull(ProcessModelValidatorTest.class.getResource(
                        "/fixtures/worker-business-error.bpmn20.xml")),
                () -> assertDoesNotThrow(() -> ExternalWorkerCompletionBuilder.class.getMethod(
                        "bpmnError", String.class))
        );
    }

    @Test
    public void fixed_worker_business_error_is_graph_derived_immutable_and_converter_safe() throws Exception {
        byte[] xml = fixture("worker-business-error.bpmn20.xml");
        var model = assertDoesNotThrow(() -> validator.validateBpmn(xml, "workerBusinessError"));
        assertEquals(Map.of("worker", new ValidatedProcessModel.WorkerBusinessError(
                "businessError", "ORDER_REJECTED", "workerRejected", "rejectionReview")),
                model.workerBusinessErrors());
        assertThrows(UnsupportedOperationException.class, () -> model.workerBusinessErrors().clear());
        assertTrue(validator.validateBpmn(fixture("baseline.bpmn20.xml"), "baseline")
                .workerBusinessErrors().isEmpty());
        assertTrue(validator.validateBpmn(fixture("worker-mapping.bpmn20.xml"), "workerMapping")
                .workerBusinessErrors().isEmpty());
        assertTrue(validator.validateBpmn(fixture("agent-dispatch-wait.bpmn20.xml"), "agentDispatch")
                .workerBusinessErrors().isEmpty());
        assertTrue(validator.validateDmn(fixture("baseline.dmn"), "baselineDecision")
                .workerBusinessErrors().isEmpty());
        assertTrue(new ValidatedProcessModel(ValidatedProcessModel.Type.BPMN, "legacy", new byte[] {1},
                Map.of(), Map.of(), java.util.List.of()).workerBusinessErrors().isEmpty());

        var nativeModel = new BpmnXMLConverter().convertToBpmnModel(
                () -> new ByteArrayInputStream(xml), true, true);
        assertEquals("ORDER_REJECTED", nativeModel.getErrors().get("businessError"));
        var boundary = assertInstanceOf(BoundaryEvent.class,
                nativeModel.getMainProcess().getFlowElement("workerRejected"));
        var definition = assertInstanceOf(ErrorEventDefinition.class,
                boundary.getEventDefinitions().getFirst());
        // Flowable 8 normalizes an ErrorEventDefinition boundary to false internally; the validated XML still requires literal true.
        assertFalse(boundary.isCancelActivity());
        assertEquals("worker", boundary.getAttachedToRefId());
        assertEquals("businessError", definition.getErrorCode());
        assertEquals(1, boundary.getOutgoingFlows().size());
        assertEquals("rejectionReview", boundary.getOutgoingFlows().getFirst().getTargetRef());
    }

    @Test
    public void worker_business_error_profile_rejects_dynamic_ambiguous_and_nonordinary_models() throws Exception {
        String xml = new String(fixture("worker-business-error.bpmn20.xml"), StandardCharsets.UTF_8);
        var invalidModels = new java.util.LinkedHashMap<String, String>();
        invalidModels.put("missing-error-code", xml.replace(" errorCode=\"ORDER_REJECTED\"", ""));
        invalidModels.put("missing-error-id", xml.replace("<error id=\"businessError\"", "<error"));
        invalidModels.put("lowercase-error-code", xml.replace("ORDER_REJECTED", "order_rejected"));
        invalidModels.put("oversized-error-code", xml.replace("ORDER_REJECTED", "A".repeat(65)));
        invalidModels.put("dynamic-error-code", xml.replace("ORDER_REJECTED", "${route}"));
        invalidModels.put("extra-error-attribute", xml.replace("<error id=\"businessError\"",
                "<error name=\"unsafe\" id=\"businessError\""));
        invalidModels.put("missing-error-ref", xml.replace("errorRef=\"businessError\"", ""));
        invalidModels.put("unknown-error-ref", xml.replace("errorRef=\"businessError\"", "errorRef=\"missingError\""));
        invalidModels.put("unused-error", xml.replace("    <process id=\"workerBusinessError\"",
                "    <error id=\"unusedError\" errorCode=\"UNUSED\"/>\n    <process id=\"workerBusinessError\""));
        invalidModels.put("multiple-error-definitions", xml.replace("<errorEventDefinition errorRef=\"businessError\"/>",
                "<errorEventDefinition errorRef=\"businessError\"/><errorEventDefinition errorRef=\"businessError\"/>"));
        invalidModels.put("second-boundary-on-worker", xml.replace(
                "        <sequenceFlow id=\"toRejectionReview\"", """
                        <boundaryEvent id="workerRejectedAgain" attachedToRef="worker" cancelActivity="true">
                            <errorEventDefinition errorRef="businessError"/>
                        </boundaryEvent>
                        <sequenceFlow id="toSecondRejection" sourceRef="workerRejectedAgain" targetRef="rejectionReviewAgain"/>
                        <userTask id="rejectionReviewAgain"/>
                        <sequenceFlow id="toSecondRejectionEnd" sourceRef="rejectionReviewAgain" targetRef="rejectionEndAgain"/>
                        <endEvent id="rejectionEndAgain"/>
                        <sequenceFlow id="toRejectionReview"""));
        invalidModels.put("noninterrupting-boundary", xml.replace("cancelActivity=\"true\"", "cancelActivity=\"false\""));
        invalidModels.put("boundary-without-outgoing", xml.replace(
                "        <sequenceFlow id=\"toRejectionReview\" sourceRef=\"workerRejected\" targetRef=\"rejectionReview\"/>\n", ""));
        invalidModels.put("boundary-with-two-outgoing", xml.replace(
                "        <sequenceFlow id=\"toRejectionReview\" sourceRef=\"workerRejected\" targetRef=\"rejectionReview\"/>",
                "        <sequenceFlow id=\"toRejectionReview\" sourceRef=\"workerRejected\" targetRef=\"rejectionReview\"/>\n"
                        + "        <sequenceFlow id=\"toOtherRejection\" sourceRef=\"workerRejected\" targetRef=\"end\"/>"));
        invalidModels.put("explicit-boundary-incoming", xml.replace("        <boundaryEvent id=\"workerRejected\"",
                "        <sequenceFlow id=\"explicitBoundaryIncoming\" sourceRef=\"start\" targetRef=\"workerRejected\"/>\n"
                        + "        <boundaryEvent id=\"workerRejected\""));
        invalidModels.put("cyclic-error-path", xml.replace("sourceRef=\"rejectionReview\" targetRef=\"rejectionEnd\"",
                "sourceRef=\"rejectionReview\" targetRef=\"rejectionReview\""));
        invalidModels.put("human-task-attachment", xml.replace("attachedToRef=\"worker\"", "attachedToRef=\"review\""));
        invalidModels.put("compensate-definition", xml.replace("<errorEventDefinition errorRef=\"businessError\"/>",
                "<compensateEventDefinition/>"));
        invalidModels.put("subprocess", xml.replace("<userTask id=\"review\"/>", "<subProcess id=\"review\"/>"));
        for (var invalid : invalidModels.entrySet()) {
            assertNotEquals(xml, invalid.getValue(), invalid.getKey());
            assertThrows(IllegalArgumentException.class,
                    () -> validator.validateBpmn(bytes(invalid.getValue()), "workerBusinessError"), invalid.getKey());
        }

        String agent = new String(fixture("agent-dispatch-wait.bpmn20.xml"), StandardCharsets.UTF_8);
        String agentWithError = addBusinessError(agent);
        assertNotEquals(agent, agentWithError, "agent-message-worker");
        assertThrows(IllegalArgumentException.class,
                () -> validator.validateBpmn(bytes(agentWithError), "agentDispatch"), "agent-message-worker");
        String linkedCase = new String(fixture("formal-case-linked.bpmn20.xml"), StandardCharsets.UTF_8);
        String caseWithError = addBusinessError(linkedCase)
                .replace("attachedToRef=\"worker\"", "attachedToRef=\"caseSource\"");
        assertNotEquals(linkedCase, caseWithError, "case-source-attachment");
        assertThrows(IllegalArgumentException.class,
                () -> validator.validateBpmn(bytes(caseWithError), "linkedProcess"), "case-source-attachment");
    }

    @Test
    public void derives_exact_plain_migration_timer() {
        var released = validator.validateBpmn(bytes(plainMigrationTimerXml()), "migrationTimer");
        assertEquals(new ProcessModelValidator.PlainMigrationTimerVO("wait", Duration.ofSeconds(1)),
                validator.plainMigrationTimer(released).orElse(null));
    }

    @Test
    public void rejects_nonplain_migration_timer_models() throws Exception {
        var taskThenTimer = validator.validateBpmn(fixture("baseline.bpmn20.xml"), "baseline");
        var linkedCase = validator.validateBpmn(fixture("formal-case-linked.bpmn20.xml"), "linkedProcess");
        var linkedAgent = validator.validateBpmn(fixture("agent-dispatch-wait.bpmn20.xml"), "agentDispatch");
        var humanBoundary = validator.validateBpmn(fixture("governed-human-task-timer.bpmn20.xml"), "timedHumanReview");
        String fractional = plainMigrationTimerXml().replace("PT1S", "PT1.5S");
        String nonCanonical = plainMigrationTimerXml().replace("PT1S", "P1D");
        var fractionalTimer = validator.validateBpmn(bytes(fractional), "migrationTimer");
        var nonCanonicalTimer = validator.validateBpmn(bytes(nonCanonical), "migrationTimer");

        for (var model : List.of(taskThenTimer, linkedCase, linkedAgent, humanBoundary,
                fractionalTimer, nonCanonicalTimer)) {
            assertTrue(validator.plainMigrationTimer(model).isEmpty(), model.definitionKey());
        }
        assertEquals(Map.of("wait", Duration.ofSeconds(1)), taskThenTimer.timerWaits());
        assertEquals(Map.of("wait", Duration.ofMillis(1500)), fractionalTimer.timerWaits());
        assertEquals(Map.of("wait", Duration.ofDays(1)), nonCanonicalTimer.timerWaits());
    }

    private static String plainMigrationTimerXml() {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL" targetNamespace="https://stellar-enclosure.example/test">
                    <process id="migrationTimer" name="Migration timer" isExecutable="true">
                        <startEvent id="start"/>
                        <sequenceFlow id="toTimer" sourceRef="start" targetRef="wait"/>
                        <intermediateCatchEvent id="wait">
                            <timerEventDefinition><timeDuration>PT1S</timeDuration></timerEventDefinition>
                        </intermediateCatchEvent>
                        <sequenceFlow id="toEnd" sourceRef="wait" targetRef="end"/>
                        <endEvent id="end"/>
                    </process>
                </definitions>
                """;
    }

    @Test
    public void released_timer_wait_metadata_covers_every_supported_timer_without_changing_older_models() throws Exception {
        var standalone = validator.validateBpmn(fixture("baseline.bpmn20.xml"), "baseline");
        var agent = validator.validateBpmn(fixture("agent-dispatch-wait.bpmn20.xml"), "agentDispatch");
        var linkedCase = validator.validateBpmn(fixture("formal-case-linked.bpmn20.xml"), "linkedProcess");
        var boundary = validator.validateBpmn(fixture("governed-human-task-timer.bpmn20.xml"), "timedHumanReview");
        var cmmn = new ValidatedProcessModel(ValidatedProcessModel.Type.CMMN, "legacyCase", new byte[] {1},
                Map.of(), Map.of(), java.util.List.of());
        var dmn = validator.validateDmn(fixture("baseline.dmn"), "baselineDecision");
        var legacy = new ValidatedProcessModel(ValidatedProcessModel.Type.BPMN, "legacy", new byte[] {1},
                Map.of(), Map.of(), java.util.List.of());

        assertAll(
                () -> assertEquals(Map.of("wait", Duration.ofSeconds(1)), standalone.timerWaits()),
                () -> assertEquals(Map.of("waitTimeout", Duration.ofMinutes(5)), agent.timerWaits()),
                () -> assertEquals(Map.of("waitCaseTimeout", Duration.ofMinutes(5)), linkedCase.timerWaits()),
                () -> assertEquals(Map.of("reviewTimeout", Duration.ofMinutes(5)), boundary.timerWaits()),
                () -> assertEquals(Map.of("reviewTimeout", new ValidatedProcessModel.HumanTaskTimer("review", Duration.ofMinutes(5))),
                        boundary.humanTaskTimers()),
                () -> assertThrows(UnsupportedOperationException.class, () -> standalone.timerWaits().clear()),
                () -> assertTrue(cmmn.timerWaits().isEmpty()),
                () -> assertTrue(dmn.timerWaits().isEmpty()),
                () -> assertTrue(legacy.timerWaits().isEmpty())
        );
    }

    @Test
    public void literal_case_source_after_a_committed_native_wait_is_a_supported_closed_bpmn_profile() throws Exception {
        byte[] xml = fixture("formal-case-linked.bpmn20.xml");
        assertDoesNotThrow(() -> SafeModelXml.parse(xml, true));
        assertDoesNotThrow(() -> validator.validateBpmn(xml, "linkedProcess"));
    }

    @Test
    public void case_source_wait_metadata_is_graph_derived_immutable_and_separate_from_agent_waits() throws Exception {
        var model = assertDoesNotThrow(() -> validator.validateBpmn(fixture("formal-case-linked.bpmn20.xml"), "linkedProcess"));
        assertEquals(Map.of("caseSource", new ValidatedProcessModel.CaseSource("governedCase", "waitCaseResult", "TianjiCaseCompletedV1", "waitCaseTimeout", Duration.ofMinutes(5))), model.caseSources());
        assertTrue(model.messageWaits().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> model.caseSources().clear());
        byte[] copied = model.xml(); copied[0] = 0; assertNotEquals(0, model.xml()[0]);
        assertTrue(validator.validateBpmn(fixture("agent-dispatch-wait.bpmn20.xml"), "agentDispatch").caseSources().isEmpty());
    }

    @Test
    public void case_sources_accept_a_timer_barrier_and_the_actual_agent_failure_route_without_an_immediate_human_task() throws Exception {
        String linked = new String(fixture("formal-case-linked.bpmn20.xml"), StandardCharsets.UTF_8);
        String human = linked.substring(linked.indexOf("        <userTask id=\"beforeCase\""), linked.indexOf("        <sequenceFlow id=\"toCaseSource\""));
        String timer = linked.replace(human, "        <intermediateCatchEvent id=\"beforeCase\"><timerEventDefinition><timeDuration>PT1S</timeDuration></timerEventDefinition></intermediateCatchEvent>\n");
        assertDoesNotThrow(() -> validator.validateBpmn(bytes(timer), "linkedProcess"));
        String agent = new String(fixture("agent-dispatch-wait.bpmn20.xml"), StandardCharsets.UTF_8);
        String caseBody = linked.substring(linked.indexOf("        <serviceTask id=\"caseSource\""), linked.indexOf("    </process>"));
        agent = agent.replace("    <message id=\"agentFinished\"", "    <message id=\"caseFinished\" name=\"TianjiCaseCompletedV1\"/>\n    <message id=\"agentFinished\"")
                .replace("targetRef=\"failureReview\"", "targetRef=\"caseSource\"")
                .replace("        <userTask id=\"failureReview\"/>\n", "")
                .replace("        <sequenceFlow id=\"toFailureEnd\" sourceRef=\"failureReview\" targetRef=\"failureEnd\"/>\n", "")
                .replace("        <endEvent id=\"failureEnd\"/>\n", "")
                .replace("    </process>", caseBody + "    </process>");
        String failureRoute = agent;
        var parsed = assertDoesNotThrow(() -> validator.validateBpmn(bytes(failureRoute), "agentDispatch"));
        assertEquals("governedCase", parsed.caseSources().get("caseSource").caseDefinitionKey());
        assertEquals("worker", parsed.messageWaits().get("waitResult").workerElementId());
        assertFalse(parsed.humanTasks().containsKey("failureReview"));
        validator.validateWorkerBindings(parsed, Map.of("amount", INTEGER), null);
    }

    @Test
    public void case_source_grammar_rejects_inline_start_bypass_callbacks_versions_and_ambiguous_waits() throws Exception {
        String xml = new String(fixture("formal-case-linked.bpmn20.xml"), StandardCharsets.UTF_8);
        String barrier = xml.substring(xml.indexOf("        <sequenceFlow id=\"toBeforeCase\""), xml.indexOf("        <serviceTask id=\"caseSource\""));
        String inline = xml.replace(barrier, "        <sequenceFlow id=\"inline\" sourceRef=\"start\" targetRef=\"caseSource\"/>\n");
        String bypass = xml.replace("<sequenceFlow id=\"toBeforeCase\" sourceRef=\"start\" targetRef=\"beforeCase\"/>",
                "<sequenceFlow id=\"toBeforeCase\" sourceRef=\"start\" targetRef=\"barrierFork\"/><parallelGateway id=\"barrierFork\"/><sequenceFlow id=\"waitBranch\" sourceRef=\"barrierFork\" targetRef=\"beforeCase\"/><sequenceFlow id=\"bypass\" sourceRef=\"barrierFork\" targetRef=\"barrierMerge\"/>")
                .replace("<sequenceFlow id=\"toCaseSource\" sourceRef=\"beforeCase\" targetRef=\"caseSource\"/>",
                        "<sequenceFlow id=\"toCaseSource\" sourceRef=\"beforeCase\" targetRef=\"barrierMerge\"/><parallelGateway id=\"barrierMerge\"/><sequenceFlow id=\"afterMerge\" sourceRef=\"barrierMerge\" targetRef=\"caseSource\"/>");
        for (String invalid : java.util.List.of(inline, bypass,
                xml.replace("flowable:caseDefinitionKey=\"governedCase\"", "flowable:caseDefinitionKey=\"${caseKey}\""),
                xml.replace("flowable:caseDefinitionKey=\"governedCase\"", ""),
                xml.replace("flowable:caseDefinitionKey=\"governedCase\"", "flowable:caseDefinitionKey=\"governedCase\" flowable:caseDefinitionVersion=\"1\""),
                xml.replace("flowable:caseDefinitionKey=\"governedCase\"", "flowable:caseDefinitionKey=\"governedCase\" flowable:callbackType=\"process\""),
                xml.replace("flowable:caseDefinitionKey=\"governedCase\"", "flowable:caseDefinitionKey=\"governedCase\" flowable:inheritVariables=\"true\""),
                xml.replace("flowable:caseDefinitionKey=\"governedCase\"", "flowable:caseDefinitionKey=\"governedCase\" flowable:async=\"true\""),
                xml.replace("<intermediateCatchEvent id=\"waitCaseResult\">", "<intermediateCatchEvent id=\"waitCaseResult\" xmlns:tianji=\"urn:stellar-enclosure:tianji:worker:1\" tianji:workerRef=\"caseSource\">"),
                xml.replace("<messageEventDefinition messageRef=\"caseFinished\"/>", "<timerEventDefinition><timeDuration>PT1S</timeDuration></timerEventDefinition>"),
                xml.replace("targetRef=\"caseSource\"", "targetRef=\"caseResultGateway\""))) {
            assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(invalid), "linkedProcess"));
        }
    }

    @Test
    public void public_cmmn_validation_returns_the_existing_closed_immutable_metadata() throws Exception {
        var model = validator.validateCmmn(fixture("governed-case.cmmn"), "governedCase");
        assertNotNull(model);
        assertEquals("governedCase", model.definitionKey());
        assertEquals(java.util.Set.of("primary", "supplemental", "milestone"), model.planItems().keySet());
        assertEquals(java.util.Set.of("7", "8", "9"), model.operatorRoleIds());
        assertThrows(IllegalArgumentException.class, () -> validator.validateCmmn(fixture("formal-case.cmmn"), "formalCase"));
    }

    @Test
    public void previously_persisted_wait_models_without_status_projection_remain_readable() throws Exception {
        var previous = validator.validateBpmn(fixture("agent-dispatch-wait-v1.bpmn20.xml"), "agentDispatch");
        assertNull(previous.messageWaits().get("waitResult").statusVariable());
        assertTrue(previous.routeConditions().isEmpty());
        validator.validateWorkerBindings(previous, Map.of("amount", INTEGER), null);
    }

    @Test
    public void fixed_flowable_converter_retains_the_literal_subscription_and_competing_timer() throws Exception {
        byte[] xml = fixture("agent-dispatch-wait.bpmn20.xml");
        var nativeModel = new BpmnXMLConverter().convertToBpmnModel(
                () -> new ByteArrayInputStream(xml), true, true);
        var process = nativeModel.getMainProcess();
        assertInstanceOf(EventGateway.class, process.getFlowElement("resultGateway"));
        var message = assertInstanceOf(IntermediateCatchEvent.class, process.getFlowElement("waitResult"));
        var definition = assertInstanceOf(MessageEventDefinition.class, message.getEventDefinitions().getFirst());
        assertEquals("TianjiAgentFinishedV1", nativeModel.getMessage(definition.getMessageRef()).getName());
        assertNull(definition.getMessageExpression());
        var timer = assertInstanceOf(IntermediateCatchEvent.class, process.getFlowElement("waitTimeout"));
        var timerDefinition = assertInstanceOf(TimerEventDefinition.class, timer.getEventDefinitions().getFirst());
        assertEquals("PT5M", timerDefinition.getTimeDuration());
    }

    @Test
    public void message_waits_bind_one_worker_to_a_literal_message_and_a_competing_bounded_timer() throws Exception {
        String xml = new String(fixture("agent-dispatch-wait.bpmn20.xml"), StandardCharsets.UTF_8);
        var model = validator.validateBpmn(bytes(xml), "agentDispatch");
        assertEquals(Map.of("waitResult", new ValidatedProcessModel.MessageWait("TianjiAgentFinishedV1", "worker", "waitTimeout",
                Duration.ofMinutes(5), "agentStatus")), model.messageWaits());
        validator.validateWorkerBindings(model, Map.of("amount", INTEGER), null);
        assertThrows(IllegalArgumentException.class, () -> validator.validateWorkerBindings(model, Map.of("amount", INTEGER, "agentStatus", STRING), null));
        var overwriting = validator.validateBpmn(bytes(xml.replace("statusVariable=\"agentStatus\"", "statusVariable=\"agentRunId\"")
                .replace("agentStatus ==", "agentRunId ==")), "agentDispatch");
        assertThrows(IllegalArgumentException.class, () -> validator.validateWorkerBindings(overwriting, Map.of("amount", INTEGER), null));
        assertEquals(java.util.List.of(new ValidatedProcessModel.RouteCondition("agentStatus", STRING, "'COMPLETED'")), model.routeConditions());
        assertThrows(UnsupportedOperationException.class, () -> model.messageWaits().clear());
        for (String unsafe : new String[] {
                xml.replace("name=\"TianjiAgentFinishedV1\"", "name=\"${execution.tenantId}\""),
                xml.replace("messageRef=\"agentFinished\"", "messageRef=\"other:agentFinished\""),
                xml.replace("messageRef=\"agentFinished\"", "messageRef=\"missing\""),
                xml.replace("tianji:workerRef=\"worker\"", "tianji:workerRef=\"review\""),
                xml.replace("tianji:workerRef=\"worker\"", ""),
                xml.replace("tianji:statusVariable=\"agentStatus\"", "tianji:statusVariable=\"execution\""),
                xml.replace("tianji:statusVariable=\"agentStatus\"", ""),
                xml.replace("agentStatus == 'COMPLETED'", "agentStatus == 'QUEUED'"),
                xml.replace("agentStatus == 'COMPLETED'", "amount == 10"),
                xml.replace("agentStatus == 'COMPLETED'", "agentStatus.class == 'COMPLETED'"),
                xml.replace("<eventBasedGateway id=\"resultGateway\"/>", "<parallelGateway id=\"resultGateway\"/>"),
                xml.replace("targetRef=\"worker\"", "targetRef=\"resultGateway\""),
                xml.replace("<timerEventDefinition><timeDuration>PT5M</timeDuration></timerEventDefinition>",
                        "<messageEventDefinition messageRef=\"agentFinished\"/>"),
                xml.replace("<messageEventDefinition messageRef=\"agentFinished\"/>",
                        "<messageEventDefinition messageRef=\"agentFinished\" flowable:messageExpression=\"evil\"/>"),
                xml.replace("<message id=\"agentFinished\"", "<message id=\"unused\" name=\"Unused\"/><message id=\"agentFinished\""),
                xml.replace("PT5M", "PT0.01S"), xml.replace("PT5M", "${timeout}"),
                xml.replace("<messageEventDefinition messageRef=\"agentFinished\"/>",
                        "<messageEventDefinition messageRef=\"agentFinished\"/><timerEventDefinition><timeDuration>PT5M</timeDuration></timerEventDefinition>")
        }) assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(unsafe), "agentDispatch"));
    }

    @Test
    public void accepts_packaged_bpmn_and_dmn_and_retains_only_defensive_copies() throws Exception {
        byte[] bpmn = fixture("baseline.bpmn20.xml");
        byte[] expected = bpmn.clone();
        ValidatedProcessModel model = validator.validateBpmn(bpmn, "baseline");
        assertEquals(ValidatedProcessModel.Type.BPMN, model.type());
        assertEquals("baseline", model.definitionKey());
        bpmn[0] = 'x';
        byte[] returned = model.xml();
        returned[0] = 'y';
        assertArrayEquals(expected, model.xml());

        ValidatedProcessModel decision = validator.validateDmn(fixture("baseline.dmn"), "baselineDecision");
        assertEquals(ValidatedProcessModel.Type.DMN, decision.type());
        assertEquals(Map.of("amount", INTEGER), decision.inputs());
        assertEquals(Map.of("route", STRING), decision.outputs());
        assertEquals(java.util.List.of("row:1", "row:2"), decision.ruleIds());
        String identified = new String(fixture("baseline.dmn"), StandardCharsets.UTF_8).replaceFirst("<rule>", "<rule id='approved'>");
        assertEquals(java.util.List.of("approved", "row:2"), validator.validateDmn(bytes(identified), "baselineDecision").ruleIds());
        assertThrows(UnsupportedOperationException.class, () -> decision.inputs().put("other", STRING));
    }

    @Test
    public void rejects_external_entities_encodings_unknown_schema_and_unbounded_input() throws Exception {
        String xml = new String(fixture("baseline.bpmn20.xml"), StandardCharsets.UTF_8);
        String xxe = xml.replace("<definitions", "<!DOCTYPE definitions [<!ENTITY steal SYSTEM 'file:///etc/passwd'>]><definitions")
                .replace("name=\"Baseline\"", "name=\"&steal;\"");
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> validator.validateBpmn(bytes(xxe), "baseline"));
        assertFalse(failure.toString().contains("passwd"));
        assertNull(failure.getCause());
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(
                xml.replace("encoding=\"UTF-8\"", "encoding=\"ISO-8859-1\"")), "baseline"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(
                xml.replace("http://www.omg.org/spec/BPMN/20100524/MODEL", "https://wrong.example/model")), "baseline"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(new byte[SafeModelXml.MAX_BYTES + 1], "baseline"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(new byte[] {(byte) 0xc3, 0x28}, "baseline"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes("<a>".repeat(25) + "</a>".repeat(25)), "baseline"));
    }

    @Test
    public void rejects_bpmn_scripts_class_loading_dynamic_names_and_unsafe_graphs() throws Exception {
        String xml = new String(fixture("baseline.bpmn20.xml"), StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(xml.replace(
                "<userTask id=\"review\" name=\"Review\"/>", "<scriptTask id=\"review\"><script>1</script></scriptTask>")), "baseline"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(xml.replace(
                "<userTask id=\"review\" name=\"Review\"/>", "<serviceTask id=\"review\" implementation=\"java.lang.Runtime\"/>")), "baseline"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(xml.replace(
                "name=\"Review\"", "name=\"&#36;{modelProbe.touch()}\"")), "baseline"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(xml.replace(
                "targetRef=\"end\"", "targetRef=\"review\"")), "baseline"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(xml.replace(
                "targetRef=\"end\"", "targetRef=\"missing\"")), "baseline"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(xml.replace(
                "id=\"toEnd\"", "id=\"toReview\"")), "baseline"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(xml.replace("PT1S", "PT0.1S")), "baseline"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(xml), "another-key"));
    }

    @Test
    public void accepts_a_bounded_parallel_graph_but_rejects_excessive_execution_paths() {
        assertEquals("parallel", validator.validateBpmn(branching(1), "parallel").definitionKey());
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(branching(9), "parallel"));
    }

    @Test
    public void validates_release_bound_decision_and_rejects_unsafe_routing_expressions() throws Exception {
        String xml = new String(fixture("approval-routing.bpmn20.xml"), StandardCharsets.UTF_8);
        var process = validator.validateBpmn(bytes(xml), "approvalRouting");
        var decision = validator.validateDmn(fixture("baseline.dmn"), "baselineDecision");
        assertEquals(Map.of("decide", "baselineDecision"), process.decisionTasks());
        validator.validateDecisionBinding(process, Map.of("amount", INTEGER), decision);
        assertThrows(IllegalArgumentException.class, () -> validator.validateDecisionBinding(process, Map.of("amount", STRING), decision));
        assertThrows(IllegalArgumentException.class, () -> validator.validateDecisionBinding(process, Map.of("amount", INTEGER, "route", STRING), decision));
        var wrongRoute = validator.validateBpmn(bytes(xml.replace("route == 'review'", "amount == 10")), "approvalRouting");
        assertThrows(IllegalArgumentException.class, () -> validator.validateDecisionBinding(wrongRoute, Map.of("amount", INTEGER), decision));

        for (String unsafe : new String[] {"route.class == 'review'", "route == 'review' || true", "execution.getVariable('route') == 'review'",
                "route == 'review' ? true : false"}) {
            assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(xml.replace("route == 'review'", unsafe)), "approvalRouting"));
        }
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(xml.replace("default=\"toStandard\"", "default=\"missing\"")), "approvalRouting"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(xml.replace("flowable:type=\"dmn\"", "flowable:type=\"http\"")), "approvalRouting"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(xml.replace("decisionTableReferenceKey", "fallbackToDefaultTenant")), "approvalRouting"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(xml.replace("baselineDecision", "${tenant}")), "approvalRouting"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(xml.replace("targetRef=\"decide\"", "targetRef=\"routing\"")), "approvalRouting"));
    }

    @Test
    public void validates_explicit_worker_mappings_and_rejects_implicit_or_dynamic_access() throws Exception {
        String xml = new String(fixture("worker-mapping.bpmn20.xml"), StandardCharsets.UTF_8);
        var process = validator.validateBpmn(bytes(xml), "workerMapping");
        var worker = process.workerTasks().get("worker");
        assertEquals("riskCheck", worker.topic());
        assertEquals("1", worker.schemaVersion());
        assertEquals(ValidatedProcessModel.WorkerEffect.TRANSACTIONAL_RECEIPT, worker.effectSafety());
        assertEquals(java.util.List.of(new ValidatedProcessModel.WorkerParameter("amount", "requestedAmount", INTEGER)), worker.inputs());
        assertEquals(java.util.List.of(new ValidatedProcessModel.WorkerParameter("approved", "approved", BOOLEAN)), worker.outputs());
        validator.validateWorkerBindings(process, Map.of("amount", INTEGER), null);
        assertThrows(IllegalArgumentException.class, () -> validator.validateWorkerBindings(process, Map.of("amount", STRING), null));
        assertThrows(IllegalArgumentException.class, () -> validator.validateWorkerBindings(process, Map.of("amount", INTEGER, "approved", BOOLEAN), null));
        assertThrows(UnsupportedOperationException.class, () -> worker.inputs().clear());

        for (String invalid : new String[] {
                xml.replace("flowable:doNotIncludeVariables=\"true\"", ""),
                xml.replace("flowable:topic=\"riskCheck:1\"", "flowable:topic=\"${execution.tenantId}\""),
                xml.replace("flowable:topic=\"riskCheck:1\"", "flowable:topic=\"riskCheck:2\""),
                xml.replace("tianji:schemaVersion=\"1\"", ""),
                xml.replace("tianji:effectSafety=\"TRANSACTIONAL_RECEIPT\"", ""),
                xml.replace("source=\"amount\"", "sourceExpression=\"${amount}\""),
                xml.replace("target=\"requestedAmount\"", "target=\"execution\""),
                xml.replace("tianji:type=\"INTEGER\"", "tianji:type=\"OBJECT\""),
                xml.replace("tianji:type=\"BOOLEAN\"", ""),
                xml.replace("flowable:type=\"external-worker\"", "flowable:type=\"external\""),
                xml.replace("<flowable:externalWorkerOutParameter", "<flowable:field name=\"unknown\"/><flowable:externalWorkerOutParameter")
        }) {
            assertThrows(IllegalArgumentException.class, () -> validator.validateBpmn(bytes(invalid), "workerMapping"));
        }
    }

    @Test
    public void rejects_dmn_expression_injection_and_rule_shape_mismatches() throws Exception {
        String xml = new String(fixture("baseline.dmn"), StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> validator.validateDmn(bytes(xml.replace(
                "<text>amount</text>", "<text>amount.class</text>")), "baselineDecision"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateDmn(bytes(xml.replace(
                "<text>'standard'</text>", "<text>#{modelProbe.touch()}</text>")), "baselineDecision"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateDmn(bytes(xml.replace(
                "&lt;= 10", "&lt;= 10 or modelProbe.touch()")), "baselineDecision"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateDmn(bytes(xml.replace(
                "<text>amount</text>", "<text>am<!-- fragment -->ount</text>")), "baselineDecision"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateDmn(bytes(xml.replace(
                "hitPolicy=\"FIRST\"", "hitPolicy=\"COLLECT\"")), "baselineDecision"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateDmn(bytes(xml.replace(
                "<outputEntry id=\"review\"><text>'review'</text></outputEntry>", "")), "baselineDecision"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateDmn(bytes(xml.replace(
                "typeRef=\"number\"", "typeRef=\"object\"")), "baselineDecision"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateDmn(bytes(xml.replace(
                "&lt;= 10", "&lt;= 10.01")), "baselineDecision"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateDmn(bytes(xml.replace(
                "typeRef=\"number\"", "typeRef=\"string\"").replace("&lt;= 10", "'fn_now'")
                .replace("&gt; 10", "'ordinary'")), "baselineDecision"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateDmn(bytes(xml), "another-key"));
    }

    private static byte[] fixture(String name) throws Exception {
        try (var input = ProcessModelValidatorTest.class.getResourceAsStream("/fixtures/" + name)) {
            assertNotNull(input);
            return input.readAllBytes();
        }
    }

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    private static String addBusinessError(String xml) {
        return xml.replace("    <process ", "    <error id=\"businessError\" errorCode=\"ORDER_REJECTED\"/>\n    <process ")
                .replace("    </process>", """
                        <boundaryEvent id="workerRejected" attachedToRef="worker" cancelActivity="true">
                            <errorEventDefinition errorRef="businessError"/>
                        </boundaryEvent>
                        <sequenceFlow id="toBusinessRejection" sourceRef="workerRejected" targetRef="businessRejectionReview"/>
                        <userTask id="businessRejectionReview"/>
                        <sequenceFlow id="toBusinessRejectionEnd" sourceRef="businessRejectionReview" targetRef="businessRejectionEnd"/>
                        <endEvent id="businessRejectionEnd"/>
                    </process>""");
    }

    private static byte[] branching(int levels) {
        StringBuilder nodes = new StringBuilder("<startEvent id='start'/><endEvent id='end'/>");
        StringBuilder flows = new StringBuilder();
        String previous = "start";
        int sequence = 0;
        for (int i = 0; i < levels; i++) {
            String split = "split" + i, join = "join" + i, left = "left" + i, right = "right" + i;
            nodes.append("<parallelGateway id='").append(split).append("'/><parallelGateway id='").append(join)
                    .append("'/><userTask id='").append(left).append("'/><userTask id='").append(right).append("'/>");
            flows.append(flow(sequence++, previous, split)).append(flow(sequence++, split, left))
                    .append(flow(sequence++, split, right)).append(flow(sequence++, left, join)).append(flow(sequence++, right, join));
            previous = join;
        }
        flows.append(flow(sequence, previous, "end"));
        return bytes("<definitions xmlns='http://www.omg.org/spec/BPMN/20100524/MODEL' targetNamespace='urn:test'>"
                + "<process id='parallel' isExecutable='true'>" + nodes + flows + "</process></definitions>");
    }

    private static String flow(int id, String source, String target) {
        return "<sequenceFlow id='flow" + id + "' sourceRef='" + source + "' targetRef='" + target + "'/>";
    }
}
