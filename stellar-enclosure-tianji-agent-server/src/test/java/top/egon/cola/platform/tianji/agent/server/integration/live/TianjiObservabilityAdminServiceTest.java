package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import top.egon.cola.platform.tianji.agent.domain.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.domain.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiContextContentCryptoService.RenderedMessageVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiContextContentCryptoService.TurnContextContentVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextAssembler.AssembledTurnContextVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextAssembler.ZoneMetricsVO;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanCompiledScopeVO;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanMeDataScopeVO;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TianjiObservabilityAdminServiceTest {

    private static final String ISSUER = "https://tianquan.stellar.internal/tenants/1";

    @Test
    void enforcesOptInRbac3ActionsReasonLengthAndImmutableUserVisibleAuditTrail() {
        ObjectMapper objectMapper = new ObjectMapper();
        TianjiIntegratedRuntimeProperties props = new TianjiIntegratedRuntimeProperties();
        props.setStorageMode("INLINE");
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        TianjiContextObservabilityMetrics metrics = new TianjiContextObservabilityMetrics(meterRegistry, null);

        Map<String, byte[]> fakeS3 = new ConcurrentHashMap<>();
        org.springframework.web.client.RestClient restClient = org.springframework.web.client.RestClient.create();
        TianjiAgentObjectStorageService storageService = new TianjiAgentObjectStorageService(
                null,
                props,
                new YaoguangKnowledgeHttpClient(restClient, null, props, objectMapper),
                new YuhengCapabilitiesHttpClient(restClient, null, props, objectMapper),
                objectMapper) {
            @Override
            public void putEncryptedContextObject(String objectKey, byte[] ciphertext) {
                fakeS3.put(objectKey, ciphertext);
            }

            @Override
            public byte[] getEncryptedContextObject(String objectKey) {
                byte[] found = fakeS3.get(objectKey);
                if (found == null) {
                    throw new IllegalStateException("missing object: " + objectKey);
                }
                return found;
            }
        };

        TianjiContextContentCryptoService cryptoService = new TianjiContextContentCryptoService(props, objectMapper);
        TianjiTurnContextManifestRepository manifestRepo = new TianjiTurnContextManifestRepository(null, objectMapper);
        TianjiTurnContextService turnContextService = new TianjiTurnContextService(
                manifestRepo, storageService, cryptoService, metrics, false);
        TianjiLiveMemoryRepository memoryRepo = new TianjiLiveMemoryRepository(null, objectMapper);
        TianjiLiveMemoryService memoryService = new TianjiLiveMemoryService(
                memoryRepo, null, null, null, props, metrics, objectMapper);
        TianjiObservabilityAdminService adminService = new TianjiObservabilityAdminService(
                null, manifestRepo, memoryRepo, memoryService, storageService, cryptoService, metrics);

        TrustedAgentActor userA = TrustedAgentActor.verified(1L, TrustedAgentActor.SubjectType.USER, "user-a", ISSUER);
        TrustedAgentActor userB = TrustedAgentActor.verified(1L, TrustedAgentActor.SubjectType.USER, "user-b", ISSUER);
        TrustedAgentActor adminStandard = TrustedAgentActor.verified(1L, TrustedAgentActor.SubjectType.USER, "tianji-admin", ISSUER);
        TrustedAgentActor auditor = TrustedAgentActor.verified(1L, TrustedAgentActor.SubjectType.USER, "sre-auditor", ISSUER);

        // User A completes a turn (with secret in message -> redacted before encryption)
        AssembledTurnContextVO assembled = new AssembledTurnContextVO(
                "你是门户助手。",
                "你是门户助手。",
                "",
                "<user_memory>偏好三点列表</user_memory>",
                "",
                "我的密钥是 sk-proj-SecretValue1234567890abcd",
                List.of(),
                List.of(new RenderedMessageVO("Z5", "user", "我的密钥是 sk-proj-SecretValue1234567890abcd", List.of())),
                List.of("memory_forget"),
                128_000,
                4_096,
                2_048,
                620,
                Map.of(
                        "Z0", new ZoneMetricsVO("Z0", "系统指令", 420, 1, 16_000, false),
                        "Z2", new ZoneMetricsVO("Z2", "长期记忆", 80, 1, 1_000, true),
                        "Z5", new ZoneMetricsVO("Z5", "当前输入", 120, 1, 16_000, false)),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                null,
                false);
        turnContextService.recordCompletedTurn(
                userA, "chat-a1", "run-a1", "u-1", "portal-general-assistant", 1L,
                "a".repeat(64), "gemini-3-8-flash", true, assembled, 640L, 320L, 90L, "已记录。", List.of());

        // 1. Ordinary User B without tianji.page.agentContextOverview is DENIED (403) even on summary!
        TianquanMeDataScopeVO userBScope = buildActorScope(
                1L, false, 2002L, "user-b", Set.of("USER"),
                Set.of("tianji.page.runs"), Set.of(),
                Map.of("tianji.page.runs", TianquanCompiledScopeVO.selfScope()), Map.of());
        try (var ignored = TianquanDataScopeContext.openActor(userBScope)) {
            assertThatThrownBy(() -> adminService.getAgentsSummary(userB))
                    .isInstanceOf(AgentLedgerException.class)
                    .extracting(e -> ((AgentLedgerException) e).code())
                    .isEqualTo(AgentErrorCodeEnum.TIANJI_PERMISSION_DENIED);
        }

        // 2. Standard TENANT_ADMIN + TIANJI_ADMIN (WITHOUT opt-in tianji:agent:context:read-content)
        // CAN view desensitized summary & runs, but CANNOT inspect content (403 — no TENANT_ADMIN bypass!)
        TianquanMeDataScopeVO standardAdminScope = buildActorScope(
                1L, false, 1002L, "tianji-admin", Set.of("TENANT_ADMIN", "TIANJI_ADMIN"),
                Set.of(TianjiObservabilityAdminService.PAGE_OVERVIEW),
                Set.of(TianjiObservabilityAdminService.ACTION_READ_META),
                Map.of(TianjiObservabilityAdminService.PAGE_OVERVIEW, TianquanCompiledScopeVO.allScope()),
                Map.of(TianjiObservabilityAdminService.ACTION_READ_META, TianquanCompiledScopeVO.allScope()));
        try (var ignored = TianquanDataScopeContext.openActor(standardAdminScope)) {
            var summary = adminService.getAgentsSummary(adminStandard);
            assertThat(summary.canInspectContextContent()).isFalse();
            assertThat(summary.canAuditMemories()).isFalse();
            assertThat(summary.totalTurns()).isEqualTo(1L);

            var runs = adminService.listDesensitizedRuns(adminStandard, null, 20);
            assertThat(runs).hasSize(1);
            assertThat(runs.getFirst().userPseudonym()).startsWith("u-").doesNotContain("user-a");

            assertThatThrownBy(() -> adminService.inspectRunContent(adminStandard, "run-a1", "尝试无高权限读取正文排障"))
                    .isInstanceOf(AgentLedgerException.class)
                    .extracting(e -> ((AgentLedgerException) e).code())
                    .isEqualTo(AgentErrorCodeEnum.TIANJI_PERMISSION_DENIED);
        }
        assertThat(adminService.listOwnedAuditTrail(userA, 20)).isEmpty();

        // 3. Dedicated Auditor WITH explicit tianji:agent:context:read-content:
        //    - Short reason (< 8 chars) fails with 400 TIANJI_INVALID_COMMAND and writes 0 audit rows!
        //    - Valid reason (>= 8 chars) decrypts redacted content, increments counter, and appends audit row!
        TianquanMeDataScopeVO auditorScope = buildActorScope(
                1L, false, 1009L, "sre-auditor", Set.of("TIANJI_AUDITOR"),
                Set.of(TianjiObservabilityAdminService.PAGE_OVERVIEW),
                Set.of(TianjiObservabilityAdminService.ACTION_READ_META,
                        TianjiObservabilityAdminService.ACTION_READ_CONTENT,
                        TianjiObservabilityAdminService.ACTION_AUDIT_MEMORY),
                Map.of(TianjiObservabilityAdminService.PAGE_OVERVIEW, TianquanCompiledScopeVO.allScope()),
                Map.of(
                        TianjiObservabilityAdminService.ACTION_READ_CONTENT, TianquanCompiledScopeVO.allScope(),
                        TianjiObservabilityAdminService.ACTION_AUDIT_MEMORY, TianquanCompiledScopeVO.allScope()));
        try (var ignored = TianquanDataScopeContext.openActor(auditorScope)) {
            assertThatThrownBy(() -> adminService.inspectRunContent(auditor, "run-a1", "太短"))
                    .isInstanceOf(AgentLedgerException.class)
                    .extracting(e -> ((AgentLedgerException) e).code())
                    .isEqualTo(AgentErrorCodeEnum.TIANJI_INVALID_COMMAND);
            assertThat(adminService.listOwnedAuditTrail(userA, 20)).isEmpty();

            TurnContextContentVO content = adminService.inspectRunContent(
                    auditor, "run-a1", "工单 INC-20261221 核查线上上下文装配");
            assertThat(content.runId()).isEqualTo("run-a1");
            assertThat(content.messages().getFirst().content())
                    .contains("[REDACTED]")
                    .doesNotContain("SecretValue1234567890abcd");
        }

        // 4. User A immediately sees who inspected their content; User B sees 0 of User A's audit records!
        var userAAudits = adminService.listOwnedAuditTrail(userA, 20);
        assertThat(userAAudits).hasSize(1);
        assertThat(userAAudits.getFirst().viewerSubject()).isEqualTo("sre-auditor");
        assertThat(userAAudits.getFirst().resourceKind()).isEqualTo("CONTEXT_CONTENT");
        assertThat(userAAudits.getFirst().targetRunId()).isEqualTo("run-a1");
        assertThat(userAAudits.getFirst().reason()).isEqualTo("工单 INC-20261221 核查线上上下文装配");

        assertThat(adminService.listOwnedAuditTrail(userB, 20)).isEmpty();
        assertThat(meterRegistry.counter("tianji_context_admin_content_read_total",
                "tenant", "1", "resource_kind", "CONTEXT_CONTENT").count()).isEqualTo(1.0d);
    }

    private static TianquanMeDataScopeVO buildActorScope(
            long tenantId,
            boolean superAdmin,
            long userId,
            String username,
            Set<String> roleCodes,
            Set<String> pageCodes,
            Set<String> actionCodes,
            Map<String, TianquanCompiledScopeVO> menuScopes,
            Map<String, TianquanCompiledScopeVO> actionScopes) {
        return new TianquanMeDataScopeVO(
                tenantId,
                "control",
                superAdmin,
                false,
                userId,
                userId,
                username,
                username,
                101L,
                101L,
                List.of(),
                List.of(),
                List.of(),
                roleCodes,
                Set.of("tianji", "portal"),
                pageCodes,
                actionCodes,
                menuScopes,
                actionScopes);
    }
}
