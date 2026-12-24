package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Apply before enqueue. Never pass raw model/transport objects or binary bodies into this boundary. */
@RequiredArgsConstructor
public final class TianjiObservationContent {
    private static final String MASK = "[redacted]";
    private static final int LIMIT = 48 * 1024;
    private static final Pattern PRIVATE_KEY = Pattern.compile(
            "(?is)-----BEGIN [^\\r\\n-]*PRIVATE KEY-----.*?(?:-----END [^\\r\\n-]*PRIVATE KEY-----|\\z)");
    private static final Pattern AUTH = Pattern.compile("(?i)\\b(?:bearer|basic)\\s+[A-Za-z0-9._~+/=-]+");
    private static final Pattern TOKEN = Pattern.compile(
            "(?i)(?:\\beyJ[\\w-]+\\.[\\w-]+\\.[\\w-]+|\\b(?:sk-|glpat-|ghp_|github_pat_)[\\w.-]{8,}|(?:data:[\\w.+-]+/[\\w.+-]+;base64,)[\\w+/=]+)");
    private static final Pattern FIELD = Pattern.compile(
            "(?i)([\"']?(?:[a-z0-9_.-]{0,48})?(?:password|passwd|pwd|token|secret|authorization|cookie|api[_-]?key|access[_-]?key|signature|private[_-]?key|密码|口令|密钥|令牌)[\"']?\\s*[:=：]\\s*)"
            + "(?:\"(?:[^\"\\\\]++|\\\\.)*+\"|'[^'\\n]*'|[^\\s,;&}]+)");
    private static final Pattern URL_USERINFO = Pattern.compile(
            "(?i)([a-z][a-z0-9+.-]{0,25}://)[^\\s/@]{0,150}:[^\\s/@]{1,150}@");
    private static final Pattern HTTP_CREDENTIAL = Pattern.compile(
            "(?i)(\\b(?:set-cookie|cookie|authorization|proxy-authorization)\\s*:\\s*)[^\\r\\n]*");
    // Model JSON and code samples can contain escaped object keys and values.
    private static final Pattern ESCAPED_FIELD = Pattern.compile(
            "(?i)((?:password|passwd|pwd|token|secret|authorization|cookie|api[_-]?key|access[_-]?key"
                    + "|credential|signature|private[_-]?key|密码|口令|密钥|令牌)\\\\+[\"']\\s*[:=：]\\s*)"
                    + "(?:\\\\+[\"'].*?(?:\\\\+[\"']|\\r|\\n|\\z)|[^\\s,;&}]+)");
    private static final Pattern LONG_BYTES = Pattern.compile("(?<![A-Za-z0-9+/])[a-zA-Z0-9+/]{512,}={0,2}");
    private final ObjectMapper mapper;

    ObjectNode bound(Map<String, ?> source) {
        Budget budget = new Budget();
        ObjectNode result = mapper.createObjectNode();
        for (var entry : source.entrySet()) {
            if (!budget.available()) break;
            Object value = entry.getValue();
            if (value == null) continue;
            String key = entry.getKey();
            result.set(key, sensitive(key) ? mapper.getNodeFactory().textNode(MASK)
                    : scrub(value instanceof JsonNode n ? n : mapper.valueToTree(value), budget, 0));
        }
        if (budget.cut) result.put("truncated", true);
        try {
            if (mapper.writeValueAsBytes(result).length <= LIMIT) return result;
            // Encoded control characters or long property names can exceed the character budget.
            return mapper.createObjectNode().put("truncated", true).put("preview", prefix(result.toString(), 6_000));
        } catch (JsonProcessingException invalid) {
            return mapper.createObjectNode().put("truncated", true);
        }
    }

    JsonNode parse(String raw) {
        if (raw == null) return mapper.nullNode();
        if (raw.length() <= 128_000 && (raw.stripLeading().startsWith("{") || raw.stripLeading().startsWith("["))) {
            try {
                JsonNode parsed = mapper.readTree(raw);
                if (parsed != null) return parsed;
            } catch (JsonProcessingException ignored) {
                // Persist the redacted text of a malformed result, never the parser's diagnostic.
            }
        }
        return mapper.getNodeFactory().textNode(raw);
    }

    private JsonNode scrub(JsonNode value, Budget budget, int level) {
        if (level > 9 || !budget.available()) {
            budget.cut = true;
            return mapper.nullNode();
        }
        budget.nodes--;
        if (value.isObject()) {
            ObjectNode output = mapper.createObjectNode();
            var fields = value.fields();
            while (fields.hasNext() && budget.available()) {
                var field = fields.next();
                String key = prefix(mask(field.getKey()), 120);
                if (sensitive(field.getKey()) || sensitive(key)) output.put(key, MASK);
                else output.set(key, scrub(field.getValue(), budget, level + 1));
            }
            return output;
        }
        if (value.isArray()) {
            ArrayNode array = mapper.createArrayNode();
            for (JsonNode item : value) {
                if (!budget.available()) break;
                array.add(scrub(item, budget, level + 1));
            }
            return array;
        }
        if (value.isTextual()) {
            String raw = value.asText();
            if (raw.length() > 128_000) budget.cut = true;
            String clean = mask(prefix(raw, 128_000));
            int max = Math.min(16_000, budget.characters);
            if (clean.length() > max) budget.cut = true;
            String limited = prefix(clean, max);
            budget.characters -= limited.length();
            return mapper.getNodeFactory().textNode(limited);
        }
        if (value.isBoolean() || value.isNumber() || value.isNull()) return value;
        return mapper.getNodeFactory().textNode(MASK);
    }

    private static boolean sensitive(String key) {
        String k = key.replace("-", "").replace("_", "").toLowerCase(Locale.ROOT);
        return k.contains("authorization") || k.contains("secret") || k.contains("password") || k.contains("passwd")
                || k.contains("apikey") || k.contains("privatekey") || k.contains("accesskey") || k.contains("credential")
                || k.endsWith("token") || k.contains("cookie") || k.contains("signature") || k.equals("pwd")
                || k.endsWith("base64") || k.equals("previewurl") || k.equals("downloadurl") || k.equals("headers")
                || k.contains("thoughtsignature") || k.startsWith("reasoning") || k.equals("chainofthought")
                || k.contains("密码") || k.contains("密钥") || k.contains("令牌") || k.contains("口令");
    }

    static String mask(String value) {
        String clean = PRIVATE_KEY.matcher(value).replaceAll(MASK);
        clean = AUTH.matcher(clean).replaceAll(MASK);
        clean = TOKEN.matcher(clean).replaceAll(MASK);
        clean = HTTP_CREDENTIAL.matcher(clean).replaceAll("$1" + MASK);
        clean = ESCAPED_FIELD.matcher(clean).replaceAll("$1" + MASK);
        clean = FIELD.matcher(clean).replaceAll("$1" + MASK);
        clean = URL_USERINFO.matcher(clean).replaceAll("$1" + MASK + "@");
        return LONG_BYTES.matcher(clean).replaceAll(MASK);
    }

    static String prefix(String input, int limit) {
        if (input == null || input.length() <= limit) return input;
        int end = limit > 0 && Character.isHighSurrogate(input.charAt(limit - 1)) ? limit - 1 : limit;
        return input.substring(0, end);
    }

    private static final class Budget {
        private int characters = 35_000;
        private int nodes = 500;
        private boolean cut;
        boolean available() {
            if (characters > 0 && nodes > 0) return true;
            cut = true;
            return false;
        }
    }
}
