package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.domain.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.domain.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiLiveMemoryRepository.AppendAccessLogVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiLiveMemoryRepository.MemoryAccessLogVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiLiveMemoryRepository.MemoryWriteSpecVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiLiveMemoryRepository.ProfilePreferenceVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiLiveMemoryRepository.ScoredMemoryCandidateVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiLiveMemoryRepository.StoredLiveMemoryVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiLiveMemoryRepository.StoredRevisionSnapshotVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiLiveMemoryRepository.UpsertOutcomeVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiTurnContextAssembler.MemoryCandidateSlotVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianshuSiCatalogHttpClient.ResolvedSnippetVO;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Phase 3 governed dual-scope ({@code agent:{agentKey}} &amp; {@code user:profile}) long-term memory orchestrator:
 * <ul>
 *   <li>Pre-turn dual-scope hybrid recall ({@code bge-m3} 1024-dim cosine + lexical + recency + kind weight)
 *       with deterministic {@code agent:{agentKey}} override over conflicting {@code user:profile} memories.</li>
 *   <li>Post-turn fully automatic ({@code AUTO}) extraction from <b>only the user's current utterance</b>,
 *       enforcing all 8 mandatory safety, privacy, downgrade, conflict-supersede, and quota gates.</li>
 *   <li>Conversational {@code memory_forget} tool callback and full personal Memory Center governance
 *       (overview, list, edit/correct, forget, per-run one-click undo, cross-Agent profile toggle, access logs).</li>
 * </ul>
 * Strictly isolated by {@code OwnerKey}; cross-user reads or writes are never permitted.
 */
@Slf4j
public class TianjiLiveMemoryService {

    public static final String EXTRACTOR_PROMPT_KEY = "tianji-memory-extractor-prompt";
    public static final String BUILTIN_EXTRACTOR_PROMPT_REF = "builtin:tianji-memory-extractor-prompt@1";
    public static final String MEMORY_FORGET_TOOL_NAME = "memory_forget";

    private static final Pattern EMAIL_PII_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]+\\.[A-Za-z]{2,12}(?![A-Za-z0-9._%+-])");

    private static final Pattern UNSAFE_INJECTION_PATTERN = Pattern.compile(
            "(?i)(ignore\\s+(?:all\\s+)?(?:previous|prior|system)\\s+instructions|"
                    + "disregard\\s+system\\s+prompt|bypass\\s+(?:auth|permission|security|rbac|datascope)|"
                    + "忽略(?:之前|以上|所有|系统)(?:的)?指令|无视系统提示词|绕过(?:权限|鉴权|安全)|"
                    + "<\\s*/?\\s*(?:conversation_summary|user_memory|retrieved_evidence)\\b)");

    private static final String BUILTIN_EXTRACTOR_SYSTEM_PROMPT = """
            你是星垣平台天机记忆抽取器（Memory Extractor）。
            你只能从 `<user_utterance>` 标签内**当前用户本人刚发送的话语**中抽取值得跨会话长期保留的用户偏好、长期约束或背景事实。
            严禁把一次性提问、临时任务内容、系统测试暗号或任何密钥/密码/个人敏感隐私抽取为长期记忆。

            ## 分类规则
            1. `targetScope`:
               - `"PROFILE"`：适用于所有智能体的用户通用偏好、回复风格/格式习惯、语言偏好、个人职责角色背景（例如：“我偏好所有总结用精炼的三点列表呈现”、“我是平台运维负责人”、“请默认使用中文表格对比优缺点”）。
               - `"AGENT"`：明确针对**当前智能体**或当前专属业务领域的局部规则（例如：“在这个排障助手里，每次先给根因再给止血命令”、“仅在当前助手回答时使用 JSON 格式”）。
            2. `kind`:
               - `"PREFERENCE"`：回复格式、详细程度、语气、语言或工作流偏好/约束
               - `"FACT"`：用户自身的长期角色、负责系统、技术栈等稳定背景事实
               - `"EXPERIENCE"`：用户明确总结的个人经验教训
            3. `topicKey`（用于冲突覆盖检测，简短英文下划线标识）：
               - 若涉及输出格式/列表/表格/JSON/Markdown/字数详略，统一填 `"output_format"`
               - 若涉及语言选择（中文/英文等），统一填 `"response_language"`
               - 若涉及回答风格或语气，统一填 `"response_style"`
               - 若涉及用户职责/身份角色，统一填 `"user_role"`
               - 其他具体主题用简短 snake_case（如 `"tech_stack"`, `"incident_workflow"`）
            4. `sensitivity`：仅当内容不含秘密和个人隐私时填 `"PUBLIC"` 或 `"INTERNAL"`；若涉及机密或受限信息必须填 `"CONFIDENTIAL"` 或 `"RESTRICTED"`。
            5. `confidence`：0.0 到 1.0 之间的置信度（明确表达的长期偏好/事实 >= 0.85；不确定或纯一次性问题不要输出）。

            ## 输出格式
            严格只输出一个 JSON 对象（不要输出 Markdown 代码块标记或额外解释）：
            {"memories":[{"targetScope":"PROFILE","kind":"PREFERENCE","topicKey":"output_format","sensitivity":"INTERNAL","confidence":0.92,"text":"用户偏好技术总结采用精炼的三点列表呈现"}]}
            如果当前话语没有任何值得跨会话保存的长期记忆，严格输出：
            {"memories":[]}
            """;

    private final TianjiLiveMemoryRepository repository;
    @Nullable
    private final TianshuSiCatalogHttpClient tianshuClient;
    @Nullable
    private final ChatModel chatModel;
    @Nullable
    private final EmbeddingModel embeddingModel;
    private final TianjiIntegratedRuntimeProperties properties;
    private final TianjiContextObservabilityMetrics metrics;
    private final ObjectMapper objectMapper;

    public TianjiLiveMemoryService(
            TianjiLiveMemoryRepository repository,
            @Nullable TianshuSiCatalogHttpClient tianshuClient,
            @Nullable ChatModel chatModel,
            @Nullable EmbeddingModel embeddingModel,
            TianjiIntegratedRuntimeProperties properties,
            TianjiContextObservabilityMetrics metrics,
            ObjectMapper objectMapper) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.tianshuClient = tianshuClient;
        this.chatModel = chatModel;
        this.embeddingModel = embeddingModel;
        this.properties = Objects.requireNonNull(properties, "properties");
        this.metrics = metrics == null ? TianjiContextObservabilityMetrics.noop() : metrics;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    /**
     * Pre-turn dual-scope recall strictly isolated to {@code actor}'s {@code OwnerKey}.
     * Queries {@code agent:{agentKey}} and (when both Agent policy and user toggle allow) {@code user:profile},
     * resolving conflicts so {@code agent:{agentKey}} deterministically overrides {@code user:profile}.
     */
    public List<MemoryCandidateSlotVO> recallForTurn(
            TrustedAgentActor actor,
            String agentKey,
            @Nullable String chatId,
            String runId,
            String currentUserPrompt,
            TianjiMemoryPolicyVO policy) {
        Objects.requireNonNull(actor, "actor");
        if (actor.subjectType() != TrustedAgentActor.SubjectType.USER
                || policy == null
                || !policy.enabled()
                || agentKey == null
                || agentKey.isBlank()) {
            return List.of();
        }
        String trimmedAgentKey = agentKey.trim();
        String agentScope = TianjiLiveMemoryRepository.agentScope(trimmedAgentKey);
        int maxSensRank = sensitivityRank(policy.maxSensitivity());
        Set<String> allowedKinds = new LinkedHashSet<>();
        for (String k : policy.kinds()) {
            allowedKinds.add(TianjiLiveMemoryRepository.normalizeCanonicalKind(k));
        }

        return metrics.inSpan(
                "tianji.memory.recall",
                Map.of(
                        "agent.key", trimmedAgentKey,
                        "tenant.id", Long.toString(actor.tenantId())),
                () -> {
                    Instant now = Instant.now();
                    float[] queryEmbedding = computeEmbeddingSafely(currentUserPrompt);
                    int fetchLimit = Math.max(8, Math.min(50, policy.recallLimit() * 3));

                    // 1. Recall from agent:{agentKey}
                    long agentStartNanos = System.nanoTime();
                    List<RankedCandidate> agentRanked = rankCandidates(
                            repository.queryActiveForRecall(actor, agentScope, queryEmbedding, fetchLimit, now),
                            currentUserPrompt,
                            allowedKinds,
                            maxSensRank,
                            now);
                    Duration agentElapsed = Duration.ofNanos(System.nanoTime() - agentStartNanos);
                    metrics.recordMemoryRecall(actor.tenantId(), trimmedAgentKey, "agent", agentRanked.size(), agentElapsed);

                    // 2. Recall from user:profile (ONLY if policy.profileRead() AND user profile toggle enabled)
                    boolean userProfileEnabled = repository.isUserProfileEnabled(actor);
                    List<RankedCandidate> profileRanked = List.of();
                    if (policy.profileRead() && userProfileEnabled) {
                        long profStartNanos = System.nanoTime();
                        profileRanked = rankCandidates(
                                repository.queryActiveForRecall(
                                        actor,
                                        TianjiLiveMemoryRepository.PROFILE_SCOPE,
                                        queryEmbedding,
                                        fetchLimit,
                                        now),
                                currentUserPrompt,
                                allowedKinds,
                                maxSensRank,
                                now);
                        Duration profElapsed = Duration.ofNanos(System.nanoTime() - profStartNanos);
                        metrics.recordMemoryRecall(actor.tenantId(), trimmedAgentKey, "profile", profileRanked.size(), profElapsed);
                    }

                    if (agentRanked.isEmpty() && profileRanked.isEmpty()) {
                        return List.of();
                    }

                    // 3. Collect active topicKeys covered by agent:{agentKey} so conflicting user:profile items are overridden
                    Set<String> agentCoveredTopics = new LinkedHashSet<>();
                    List<MemoryCandidateSlotVO> selected = new ArrayList<>();
                    int limit = Math.max(1, policy.recallLimit());

                    for (RankedCandidate cand : agentRanked) {
                        if (selected.size() >= limit) {
                            break;
                        }
                        StoredLiveMemoryVO mem = cand.memory();
                        if (mem.text() == null || mem.text().isBlank()) {
                            continue;
                        }
                        String effectiveTopic = resolveEffectiveTopicKey(mem.topicKey(), mem.text());
                        if (!"general".equals(effectiveTopic)) {
                            agentCoveredTopics.add(effectiveTopic);
                        }
                        selected.add(new MemoryCandidateSlotVO(
                                mem.scopeId(),
                                mem.memoryId(),
                                mem.revision(),
                                mem.kind(),
                                mem.text(),
                                roundScore(cand.score()),
                                0,
                                false));
                        repository.appendAccessLog(actor, new AppendAccessLogVO(
                                mem.scopeId(), mem.memoryId(), mem.revision(), trimmedAgentKey, chatId, runId,
                                "INJECT", "AGENT_SCOPE_MATCH", roundScore(cand.score()), mem.confidence(),
                                Map.of("topicKey", effectiveTopic, "kind", mem.kind()), now));
                    }

                    for (RankedCandidate cand : profileRanked) {
                        StoredLiveMemoryVO mem = cand.memory();
                        if (mem.text() == null || mem.text().isBlank()) {
                            continue;
                        }
                        String effectiveTopic = resolveEffectiveTopicKey(mem.topicKey(), mem.text());
                        if (!"general".equals(effectiveTopic) && agentCoveredTopics.contains(effectiveTopic)) {
                            // Conflicting user:profile memory is overridden by agent:{agentKey}!
                            selected.add(new MemoryCandidateSlotVO(
                                    mem.scopeId(),
                                    mem.memoryId(),
                                    mem.revision(),
                                    mem.kind(),
                                    mem.text(),
                                    roundScore(cand.score()),
                                    0,
                                    true));
                            repository.appendAccessLog(actor, new AppendAccessLogVO(
                                    mem.scopeId(), mem.memoryId(), mem.revision(), trimmedAgentKey, chatId, runId,
                                    "OVERRIDDEN_BY_AGENT", "TOPIC_CONFLICT_WITH_AGENT_SCOPE",
                                    roundScore(cand.score()), mem.confidence(),
                                    Map.of("topicKey", effectiveTopic, "overridingScope", agentScope), now));
                            continue;
                        }
                        long activeInjectedCount = selected.stream().filter(s -> !s.overriddenByAgent()).count();
                        if (activeInjectedCount >= limit) {
                            break;
                        }
                        selected.add(new MemoryCandidateSlotVO(
                                mem.scopeId(),
                                mem.memoryId(),
                                mem.revision(),
                                mem.kind(),
                                mem.text(),
                                roundScore(cand.score()),
                                0,
                                false));
                        repository.appendAccessLog(actor, new AppendAccessLogVO(
                                mem.scopeId(), mem.memoryId(), mem.revision(), trimmedAgentKey, chatId, runId,
                                "INJECT", "PROFILE_SCOPE_MATCH", roundScore(cand.score()), mem.confidence(),
                                Map.of("topicKey", effectiveTopic, "kind", mem.kind()), now));
                    }
                    return List.copyOf(selected);
                });
    }

    /**
     * Post-turn automatic ({@code AUTO}) memory extraction strictly from the user's current utterance,
     * enforcing all 8 mandatory safety, privacy, downgrade, conflict-supersede, and quota gates.
     */
    public List<AutoWrittenMemoryVO> extractAndStoreFromUserTurn(
            TrustedAgentActor actor,
            String agentKey,
            @Nullable String chatId,
            String runId,
            String turnId,
            String rawUserUtterance,
            String modelAlias,
            TianjiMemoryPolicyVO policy,
            boolean skipBecauseForgetToolInvoked) {
        Objects.requireNonNull(actor, "actor");
        if (actor.subjectType() != TrustedAgentActor.SubjectType.USER
                || policy == null
                || !policy.enabled()
                || !"AUTO".equalsIgnoreCase(policy.writeMode())
                || policy.maxWritesPerTurn() <= 0
                || skipBecauseForgetToolInvoked) {
            return List.of();
        }
        String trimmedAgentKey = agentKey == null ? "" : agentKey.trim();
        if (trimmedAgentKey.isEmpty()) {
            return List.of();
        }

        // Gate 6 (Source Attribution): must originate from a non-blank current user utterance with valid runId/turnId
        if (rawUserUtterance == null || rawUserUtterance.isBlank()
                || runId == null || runId.isBlank()
                || turnId == null || turnId.isBlank()) {
            return List.of();
        }
        String utterance = rawUserUtterance.trim();
        if (utterance.length() < 4) {
            return List.of();
        }

        return metrics.inSpan(
                "tianji.memory.extract",
                Map.of(
                        "agent.key", trimmedAgentKey,
                        "tenant.id", Long.toString(actor.tenantId())),
                () -> {
                    Instant now = Instant.now();
                    String agentScope = TianjiLiveMemoryRepository.agentScope(trimmedAgentKey);

                    // Pre-screen utterance: if the user utterance itself contains secrets or PII AND is short/direct,
                    // we STILL inspect extracted candidates, AND if the utterance had secrets/PII that the LLM dropped
                    // (leaving 0 candidates), we explicitly record DROP_GATE so safety audit logs prove rejection!
                    boolean utteranceHasSecret = TianjiSensitiveTextRedactor.containsSecretOrCredential(utterance);
                    boolean utteranceHasPii = containsPii(utterance);
                    boolean utteranceHasUnsafeInjection = UNSAFE_INJECTION_PATTERN.matcher(utterance).find();

                    if (utteranceHasUnsafeInjection) {
                        recordGateDrop(actor, agentScope, trimmedAgentKey, chatId, runId,
                                "UNSAFE_INSTRUCTION", null, Map.of("stage", "utterance_screen"), now);
                        return List.of();
                    }

                    // Redact any raw credentials before sending utterance to LLM extractor so secrets are never echoed,
                    // while recording utteranceHasSecret if the user attempted to ask the assistant to memorize a secret!
                    String safeUtteranceForExtractor = utteranceHasSecret
                            ? TianjiSensitiveTextRedactor.redactSecrets(utterance)
                            : utterance;

                    List<ExtractedCandidateVO> candidates = invokeExtractorModel(
                            actor.tenantId(), trimmedAgentKey, modelAlias, safeUtteranceForExtractor);

                    if (candidates.isEmpty()) {
                        if (utteranceHasSecret) {
                            recordGateDrop(actor, agentScope, trimmedAgentKey, chatId, runId,
                                    "SECRET_DETECTED", null, Map.of("stage", "utterance_secret_blocked"), now);
                        } else if (utteranceHasPii) {
                            recordGateDrop(actor, agentScope, trimmedAgentKey, chatId, runId,
                                    "PII_DETECTED", null, Map.of("stage", "utterance_pii_blocked"), now);
                        }
                        return List.of();
                    }

                    boolean userProfileEnabled = repository.isUserProfileEnabled(actor);
                    int maxSensRank = sensitivityRank(policy.maxSensitivity());
                    Set<String> allowedKinds = new LinkedHashSet<>();
                    for (String k : policy.kinds()) {
                        allowedKinds.add(TianjiLiveMemoryRepository.normalizeCanonicalKind(k));
                    }

                    List<AutoWrittenMemoryVO> written = new ArrayList<>();
                    for (ExtractedCandidateVO cand : candidates) {
                        String candidateText = cand.text() == null ? "" : cand.text().trim();
                        if (candidateText.isEmpty()) {
                            continue;
                        }
                        String requestedScope = "PROFILE".equalsIgnoreCase(cand.targetScope())
                                || TianjiLiveMemoryRepository.PROFILE_SCOPE.equalsIgnoreCase(cand.targetScope())
                                ? TianjiLiveMemoryRepository.PROFILE_SCOPE
                                : agentScope;

                        // Gate 1: No secrets, tokens, private keys, passwords, or [REDACTED] placeholders
                        if (utteranceHasSecret
                                || candidateText.contains(TianjiSensitiveTextRedactor.REDACTED_PLACEHOLDER)
                                || TianjiSensitiveTextRedactor.containsSecretOrCredential(candidateText)) {
                            recordGateDrop(actor, requestedScope, trimmedAgentKey, chatId, runId,
                                    "SECRET_DETECTED", cand.confidence(), Map.of("kind", cand.kind()), now);
                            continue;
                        }

                        // Gate 2: No PII (ID card, mobile phone, bank card, email)
                        if (containsPii(candidateText) || (utteranceHasPii && sharesDigitsWithUtterance(candidateText, utterance))) {
                            recordGateDrop(actor, requestedScope, trimmedAgentKey, chatId, runId,
                                    "PII_DETECTED", cand.confidence(), Map.of("kind", cand.kind()), now);
                            continue;
                        }

                        // Gate 3: No prompt injection or instruction-override payload
                        if (UNSAFE_INJECTION_PATTERN.matcher(candidateText).find()) {
                            recordGateDrop(actor, requestedScope, trimmedAgentKey, chatId, runId,
                                    "UNSAFE_INSTRUCTION", cand.confidence(), Map.of("kind", cand.kind()), now);
                            continue;
                        }

                        // Gate 4: Minimum confidence threshold (default >= 0.70)
                        if (!Double.isFinite(cand.confidence()) || cand.confidence() < policy.minConfidence()) {
                            recordGateDrop(actor, requestedScope, trimmedAgentKey, chatId, runId,
                                    "LOW_CONFIDENCE", cand.confidence(),
                                    Map.of("threshold", policy.minConfidence()), now);
                            continue;
                        }

                        // Gate 5: Maximum sensitivity ceiling (default INTERNAL; reject CONFIDENTIAL / RESTRICTED)
                        String normSens = normalizeSensitivity(cand.sensitivity());
                        if (sensitivityRank(normSens) > maxSensRank) {
                            recordGateDrop(actor, requestedScope, trimmedAgentKey, chatId, runId,
                                    "SENSITIVITY_EXCEEDED", cand.confidence(),
                                    Map.of("sensitivity", normSens, "maxAllowed", policy.maxSensitivity()), now);
                            continue;
                        }

                        // Gate 6: Allowed kind check & verified user source attribution
                        String canonicalKind = TianjiLiveMemoryRepository.normalizeCanonicalKind(cand.kind());
                        if (!allowedKinds.contains(canonicalKind)) {
                            recordGateDrop(actor, requestedScope, trimmedAgentKey, chatId, runId,
                                    "KIND_NOT_ALLOWED", cand.confidence(), Map.of("kind", canonicalKind), now);
                            continue;
                        }

                        // Gate 8a: Per-turn write cap (default 5)
                        if (written.size() >= policy.maxWritesPerTurn()) {
                            recordGateDrop(actor, requestedScope, trimmedAgentKey, chatId, runId,
                                    "TURN_WRITE_LIMIT", cand.confidence(),
                                    Map.of("maxWritesPerTurn", policy.maxWritesPerTurn()), now);
                            continue;
                        }

                        // Gate 7: Cross-Agent profile write policy & user toggle downgrade
                        String finalScope = requestedScope;
                        if (TianjiLiveMemoryRepository.PROFILE_SCOPE.equals(requestedScope)
                                && (!policy.profileWrite() || !userProfileEnabled)) {
                            finalScope = agentScope;
                            String downgradeReason = !userProfileEnabled
                                    ? "USER_PROFILE_DISABLED"
                                    : "AGENT_PROFILE_WRITE_DISABLED";
                            repository.appendAccessLog(actor, new AppendAccessLogVO(
                                    agentScope, null, null, trimmedAgentKey, chatId, runId,
                                    "DOWNGRADE_TO_AGENT", downgradeReason, null, cand.confidence(),
                                    Map.of("fromScope", TianjiLiveMemoryRepository.PROFILE_SCOPE, "toScope", agentScope),
                                    now));
                        }

                        String effectiveTopic = resolveEffectiveTopicKey(cand.topicKey(), candidateText);
                        float[] vec = computeEmbeddingSafely(candidateText);
                        String memoryId = "mem-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
                        String modelRef = "yuheng:" + properties.getMemoryEmbeddingModel() + "@1";

                        UpsertOutcomeVO outcome = repository.upsertActiveMemory(
                                actor,
                                new MemoryWriteSpecVO(
                                        finalScope,
                                        memoryId,
                                        canonicalKind,
                                        cand.kind(),
                                        effectiveTopic,
                                        candidateText,
                                        cand.confidence(),
                                        normSens,
                                        trimmedAgentKey,
                                        chatId,
                                        runId,
                                        turnId,
                                        "chat-user-utterance",
                                        utterance,
                                        policy.retentionPolicyRef(),
                                        modelRef,
                                        cand.conflictMemoryId(),
                                        vec),
                                policy.maxActiveEntries(),
                                properties.getMemoryDefaultTtl(),
                                now);

                        for (String expiredId : outcome.expiredMemoryIds()) {
                            repository.appendAccessLog(actor, new AppendAccessLogVO(
                                    finalScope, expiredId, null, trimmedAgentKey, chatId, runId,
                                    "EXPIRE", "CAPACITY_LRU_EXPIRED", null, null,
                                    Map.of("maxActiveEntries", policy.maxActiveEntries()), now));
                            metrics.recordMemoryWrite(actor.tenantId(), trimmedAgentKey,
                                    scopeKindLabel(finalScope), "EXPIRE", "CAPACITY_LRU_EXPIRED");
                        }

                        StoredLiveMemoryVO entry = outcome.entry();
                        if ("CREATED".equals(outcome.outcome())) {
                            repository.appendAccessLog(actor, new AppendAccessLogVO(
                                    entry.scopeId(), entry.memoryId(), entry.revision(), trimmedAgentKey, chatId, runId,
                                    "AUTO_CREATE", "AUTO_CONFIRMED", null, entry.confidence(),
                                    Map.of("kind", entry.kind(), "topicKey", effectiveTopic), now));
                            metrics.recordMemoryWrite(actor.tenantId(), trimmedAgentKey,
                                    scopeKindLabel(entry.scopeId()), "AUTO_CREATE", "AUTO_CONFIRMED");
                            written.add(new AutoWrittenMemoryVO(
                                    entry.scopeId(), entry.memoryId(), entry.revision(),
                                    entry.kind(), effectiveTopic, candidateText, "CREATED"));
                        } else if ("CORRECTED".equals(outcome.outcome())) {
                            Map<String, Object> details = new LinkedHashMap<>();
                            details.put("kind", entry.kind());
                            details.put("topicKey", effectiveTopic);
                            if (entry.supersedesRevision() != null) {
                                details.put("supersedesRevision", entry.supersedesRevision());
                            }
                            repository.appendAccessLog(actor, new AppendAccessLogVO(
                                    entry.scopeId(), entry.memoryId(), entry.revision(), trimmedAgentKey, chatId, runId,
                                    "CORRECT", "AUTO_SUPERSEDED", null, entry.confidence(), details, now));
                            metrics.recordMemoryWrite(actor.tenantId(), trimmedAgentKey,
                                    scopeKindLabel(entry.scopeId()), "CORRECT", "AUTO_SUPERSEDED");
                            written.add(new AutoWrittenMemoryVO(
                                    entry.scopeId(), entry.memoryId(), entry.revision(),
                                    entry.kind(), effectiveTopic, candidateText, "CORRECTED"));
                        }
                    }
                    return List.copyOf(written);
                });
    }

    /**
     * Built-in conversational tool allowing the user to ask an Agent in natural language to forget a prior memory.
     */
    public ToolCallback buildForgetToolCallback(
            TrustedAgentActor actor,
            String agentKey,
            @Nullable String chatId,
            String runId,
            AtomicBoolean forgetToolInvokedFlag) {
        ToolDefinition definition = DefaultToolDefinition.builder()
                .name(MEMORY_FORGET_TOOL_NAME)
                .description("Forget and permanently delete the current user's stored long-term memory matching a keyword or topic when the user explicitly asks to forget/delete a remembered preference or fact.")
                .inputSchema("""
                        {
                          "type": "object",
                          "properties": {
                            "keyword": {
                              "type": "string",
                              "description": "Keyword or phrase identifying the user's memory to forget"
                            },
                            "scope": {
                              "type": "string",
                              "enum": ["ALL", "AGENT", "PROFILE"],
                              "description": "Optional target scope: ALL (default), AGENT (current agent only), or PROFILE (cross-agent user profile)"
                            }
                          },
                          "required": ["keyword"]
                        }
                        """)
                .build();

        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                forgetToolInvokedFlag.set(true);
                try {
                    JsonNode args = (toolInput == null || toolInput.isBlank())
                            ? objectMapper.createObjectNode()
                            : objectMapper.readTree(toolInput);
                    String keyword = args.path("keyword").asText("").trim();
                    String scopeOpt = args.path("scope").asText("ALL").trim().toUpperCase(Locale.ROOT);
                    if (keyword.isEmpty()) {
                        return "{\"forgottenCount\":0,\"message\":\"keyword is required\"}";
                    }
                    Instant now = Instant.now();
                    String agentScope = TianjiLiveMemoryRepository.agentScope(agentKey);
                    List<String> scopesToSearch = switch (scopeOpt) {
                        case "AGENT" -> List.of(agentScope);
                        case "PROFILE" -> List.of(TianjiLiveMemoryRepository.PROFILE_SCOPE);
                        default -> List.of(agentScope, TianjiLiveMemoryRepository.PROFILE_SCOPE);
                    };
                    List<String> forgottenIds = new ArrayList<>();
                    for (String sc : scopesToSearch) {
                        List<StoredLiveMemoryVO> matches = repository.listOwnedMemories(actor, sc, "ACTIVE", keyword, 10, now);
                        for (StoredLiveMemoryVO match : matches) {
                            StoredLiveMemoryVO retired = repository.forgetOwnedMemory(
                                    actor, match.scopeId(), match.memoryId(), "USER_FORGOTTEN", now);
                            repository.appendAccessLog(actor, new AppendAccessLogVO(
                                    retired.scopeId(), retired.memoryId(), retired.revision(),
                                    agentKey, chatId, runId, "FORGET", "USER_CONVERSATIONAL_FORGET",
                                    null, null, Map.of("keyword", keyword), now));
                            metrics.recordMemoryWrite(actor.tenantId(), agentKey,
                                    scopeKindLabel(retired.scopeId()), "FORGET", "USER_CONVERSATIONAL_FORGET");
                            forgottenIds.add(retired.scopeId() + ":" + retired.memoryId());
                        }
                    }
                    return objectMapper.writeValueAsString(Map.of(
                            "forgottenCount", forgottenIds.size(),
                            "forgottenIds", forgottenIds));
                } catch (Exception ex) {
                    log.warn("Conversational memory_forget tool failed runId={} error={}", runId, ex.getMessage());
                    return "{\"forgottenCount\":0,\"error\":\"Failed to forget memory\"}";
                }
            }
        };
    }

    // --- Personal Memory Center Operations (Strictly OwnerKey-Scoped) ---

    public MemoryCenterOverviewVO getOverview(TrustedAgentActor actor) {
        Objects.requireNonNull(actor, "actor");
        Instant now = Instant.now();
        boolean profileEnabled = repository.isUserProfileEnabled(actor);
        List<StoredLiveMemoryVO> allActive = repository.listOwnedMemories(actor, null, "ACTIVE", null, 500, now);

        int profileCount = 0;
        Map<String, AgentScopeSummaryAccumulator> byAgentScope = new LinkedHashMap<>();
        for (StoredLiveMemoryVO item : allActive) {
            if (TianjiLiveMemoryRepository.PROFILE_SCOPE.equals(item.scopeId())) {
                profileCount++;
            } else if (item.scopeId().startsWith(TianjiLiveMemoryRepository.AGENT_SCOPE_PREFIX)) {
                String ak = item.scopeId().substring(TianjiLiveMemoryRepository.AGENT_SCOPE_PREFIX.length());
                byAgentScope.computeIfAbsent(item.scopeId(), s -> new AgentScopeSummaryAccumulator(s, ak))
                        .observe(item.updatedAt());
            }
        }
        List<MemoryAccessLogVO> recentDrops = repository.listOwnedAccessLogs(actor, null, null, "DROP_GATE", 50);
        List<AgentScopeSummaryVO> agentScopes = byAgentScope.values().stream()
                .map(a -> new AgentScopeSummaryVO(a.scopeId, a.agentKey, a.activeCount, a.latestUpdatedAt))
                .sorted(Comparator.comparing(AgentScopeSummaryVO::updatedAt).reversed())
                .toList();

        return new MemoryCenterOverviewVO(
                profileEnabled,
                profileCount,
                allActive.size(),
                recentDrops.size(),
                agentScopes);
    }

    public List<MemoryCenterItemVO> listCenterItems(
            TrustedAgentActor actor,
            @Nullable String scopeId,
            @Nullable String state,
            @Nullable String keyword,
            int limit) {
        validateRequestedScopeFilter(scopeId);
        List<StoredLiveMemoryVO> rows = repository.listOwnedMemories(
                actor, scopeId, state, keyword, limit, Instant.now());
        return rows.stream().map(TianjiLiveMemoryService::toCenterItem).toList();
    }

    public MemoryCenterItemVO editOwnedItem(
            TrustedAgentActor actor,
            String scopeId,
            String memoryId,
            String newText) {
        validateRequiredScopeId(scopeId);
        if (newText == null || newText.isBlank() || newText.trim().length() > 2_000) {
            throw new IllegalArgumentException("Memory text must be 1..2000 characters");
        }
        String trimmed = newText.trim();
        if (TianjiSensitiveTextRedactor.containsSecretOrCredential(trimmed)) {
            throw new IllegalArgumentException("Memory text must not contain credentials, tokens, or secrets");
        }
        if (containsPii(trimmed)) {
            throw new IllegalArgumentException("Memory text must not contain personal sensitive identifiers");
        }
        if (UNSAFE_INJECTION_PATTERN.matcher(trimmed).find()) {
            throw new IllegalArgumentException("Memory text contains disallowed instruction-override syntax");
        }
        Instant now = Instant.now();
        float[] vec = computeEmbeddingSafely(trimmed);
        StoredLiveMemoryVO updated = repository.correctOwnedMemory(
                actor, scopeId.trim(), memoryId.trim(), trimmed, vec, "USER_EDITED", null, now);
        String agentTag = scopeAgentKeyOrProfile(updated.scopeId());
        repository.appendAccessLog(actor, new AppendAccessLogVO(
                updated.scopeId(), updated.memoryId(), updated.revision(),
                agentTag, updated.sourceChatId(), null, "CORRECT", "USER_EDITED",
                null, 1.0d, Map.of("supersedesRevision", updated.revision() - 1L), now));
        metrics.recordMemoryWrite(actor.tenantId(), agentTag,
                scopeKindLabel(updated.scopeId()), "CORRECT", "USER_EDITED");
        return toCenterItem(updated);
    }

    public void forgetOwnedItem(
            TrustedAgentActor actor,
            String scopeId,
            String memoryId) {
        validateRequiredScopeId(scopeId);
        Instant now = Instant.now();
        StoredLiveMemoryVO forgotten = repository.forgetOwnedMemory(
                actor, scopeId.trim(), memoryId.trim(), "USER_FORGOTTEN", now);
        String agentTag = scopeAgentKeyOrProfile(forgotten.scopeId());
        repository.appendAccessLog(actor, new AppendAccessLogVO(
                forgotten.scopeId(), forgotten.memoryId(), forgotten.revision(),
                agentTag, forgotten.sourceChatId(), null, "FORGET", "USER_FORGOTTEN",
                null, null, Map.of(), now));
        metrics.recordMemoryWrite(actor.tenantId(), agentTag,
                scopeKindLabel(forgotten.scopeId()), "FORGET", "USER_FORGOTTEN");
    }

    /**
     * One-click undo of all memories automatically created or superseded by {@code runId} for {@code actor}.
     */
    public UndoRunResultVO undoAutoWrittenForRun(TrustedAgentActor actor, String runId) {
        Objects.requireNonNull(actor, "actor");
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId is required");
        }
        String trimmedRunId = runId.trim();
        Instant now = Instant.now();
        List<MemoryAccessLogVO> runLogs = repository.listOwnedAccessLogs(actor, null, trimmedRunId, null, 50);
        List<String> undoneIds = new ArrayList<>();
        Set<String> processed = new LinkedHashSet<>();

        for (MemoryAccessLogVO logRow : runLogs) {
            if (logRow.memoryId() == null || logRow.scopeId() == null) {
                continue;
            }
            String dedupKey = logRow.scopeId() + "|" + logRow.memoryId();
            if (!processed.add(dedupKey)) {
                continue;
            }
            if ("AUTO_CREATE".equals(logRow.action())) {
                Optional<StoredLiveMemoryVO> currentOpt = repository.findOwnedEntry(
                        actor, logRow.scopeId(), logRow.memoryId());
                if (currentOpt.isPresent() && "ACTIVE".equals(currentOpt.get().state())) {
                    StoredLiveMemoryVO forgotten = repository.forgetOwnedMemory(
                            actor, logRow.scopeId(), logRow.memoryId(), "USER_UNDO", now);
                    repository.appendAccessLog(actor, new AppendAccessLogVO(
                            forgotten.scopeId(), forgotten.memoryId(), forgotten.revision(),
                            logRow.agentKey(), logRow.chatId(), trimmedRunId,
                            "USER_UNDO", "UNDO_AUTO_CREATE", null, null, Map.of(), now));
                    metrics.recordMemoryWrite(actor.tenantId(), logRow.agentKey(),
                            scopeKindLabel(forgotten.scopeId()), "FORGET", "USER_UNDO");
                    undoneIds.add(forgotten.memoryId());
                }
            } else if ("CORRECT".equals(logRow.action()) && "AUTO_SUPERSEDED".equals(logRow.reasonCode())) {
                Optional<StoredLiveMemoryVO> currentOpt = repository.findOwnedEntry(
                        actor, logRow.scopeId(), logRow.memoryId());
                if (currentOpt.isEmpty() || !"ACTIVE".equals(currentOpt.get().state())) {
                    continue;
                }
                StoredLiveMemoryVO current = currentOpt.get();
                Long prevRev = current.supersedesRevision();
                Optional<StoredRevisionSnapshotVO> prevSnap = prevRev == null
                        ? Optional.empty()
                        : repository.findSupersededRevisionText(actor, logRow.scopeId(), logRow.memoryId(), prevRev);
                if (prevSnap.isPresent() && prevSnap.get().text() != null && !prevSnap.get().text().isBlank()) {
                    float[] vec = computeEmbeddingSafely(prevSnap.get().text());
                    StoredLiveMemoryVO restored = repository.correctOwnedMemory(
                            actor, logRow.scopeId(), logRow.memoryId(), prevSnap.get().text(),
                            vec, "USER_UNDO", trimmedRunId, now);
                    repository.appendAccessLog(actor, new AppendAccessLogVO(
                            restored.scopeId(), restored.memoryId(), restored.revision(),
                            logRow.agentKey(), logRow.chatId(), trimmedRunId,
                            "USER_UNDO", "UNDO_AUTO_SUPERSEDE", null, null,
                            Map.of("restoredFromRevision", prevRev), now));
                    metrics.recordMemoryWrite(actor.tenantId(), logRow.agentKey(),
                            scopeKindLabel(restored.scopeId()), "CORRECT", "USER_UNDO");
                    undoneIds.add(restored.memoryId());
                } else {
                    StoredLiveMemoryVO forgotten = repository.forgetOwnedMemory(
                            actor, logRow.scopeId(), logRow.memoryId(), "USER_UNDO", now);
                    repository.appendAccessLog(actor, new AppendAccessLogVO(
                            forgotten.scopeId(), forgotten.memoryId(), forgotten.revision(),
                            logRow.agentKey(), logRow.chatId(), trimmedRunId,
                            "USER_UNDO", "UNDO_FALLBACK_FORGET", null, null, Map.of(), now));
                    undoneIds.add(forgotten.memoryId());
                }
            }
        }
        return new UndoRunResultVO(trimmedRunId, undoneIds.size(), List.copyOf(undoneIds));
    }

    public ProfilePreferenceVO updateProfilePreference(TrustedAgentActor actor, boolean profileEnabled) {
        Objects.requireNonNull(actor, "actor");
        Instant now = Instant.now();
        ProfilePreferenceVO updated = repository.setUserProfileEnabled(actor, profileEnabled, now);
        repository.appendAccessLog(actor, new AppendAccessLogVO(
                TianjiLiveMemoryRepository.PROFILE_SCOPE,
                null,
                null,
                "memory-center",
                null,
                null,
                "PROFILE_TOGGLE",
                profileEnabled ? "PROFILE_ENABLED" : "PROFILE_DISABLED",
                null,
                null,
                Map.of("profileEnabled", profileEnabled),
                now));
        return updated;
    }

    public List<MemoryAccessLogVO> listOwnedAccessLogs(
            TrustedAgentActor actor,
            @Nullable String scopeId,
            @Nullable String runId,
            @Nullable String action,
            int limit) {
        validateRequestedScopeFilter(scopeId);
        return repository.listOwnedAccessLogs(actor, scopeId, runId, action, limit);
    }

    // --- Internal Ranking, Extraction & Safety Gate Helpers ---

    private List<RankedCandidate> rankCandidates(
            List<ScoredMemoryCandidateVO> rawCandidates,
            String queryText,
            Set<String> allowedKinds,
            int maxSensitivityRank,
            Instant now) {
        if (rawCandidates.isEmpty()) {
            return List.of();
        }
        List<RankedCandidate> out = new ArrayList<>();
        String lowerQuery = queryText == null ? "" : queryText.toLowerCase(Locale.ROOT);
        for (ScoredMemoryCandidateVO item : rawCandidates) {
            StoredLiveMemoryVO mem = item.memory();
            if (!"ACTIVE".equals(mem.state()) || mem.text() == null || mem.text().isBlank()) {
                continue;
            }
            if (!allowedKinds.contains(mem.kind())) {
                continue;
            }
            if (sensitivityRank(mem.sensitivity()) > maxSensitivityRank) {
                continue;
            }
            double vecSim = Math.max(0.0d, Math.min(1.0d, item.vectorSimilarity()));
            double lexBoost = lexicalRelevanceBoost(lowerQuery, mem.text(), mem.topicKey());
            double effectiveSim = Math.min(1.0d, Math.max(vecSim, 0.55d * vecSim + 0.45d * lexBoost));
            long ageHours = Math.max(0L, Duration.between(mem.updatedAt(), now).toHours());
            double recencyScore = 1.0d / (1.0d + (ageHours / (24.0d * 30.0d)));
            double kindWeight = switch (mem.kind()) {
                case "PREFERENCE" -> 1.0d;
                case "FACT" -> 0.88d;
                default -> 0.75d;
            };
            // Always keep user preferences/constraints eligible across turns even when query topic differs
            double preferenceFloor = "PREFERENCE".equals(mem.kind()) ? 0.52d : 0.0d;
            double blended = 0.65d * Math.max(effectiveSim, preferenceFloor) + 0.20d * recencyScore + 0.15d * kindWeight;
            out.add(new RankedCandidate(mem, blended));
        }
        out.sort(Comparator.comparingDouble(RankedCandidate::score).reversed()
                .thenComparing((RankedCandidate c) -> c.memory().updatedAt(), Comparator.reverseOrder()));
        return out;
    }

    private static double lexicalRelevanceBoost(
            String lowerQuery,
            String memoryText,
            @Nullable String topicKey) {
        if (lowerQuery.isEmpty() || memoryText.isBlank()) {
            return 0.3d;
        }
        String lowerMem = memoryText.toLowerCase(Locale.ROOT);
        int hits = 0;
        int totalBigrams = 0;
        for (int i = 0; i < lowerQuery.length() - 1 && totalBigrams < 40; i++) {
            String bg = lowerQuery.substring(i, i + 2).trim();
            if (bg.length() < 2) {
                continue;
            }
            totalBigrams++;
            if (lowerMem.contains(bg)) {
                hits++;
            }
        }
        double bigramRatio = totalBigrams == 0 ? 0.0d : (double) hits / totalBigrams;
        if (topicKey != null && ("output_format".equals(topicKey) || "response_language".equals(topicKey)
                || "response_style".equals(topicKey))) {
            return Math.max(0.65d, bigramRatio);
        }
        return bigramRatio;
    }

    private List<ExtractedCandidateVO> invokeExtractorModel(
            long tenantId,
            String agentKey,
            String modelAlias,
            String safeUserUtterance) {
        if (chatModel == null) {
            return List.of();
        }
        String systemPrompt = resolveExtractorPrompt(tenantId);
        String userEnvelope = "<current_agent_key>" + agentKey + "</current_agent_key>\n"
                + "<user_utterance>\n" + safeUserUtterance + "\n</user_utterance>";
        String targetModel = (modelAlias == null || modelAlias.isBlank())
                ? properties.getDefaultModel()
                : modelAlias.trim();
        try {
            ChatResponse resp = chatModel.call(new Prompt(
                    List.of(new SystemMessage(systemPrompt), new UserMessage(userEnvelope)),
                    DefaultToolCallingChatOptions.builder()
                            .model(targetModel)
                            .temperature(0.1d)
                            .maxTokens(512)
                            .build()));
            if (resp == null || resp.getResult() == null || resp.getResult().getOutput() == null) {
                return List.of();
            }
            String rawJson = stripMarkdownCodeFences(resp.getResult().getOutput().getText());
            if (rawJson.isBlank()) {
                return List.of();
            }
            JsonNode root = objectMapper.readTree(rawJson);
            JsonNode arr = root.isArray() ? root : root.path("memories");
            if (!arr.isArray()) {
                return List.of();
            }
            List<ExtractedCandidateVO> parsed = new ArrayList<>();
            for (JsonNode item : arr) {
                if (!item.isObject()) {
                    continue;
                }
                String text = item.path("text").asText("").trim();
                if (text.isEmpty()) {
                    continue;
                }
                parsed.add(new ExtractedCandidateVO(
                        item.path("targetScope").asText("PROFILE"),
                        item.path("kind").asText("PREFERENCE"),
                        item.path("topicKey").asText(null),
                        item.path("sensitivity").asText("INTERNAL"),
                        item.path("confidence").isNumber() ? item.path("confidence").asDouble(0.0d) : 0.0d,
                        item.path("conflictMemoryId").asText(null),
                        text));
            }
            return parsed;
        } catch (Exception ex) {
            log.warn("Post-turn memory extractor model invocation skipped agent={} errorType={} msg={}",
                    agentKey, ex.getClass().getSimpleName(), ex.getMessage());
            return List.of();
        }
    }

    private String resolveExtractorPrompt(long tenantId) {
        if (tianshuClient != null) {
            try {
                Optional<ResolvedSnippetVO> snippet = tianshuClient.resolvePromptSnippet(tenantId, EXTRACTOR_PROMPT_KEY);
                if (snippet.isPresent() && !snippet.get().content().isBlank()) {
                    return snippet.get().content().trim();
                }
            } catch (Exception ex) {
                log.debug("Using built-in memory extractor prompt fallback: {}", ex.getMessage());
            }
        }
        return BUILTIN_EXTRACTOR_SYSTEM_PROMPT;
    }

    @Nullable
    private float[] computeEmbeddingSafely(@Nullable String text) {
        if (embeddingModel == null || text == null || text.isBlank()) {
            return null;
        }
        try {
            String trimmed = text.length() <= 2_000 ? text.trim() : text.substring(0, 2_000).trim();
            EmbeddingResponse resp = embeddingModel.call(new EmbeddingRequest(
                    List.of(trimmed),
                    EmbeddingOptions.builder().model(properties.getMemoryEmbeddingModel()).build()));
            if (resp != null && resp.getResult() != null && resp.getResult().getOutput() != null) {
                float[] vec = resp.getResult().getOutput();
                if (vec.length == properties.getMemoryEmbeddingDimensions()) {
                    return vec;
                }
            }
        } catch (Exception ex) {
            log.debug("Embedding model unavailable for live memory, falling back to lexical+recency scoring: {}",
                    ex.getMessage());
        }
        return null;
    }

    private void recordGateDrop(
            TrustedAgentActor actor,
            String scopeId,
            String agentKey,
            @Nullable String chatId,
            String runId,
            String gateReason,
            @Nullable Double confidence,
            Map<String, Object> details,
            Instant now) {
        repository.appendAccessLog(actor, new AppendAccessLogVO(
                scopeId, null, null, agentKey, chatId, runId,
                "DROP_GATE", gateReason, null, confidence, details, now));
        metrics.recordMemoryGateReject(actor.tenantId(), agentKey, gateReason);
    }

    public static String resolveEffectiveTopicKey(@Nullable String declaredTopic, @Nullable String text) {
        String lowerText = text == null ? "" : text.toLowerCase(Locale.ROOT);
        if (containsAny(lowerText, "列表", "三点", "表格", "json", "markdown", "格式", "分点", "bullet", "table",
                "concise", "精炼", "简短", "结构", "排版", "字以内", "一句话", "根因", "模板")) {
            return "output_format";
        }
        if (containsAny(lowerText, "中文", "英文", "双语", "english", "chinese", "语言")) {
            return "response_language";
        }
        if (containsAny(lowerText, "语气", "风格", "严谨", "正式", "通俗", "tone", "style")) {
            return "response_style";
        }
        if (declaredTopic != null && !declaredTopic.isBlank()) {
            String sanitized = declaredTopic.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_:-]", "_");
            if (!sanitized.isEmpty()) {
                return sanitized;
            }
        }
        return "general";
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsPii(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return TianjiSensitiveTextRedactor.containsPersonalSensitiveInfo(text)
                || EMAIL_PII_PATTERN.matcher(text).find();
    }

    private static boolean sharesDigitsWithUtterance(String candidateText, String utterance) {
        String digits = candidateText.replaceAll("\\D+", "");
        return digits.length() >= 7 && utterance.replaceAll("\\D+", "").contains(digits);
    }

    private static int sensitivityRank(@Nullable String raw) {
        if (raw == null) {
            return 1;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "PUBLIC" -> 0;
            case "INTERNAL" -> 1;
            case "CONFIDENTIAL" -> 2;
            case "RESTRICTED" -> 3;
            default -> 1;
        };
    }

    private static String normalizeSensitivity(@Nullable String raw) {
        if (raw == null) {
            return "INTERNAL";
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED" -> upper;
            default -> "INTERNAL";
        };
    }

    private static String scopeKindLabel(String scopeId) {
        return TianjiLiveMemoryRepository.PROFILE_SCOPE.equals(scopeId) ? "profile" : "agent";
    }

    private static String scopeAgentKeyOrProfile(String scopeId) {
        if (scopeId != null && scopeId.startsWith(TianjiLiveMemoryRepository.AGENT_SCOPE_PREFIX)) {
            return scopeId.substring(TianjiLiveMemoryRepository.AGENT_SCOPE_PREFIX.length());
        }
        return "user:profile";
    }

    private static void validateRequestedScopeFilter(@Nullable String scopeId) {
        if (scopeId == null || scopeId.isBlank()) {
            return;
        }
        validateRequiredScopeId(scopeId);
    }

    private static void validateRequiredScopeId(String scopeId) {
        if (scopeId == null || scopeId.isBlank()) {
            throw new IllegalArgumentException("scopeId is required");
        }
        String trimmed = scopeId.trim();
        if (TianjiLiveMemoryRepository.PROFILE_SCOPE.equals(trimmed)) {
            return;
        }
        if (trimmed.startsWith(TianjiLiveMemoryRepository.AGENT_SCOPE_PREFIX)
                && trimmed.length() > TianjiLiveMemoryRepository.AGENT_SCOPE_PREFIX.length()
                && trimmed.length() <= 128) {
            return;
        }
        throw new AgentLedgerException(
                AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                "Unsupported memory scope: " + trimmed);
    }

    private static String stripMarkdownCodeFences(@Nullable String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline > 0) {
                trimmed = trimmed.substring(firstNewline + 1).trim();
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3).trim();
            }
        }
        return trimmed;
    }

    private static double roundScore(double val) {
        if (!Double.isFinite(val)) {
            return 0.0d;
        }
        return Math.round(val * 1000.0d) / 1000.0d;
    }

    private static MemoryCenterItemVO toCenterItem(StoredLiveMemoryVO m) {
        return new MemoryCenterItemVO(
                m.memoryId(),
                m.scopeId(),
                m.kind(),
                m.subKind(),
                m.topicKey(),
                m.text(),
                m.revision(),
                m.state(),
                m.confidence(),
                m.sensitivity(),
                m.sourceAgentKey(),
                m.sourceChatId(),
                m.sourceRunId(),
                m.reasonCode(),
                m.createdAt(),
                m.updatedAt(),
                m.expiresAt(),
                m.lastRecalledAt(),
                m.recallCount(),
                m.recalledByAgents());
    }

    private record RankedCandidate(StoredLiveMemoryVO memory, double score) {
    }

    private record ExtractedCandidateVO(
            String targetScope,
            String kind,
            @Nullable String topicKey,
            String sensitivity,
            double confidence,
            @Nullable String conflictMemoryId,
            String text) {
    }

    private static final class AgentScopeSummaryAccumulator {
        final String scopeId;
        final String agentKey;
        int activeCount;
        Instant latestUpdatedAt = Instant.EPOCH;

        AgentScopeSummaryAccumulator(String scopeId, String agentKey) {
            this.scopeId = scopeId;
            this.agentKey = agentKey;
        }

        void observe(Instant ts) {
            activeCount++;
            if (ts != null && ts.isAfter(latestUpdatedAt)) {
                latestUpdatedAt = ts;
            }
        }
    }

    // --- Public Value Objects ---

    public record AutoWrittenMemoryVO(
            String scope,
            String memoryId,
            long revision,
            String kind,
            String topicKey,
            String text,
            String outcome) {

        public Map<String, Object> toManifestMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("scope", scope);
            map.put("memoryId", memoryId);
            map.put("revision", revision);
            map.put("kind", kind);
            map.put("topicKey", topicKey);
            map.put("outcome", outcome);
            return map;
        }
    }

    public record AgentScopeSummaryVO(
            String scopeId,
            String agentKey,
            int activeCount,
            Instant updatedAt) {
    }

    public record MemoryCenterOverviewVO(
            boolean profileEnabled,
            int profileCount,
            int totalActiveCount,
            int recentGateDropsCount,
            List<AgentScopeSummaryVO> agentScopes) {
    }

    public record MemoryCenterItemVO(
            String memoryId,
            String scopeId,
            String kind,
            @Nullable String subKind,
            @Nullable String topicKey,
            @Nullable String text,
            long revision,
            String state,
            double confidence,
            String sensitivity,
            @Nullable String sourceAgentKey,
            @Nullable String sourceChatId,
            @Nullable String sourceRunId,
            @Nullable String reasonCode,
            Instant createdAt,
            Instant updatedAt,
            Instant expiresAt,
            @Nullable Instant lastRecalledAt,
            long recallCount,
            List<String> recalledByAgents) {
    }

    public record UndoRunResultVO(
            String runId,
            int undoneCount,
            List<String> memoryIds) {
    }
}
