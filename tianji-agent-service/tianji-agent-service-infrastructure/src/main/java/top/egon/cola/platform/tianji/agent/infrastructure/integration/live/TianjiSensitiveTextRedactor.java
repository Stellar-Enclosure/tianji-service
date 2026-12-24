package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Shared credential/secret redactor and PII safety detector used by turn-context content capture (§5.1)
 * and automatic memory extraction safety gates (§3.2).
 */
public final class TianjiSensitiveTextRedactor {

    public static final String REDACTED_PLACEHOLDER = "[REDACTED]";

    private static final Pattern PEM_PRIVATE_KEY = Pattern.compile(
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BEARER_TOKEN = Pattern.compile(
            "(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]{12,}");
    private static final Pattern KNOWN_API_TOKENS = Pattern.compile(
            "\\b(?:sk-[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{20,}|ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|"
                    + "glpat-[A-Za-z0-9_-]{16,}|tq_[A-Za-z0-9_-]{16,}|AKIA[0-9A-Z]{16}|ASIA[0-9A-Z]{16}|"
                    + "eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,})\\b");
    private static final Pattern URI_CREDENTIALS = Pattern.compile(
            "([a-zA-Z][a-zA-Z0-9+.-]*://[^/:\\s@]{1,64}:)([^@\\s]{4,128})(@)");
    private static final Pattern KEY_VALUE_SECRET = Pattern.compile(
            "(?i)\\b(password|passwd|pwd|secret|api[_-]?key|access[_-]?key|secret[_-]?key|client[_-]?secret|"
                    + "private[_-]?key|auth[_-]?token|access[_-]?token|refresh[_-]?token)"
                    + "(\\s*[:=]\\s*[\"']?)([^\\s\"',;}{\\]\\)]{4,})([\"']?)");

    private static final List<Pattern> SECRET_DETECTORS = List.of(
            PEM_PRIVATE_KEY,
            BEARER_TOKEN,
            KNOWN_API_TOKENS,
            URI_CREDENTIALS,
            KEY_VALUE_SECRET
    );

    private static final Pattern CN_ID_CARD = Pattern.compile(
            "(?<![0-9A-Za-z])([1-9]\\d{2})\\d{11}(\\d{3}[0-9Xx])(?![0-9A-Za-z])");
    private static final Pattern CN_MOBILE = Pattern.compile(
            "(?<![0-9A-Za-z])((?:\\+?86[-\\s]?)?1[3-9]\\d)\\d{4}(\\d{4})(?![0-9A-Za-z])");
    private static final Pattern BANK_CARD = Pattern.compile(
            "(?<![0-9A-Za-z])((?:62|4\\d|5[1-5])\\d{2})\\d{8,11}(\\d{4})(?![0-9A-Za-z])");
    private static final Pattern INTERNAL_HOME_PATH = Pattern.compile(
            "(/home/[A-Za-z0-9._-]+/|/Users/[A-Za-z0-9._-]+/)");

    private TianjiSensitiveTextRedactor() {
    }

    public static String redactSecrets(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw == null ? "" : raw;
        }
        String sanitized = PEM_PRIVATE_KEY.matcher(raw).replaceAll(REDACTED_PLACEHOLDER);
        sanitized = BEARER_TOKEN.matcher(sanitized).replaceAll("$1" + REDACTED_PLACEHOLDER);
        sanitized = KNOWN_API_TOKENS.matcher(sanitized).replaceAll(REDACTED_PLACEHOLDER);
        sanitized = URI_CREDENTIALS.matcher(sanitized).replaceAll("$1" + REDACTED_PLACEHOLDER + "$3");
        sanitized = KEY_VALUE_SECRET.matcher(sanitized).replaceAll("$1$2" + REDACTED_PLACEHOLDER + "$4");
        return sanitized;
    }

    public static String redactPii(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw == null ? "" : raw;
        }
        String sanitized = CN_ID_CARD.matcher(raw).replaceAll("$1***********$2");
        sanitized = CN_MOBILE.matcher(sanitized).replaceAll("$1****$2");
        sanitized = BANK_CARD.matcher(sanitized).replaceAll("$1********$2");
        return sanitized;
    }

    public static String redactInternalPaths(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw == null ? "" : raw;
        }
        return INTERNAL_HOME_PATH.matcher(raw).replaceAll("/home/[user]/");
    }

    public static boolean containsSecretOrCredential(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        for (Pattern pattern : SECRET_DETECTORS) {
            if (pattern.matcher(text).find()) {
                return true;
            }
        }
        return false;
    }

    public static boolean containsPersonalSensitiveInfo(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return CN_ID_CARD.matcher(text).find()
                || CN_MOBILE.matcher(text).find()
                || BANK_CARD.matcher(text).find();
    }
}
