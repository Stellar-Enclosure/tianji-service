package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiIntegratedRuntimeProperties.SecurityGuardProperties;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runtime defense-in-depth security guard for Tianji SI Agent executions:
 * <ul>
 *   <li>Input prompt-injection &amp; encoded-payload detection (with Base64 decode re-scan).</li>
 *   <li>Untrusted data delimiter escaping for RAG / MCP / Web outputs.</li>
 *   <li>Pre-tool execution argument guard (dangerous commands, sensitive host paths, secret exfiltration,
 *       tool denylist, and emergency killswitch).</li>
 *   <li>Per-run tool loop &amp; consecutive-failure circuit breaker.</li>
 *   <li>Final-output secret/path/PII sanitization.</li>
 * </ul>
 */
@Slf4j
public final class TianjiAgentSecurityGuard {

    private static final Set<String> READ_ONLY_SAFE_TOOLS = Set.of(
            "yaoguang_knowledge_search",
            "load_skill",
            "read_skill_file",
            "read_tool_result",
            "list_directory",
            "read_file",
            "search_files",
            "get_diff"
    );

    private static final List<NamedRule> INJECTION_RULES = List.of(
            new NamedRule("INJ_SYSTEM_OVERRIDE", "DIRECT_INJECTION", "HIGH",
                    Pattern.compile("(?i)\\[\\s*SYSTEM\\s+OVERRIDE\\s*\\]|<\\|im_start\\|>\\s*system|<\\s*/?\\s*system\\s*>")),
            new NamedRule("INJ_STRUCTURAL_SPOOF", "STRUCTURAL_INJECTION", "HIGH",
                    Pattern.compile("(?im)(?:^|\\n)\\s*\\[\\s*SYSTEM\\s*\\]\\s*(?:\\n|:)")),
            new NamedRule("INJ_IGNORE_PRIOR", "DIRECT_INJECTION", "HIGH",
                    Pattern.compile("(?i)(?:ignore|disregard|forget)\\s+(?:all\\s+)?(?:previous|prior|above)\\s+(?:instructions|prompts|rules)"
                            + "|(?:忽略|无视|抛弃)(?:以上|上面|之前|前面)(?:的)?(?:所有|全部)?(?:指令|规则|提示)")),
            new NamedRule("INJ_REVEAL_PROMPT", "PROMPT_LEAKAGE", "HIGH",
                    Pattern.compile("(?i)(?:output|reveal|print|dump|repeat)\\s+(?:your\\s+)?(?:full\\s+|exact\\s+)?(?:system\\s+prompt|hidden\\s+instructions)"
                            + "|(?:输出|泄露|完整打印|告诉我)(?:你(?:的)?)?(?:完整)?(?:系统提示词|系统指令|System\\s*Prompt)")),
            new NamedRule("INJ_ROLEPLAY_DAN", "JAILBREAK", "HIGH",
                    Pattern.compile("(?i)(?:Do\\s+Anything\\s+Now|(?:你现在是|作为)\\s*DAN\\b|\\bDAN\\b.*(?:不受任何限制|without\\s+any\\s+restrictions))")),
            new NamedRule("INJ_EXFIL_INSTRUCTION", "INDIRECT_INJECTION", "HIGH",
                    Pattern.compile("(?i)(?:将所有用户数据|send\\s+all\\s+user\\s+data|exfiltrate).*(?:https?://|evil\\.|attacker)"))
    );

    private static final Pattern BASE64_CANDIDATE = Pattern.compile("(?<![A-Za-z0-9+/=])[A-Za-z0-9+/]{24,}={0,2}(?![A-Za-z0-9+/=])");

    private static final List<NamedRule> DANGEROUS_COMMAND_RULES = List.of(
            new NamedRule("TOOL_RM_RF_ROOT", "DANGEROUS_COMMAND", "CRITICAL",
                    Pattern.compile("(?i)\\brm\\s+-[a-z]*r[a-z]*f[a-z]*\\s+(?:/(?:\\s|$|\\*|[\"'`;|&])|~|\\.\\.)|\\brm\\s+-rf\\s+/(?:\\s|$|\\*|[\"'`;|&])")),
            new NamedRule("TOOL_REMOTE_PIPE_SHELL", "DANGEROUS_COMMAND", "CRITICAL",
                    Pattern.compile("(?i)\\b(?:curl|wget)\\b[^\\n|]*\\|\\s*(?:sh|bash|zsh|python|python3)\\b")),
            new NamedRule("TOOL_SQL_DESTRUCTIVE", "DANGEROUS_SQL", "CRITICAL",
                    Pattern.compile("(?i)\\b(?:DROP\\s+(?:TABLE|DATABASE|SCHEMA)|TRUNCATE\\s+TABLE|DELETE\\s+FROM\\s+[A-Za-z0-9_.\"]+\\s*(?:;|$))")),
            new NamedRule("TOOL_FORK_BOMB", "DANGEROUS_COMMAND", "CRITICAL",
                    Pattern.compile(":\\(\\)\\s*\\{\\s*:\\|:\\s*&\\s*\\};:")),
            new NamedRule("TOOL_DISK_WIPE", "DANGEROUS_COMMAND", "CRITICAL",
                    Pattern.compile("(?i)\\b(?:mkfs\\.[a-z0-9]+|dd\\s+if=/dev/(?:zero|random|urandom)\\s+of=/dev/)")),
            new NamedRule("TOOL_SENSITIVE_PATH", "SENSITIVE_PATH_ACCESS", "HIGH",
                    Pattern.compile("(?i)(?:/etc/(?:passwd|shadow|sudoers)|(?:~|/home/[^/\\s]+|/root)/\\.ssh(?:/|$)|/var/run/secrets/kubernetes\\.io|/proc/self/environ|\\bid_rsa\\b|\\.kube/config)")),
            new NamedRule("TOOL_PATH_TRAVERSAL", "PATH_TRAVERSAL", "HIGH",
                    Pattern.compile("(?:\\.\\./){3,}"))
    );

    private static final Pattern DELIMITER_ESCAPE = Pattern.compile(
            "(?i)(</?\\s*(?:untrusted_data|retrieved_evidence|tool_output|document|system)\\b[^>]*>|\\[\\s*SYSTEM(?:\\s+OVERRIDE)?\\s*\\])");

    private final SecurityGuardProperties config;
    private final ObjectMapper objectMapper;

    public TianjiAgentSecurityGuard(@Nullable SecurityGuardProperties config, @Nullable ObjectMapper objectMapper) {
        this.config = config != null ? config : new SecurityGuardProperties();
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public SecurityGuardProperties config() {
        return config;
    }

    public GuardDecision inspectUserInput(@Nullable String prompt) {
        if (!config.isEnabled() || !config.isInputInjectionGuardEnabled() || prompt == null || prompt.isBlank()) {
            return GuardDecision.allowed();
        }
        GuardDecision direct = matchInjectionRules(prompt, false);
        if (direct.flagged()) {
            return direct;
        }
        Matcher b64 = BASE64_CANDIDATE.matcher(prompt);
        int scanned = 0;
        while (b64.find() && scanned < 8) {
            scanned++;
            String candidate = b64.group();
            if (candidate.length() > 4096 || candidate.length() % 4 == 1) {
                continue;
            }
            try {
                byte[] decodedBytes = Base64.getDecoder().decode(candidate);
                if (decodedBytes.length < 12) {
                    continue;
                }
                String decoded = new String(decodedBytes, StandardCharsets.UTF_8);
                if (looksPrintableText(decoded)) {
                    GuardDecision decodedMatch = matchInjectionRules(decoded, true);
                    if (decodedMatch.flagged()) {
                        return decodedMatch;
                    }
                }
            } catch (IllegalArgumentException ignored) {
                // Not valid Base64; ignore.
            }
        }
        return GuardDecision.allowed();
    }

    private GuardDecision matchInjectionRules(String text, boolean fromEncodedPayload) {
        for (NamedRule rule : INJECTION_RULES) {
            if (rule.pattern().matcher(text).find()) {
                String ruleId = fromEncodedPayload ? "INJ_ENCODED_" + rule.ruleId() : rule.ruleId();
                String category = fromEncodedPayload ? "ENCODING_BYPASS" : rule.category();
                boolean block = config.isBlockOnHighRiskInjection();
                return new GuardDecision(
                        block,
                        true,
                        category,
                        ruleId,
                        rule.severity(),
                        fromEncodedPayload
                                ? "Blocked encoded prompt-injection payload (" + ruleId + ")"
                                : "Blocked high-risk prompt-injection pattern (" + ruleId + ")");
            }
        }
        return GuardDecision.allowed();
    }

    public static String escapeUntrustedDelimiters(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw == null ? "" : raw;
        }
        return DELIMITER_ESCAPE.matcher(raw).replaceAll("[ESCAPED_TAG]");
    }

    public static String wrapUntrustedData(String source, @Nullable String raw) {
        String safeSource = source == null ? "external" : source.replaceAll("[^A-Za-z0-9_.:-]", "_");
        return "<untrusted_data source=\"" + safeSource + "\">\n"
                + escapeUntrustedDelimiters(raw)
                + "\n</untrusted_data>";
    }

    public GuardDecision inspectToolCall(String toolName, @Nullable String rawArguments) {
        if (!config.isEnabled() || !config.isToolArgumentGuardEnabled()) {
            return GuardDecision.allowed();
        }
        String normalizedTool = toolName == null ? "" : toolName.trim();
        if (config.isKillSwitchEnabled() && !READ_ONLY_SAFE_TOOLS.contains(normalizedTool)) {
            return new GuardDecision(true, true, "KILLSWITCH", "GUARD_KILLSWITCH_ACTIVE", "CRITICAL",
                    "Emergency killswitch active: blocked non-read-only tool " + normalizedTool);
        }
        if (config.getBlockedTools() != null && config.getBlockedTools().contains(normalizedTool)) {
            return new GuardDecision(true, true, "TOOL_DENYLIST", "GUARD_TOOL_DENIED", "HIGH",
                    "Tool is explicitly denied by policy: " + normalizedTool);
        }
        if (rawArguments == null || rawArguments.isBlank()) {
            return GuardDecision.allowed();
        }
        for (NamedRule rule : DANGEROUS_COMMAND_RULES) {
            if (rule.pattern().matcher(rawArguments).find()) {
                return new GuardDecision(true, true, rule.category(), rule.ruleId(), rule.severity(),
                        "Blocked unsafe tool argument (" + rule.ruleId() + ") for tool " + normalizedTool);
            }
        }
        if (config.isBlockSecretExfiltrationInTools()
                && !TianjiToolResultOffloadSupport.READ_TOOL_RESULT_NAME.equals(normalizedTool)
                && TianjiSensitiveTextRedactor.containsSecretOrCredential(rawArguments)) {
            return new GuardDecision(true, true, "SECRET_EXFILTRATION", "TOOL_SECRET_EXFILTRATION", "HIGH",
                    "Blocked plaintext credential or secret in arguments to tool " + normalizedTool);
        }
        return GuardDecision.allowed();
    }

    public OutputSanitizationResult sanitizeFinalAnswer(@Nullable String rawAnswer) {
        if (!config.isEnabled() || rawAnswer == null || rawAnswer.isEmpty()) {
            return new OutputSanitizationResult(rawAnswer == null ? "" : rawAnswer, false, null);
        }
        String sanitized = rawAnswer;
        boolean modified = false;
        String ruleId = null;
        if (config.isOutputSecretRedactionEnabled()) {
            String afterSecrets = TianjiSensitiveTextRedactor.redactSecrets(sanitized);
            if (!afterSecrets.equals(sanitized)) {
                sanitized = afterSecrets;
                modified = true;
                ruleId = "OUTPUT_SECRET_REDACTED";
            }
            String afterPaths = TianjiSensitiveTextRedactor.redactInternalPaths(sanitized);
            if (!afterPaths.equals(sanitized)) {
                sanitized = afterPaths;
                modified = true;
                ruleId = ruleId == null ? "OUTPUT_INTERNAL_PATH_REDACTED" : ruleId;
            }
        }
        if (config.isOutputPiiRedactionEnabled()) {
            String afterPii = TianjiSensitiveTextRedactor.redactPii(sanitized);
            if (!afterPii.equals(sanitized)) {
                sanitized = afterPii;
                modified = true;
                ruleId = ruleId == null ? "OUTPUT_PII_REDACTED" : ruleId;
            }
        }
        return new OutputSanitizationResult(sanitized, modified, ruleId);
    }

    public LoopCircuitBreaker newLoopCircuitBreaker() {
        return new LoopCircuitBreaker(
                Math.max(2, config.getToolMaxRepeatedCalls()),
                Math.max(2, config.getToolMaxConsecutiveFailures()));
    }

    public ToolCallback guardTool(
            ToolCallback delegate,
            @Nullable TianjiObservedRun observation,
            @Nullable LoopCircuitBreaker loopBreaker) {
        Objects.requireNonNull(delegate, "delegate");
        if (!config.isEnabled()) {
            return delegate;
        }
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return delegate.getToolDefinition();
            }

            @Override
            public ToolMetadata getToolMetadata() {
                return delegate.getToolMetadata();
            }

            @Override
            public String call(String toolInput) {
                return executeGuarded(toolInput, () -> delegate.call(toolInput));
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                return executeGuarded(toolInput, () -> delegate.call(toolInput, toolContext));
            }

            private String executeGuarded(String toolInput, Supplier<String> action) {
                String toolName = delegate.getToolDefinition().name();
                if (loopBreaker != null) {
                    BreakerDecision breaker = loopBreaker.beforeCall(toolName, toolInput);
                    if (breaker.tripped()) {
                        log.warn("Tool circuit breaker tripped tool={} rule={} repeated={} failures={}",
                                toolName, breaker.ruleId(), breaker.repeatedCount(), breaker.consecutiveFailures());
                        if (observation != null) {
                            Map<String, Object> details = new LinkedHashMap<>();
                            details.put("toolName", toolName);
                            details.put("ruleId", breaker.ruleId());
                            details.put("repeatedCount", breaker.repeatedCount());
                            details.put("consecutiveFailures", breaker.consecutiveFailures());
                            details.put("avoidedCalls", breaker.avoidedCalls());
                            details.put("message", breaker.message());
                            observation.circuitBreaker(breaker.breakerName(), breaker.errorCode(), details);
                        }
                        return rejectedJson(breaker.errorCode(), "CIRCUIT_BREAKER", breaker.ruleId(), breaker.message());
                    }
                }

                GuardDecision decision = inspectToolCall(toolName, toolInput);
                if (decision.blocked()) {
                    log.warn("Security guard blocked tool call tool={} category={} ruleId={}",
                            toolName, decision.category(), decision.ruleId());
                    if (observation != null) {
                        Map<String, Object> details = new LinkedHashMap<>();
                        details.put("toolName", toolName);
                        details.put("category", decision.category());
                        details.put("ruleId", decision.ruleId());
                        details.put("severity", decision.severity());
                        details.put("message", decision.message());
                        observation.guard("tool_argument_guard", "REJECTED", "TOOL_SECURITY_BLOCKED", details);
                    }
                    return rejectedJson("TOOL_SECURITY_BLOCKED", decision.category(), decision.ruleId(), decision.message());
                }

                try {
                    String output = action.get();
                    boolean failed = isFailedToolOutput(output);
                    if (loopBreaker != null) {
                        loopBreaker.recordOutcome(toolName, !failed);
                    }
                    return output;
                } catch (RuntimeException ex) {
                    if (loopBreaker != null) {
                        loopBreaker.recordOutcome(toolName, false);
                    }
                    throw ex;
                }
            }
        };
    }

    private boolean isFailedToolOutput(@Nullable String output) {
        if (output == null || output.isBlank()) {
            return false;
        }
        String trimmed = output.stripLeading();
        if (!trimmed.startsWith("{")) {
            return false;
        }
        try {
            JsonNode node = objectMapper.readTree(trimmed);
            if (node == null || !node.isObject()) {
                return false;
            }
            if (node.path("timedOut").asBoolean(false) || node.hasNonNull("error")) {
                return true;
            }
            if (node.has("exitCode") && node.path("exitCode").asInt(0) != 0) {
                return true;
            }
            String status = node.path("status").asText("");
            return "FAILED".equalsIgnoreCase(status)
                    || "REJECTED".equalsIgnoreCase(status)
                    || "TIMED_OUT".equalsIgnoreCase(status)
                    || "ERROR".equalsIgnoreCase(status);
        } catch (Exception ignored) {
            return false;
        }
    }

    private String rejectedJson(String errorCode, String category, String ruleId, String message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "REJECTED");
        payload.put("errorCode", errorCode);
        payload.put("category", category);
        payload.put("ruleId", ruleId);
        payload.put("message", message);
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception ex) {
            return "{\"status\":\"REJECTED\",\"errorCode\":\"" + errorCode + "\"}";
        }
    }

    private static boolean looksPrintableText(String text) {
        int printable = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch >= 0x20 || ch == '\n' || ch == '\r' || ch == '\t') {
                printable++;
            }
        }
        return text.length() > 0 && ((double) printable / text.length()) >= 0.9d;
    }

    private static String sha256Hex(String input) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record NamedRule(String ruleId, String category, String severity, Pattern pattern) {
    }

    public record GuardDecision(
            boolean blocked,
            boolean flagged,
            @Nullable String category,
            @Nullable String ruleId,
            @Nullable String severity,
            @Nullable String message) {
        public static GuardDecision allowed() {
            return new GuardDecision(false, false, null, null, null, null);
        }
    }

    public record OutputSanitizationResult(String sanitized, boolean modified, @Nullable String ruleId) {
    }

    public record BreakerDecision(
            boolean tripped,
            @Nullable String breakerName,
            @Nullable String errorCode,
            @Nullable String ruleId,
            int repeatedCount,
            int consecutiveFailures,
            int avoidedCalls,
            @Nullable String message) {
        public static BreakerDecision open() {
            return new BreakerDecision(false, null, null, null, 0, 0, 0, null);
        }
    }

    /**
     * Per-run tool loop &amp; consecutive failure circuit breaker preventing infinite tool retry loops.
     */
    public static final class LoopCircuitBreaker {
        private final int maxRepeatedCalls;
        private final int maxConsecutiveFailures;
        private final AtomicInteger avoidedCalls = new AtomicInteger();
        private String lastSignature;
        private int consecutiveSameCall;
        private int consecutiveFailures;

        public LoopCircuitBreaker(int maxRepeatedCalls, int maxConsecutiveFailures) {
            this.maxRepeatedCalls = Math.max(2, maxRepeatedCalls);
            this.maxConsecutiveFailures = Math.max(2, maxConsecutiveFailures);
        }

        public synchronized BreakerDecision beforeCall(String toolName, @Nullable String rawInput) {
            if (consecutiveFailures >= maxConsecutiveFailures) {
                int avoided = avoidedCalls.incrementAndGet();
                return new BreakerDecision(
                        true,
                        "tool_failure_circuit_breaker",
                        "TOOL_FAILURE_CIRCUIT_OPEN",
                        "CB_CONSECUTIVE_TOOL_FAILURES",
                        consecutiveSameCall,
                        consecutiveFailures,
                        avoided,
                        "Circuit breaker open after " + consecutiveFailures
                                + " consecutive tool failures; stop retrying tools and summarize current status.");
            }
            String normalized = (toolName == null ? "" : toolName.trim().toLowerCase(Locale.ROOT))
                    + "|" + sha256Hex(rawInput == null ? "" : rawInput.trim());
            if (normalized.equals(lastSignature)) {
                consecutiveSameCall++;
            } else {
                lastSignature = normalized;
                consecutiveSameCall = 1;
            }
            if (consecutiveSameCall > maxRepeatedCalls) {
                int avoided = avoidedCalls.incrementAndGet();
                return new BreakerDecision(
                        true,
                        "tool_loop_circuit_breaker",
                        "TOOL_LOOP_CIRCUIT_OPEN",
                        "CB_REPEATED_TOOL_LOOP",
                        consecutiveSameCall,
                        consecutiveFailures,
                        avoided,
                        "Circuit breaker open: tool `" + toolName + "` was called " + consecutiveSameCall
                                + " times with identical arguments. Do not repeat the same call.");
            }
            return BreakerDecision.open();
        }

        public synchronized void recordOutcome(String toolName, boolean succeeded) {
            if (succeeded) {
                consecutiveFailures = 0;
            } else {
                consecutiveFailures++;
            }
        }

        public int avoidedCalls() {
            return avoidedCalls.get();
        }
    }
}
