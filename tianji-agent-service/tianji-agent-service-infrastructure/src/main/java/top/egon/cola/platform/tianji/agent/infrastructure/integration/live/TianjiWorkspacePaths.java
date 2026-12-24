package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;

/** Bounds and canonical paths shared by workspace storage, tools, and sandbox exchange. */
public final class TianjiWorkspacePaths {

    public static final int MAX_FILES = 128;
    public static final int MAX_PATH_CHARS = 240;
    public static final int MAX_FILE_BYTES = 1024 * 1024;
    public static final int MAX_TOTAL_BYTES = 4 * 1024 * 1024;
    public static final int MAX_SNAPSHOT_BYTES = 6 * 1024 * 1024;
    public static final int MAX_OUTPUT_CHARS = 8_192;

    private TianjiWorkspacePaths() {
    }

    static String file(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > MAX_PATH_CHARS
                || raw.startsWith("/") || raw.endsWith("/") || raw.contains("\\")
                || raw.contains(":") || !raw.equals(raw.strip())) {
            throw new IllegalArgumentException("Invalid workspace-relative file path");
        }
        String[] segments = raw.split("/", -1);
        if (segments.length > 12) {
            throw new IllegalArgumentException("Workspace path exceeds maximum depth");
        }
        for (String segment : segments) {
            if (segment.isBlank() || !segment.equals(segment.strip()) || segment.length() > 100
                    || segment.equals(".") || segment.startsWith("..") || segment.equals(".git")
                    || segment.getBytes(StandardCharsets.UTF_8).length > 200
                    || segment.codePoints().anyMatch(Character::isISOControl)
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(segment)) {
                throw new IllegalArgumentException("Invalid workspace-relative path segment");
            }
        }
        return raw;
    }

    static String directory(String raw) {
        return raw == null || raw.isEmpty() || ".".equals(raw) ? "" : file(raw);
    }

    static NavigableMap<String, byte[]> freeze(Map<String, byte[]> files) {
        Objects.requireNonNull(files, "workspace files");
        if (files.size() > MAX_FILES) throw limit("Workspace has too many files");
        var sorted = new TreeMap<String, byte[]>();
        long total = 0;
        for (var entry : files.entrySet()) {
            String path = file(entry.getKey());
            byte[] bytes = Objects.requireNonNull(entry.getValue(), "file bytes");
            if (bytes.length > MAX_FILE_BYTES) throw limit("Workspace file exceeds size limit");
            total += bytes.length;
            if (total > MAX_TOTAL_BYTES) throw limit("Workspace exceeds total size limit");
            sorted.put(path, bytes.clone());
        }
        for (String path : sorted.keySet()) {
            int slash = path.lastIndexOf('/');
            while (slash > 0) {
                if (sorted.containsKey(path.substring(0, slash))) {
                    throw new IllegalArgumentException("Workspace file conflicts with a directory");
                }
                slash = path.lastIndexOf('/', slash - 1);
            }
        }
        return Collections.unmodifiableNavigableMap(sorted);
    }

    private static TianjiWorkspaceService.WorkspaceException limit(String message) {
        return new TianjiWorkspaceService.WorkspaceException("WORKSPACE_LIMIT", message);
    }

    static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    static String text(byte[] bytes) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
            if (text.indexOf('\u0000') >= 0) throw new IllegalArgumentException("File is binary");
            return text;
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException("File is not valid UTF-8 text");
        }
    }

    static byte[] encodeText(String text) {
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(text) || text.indexOf('\u0000') >= 0) {
            throw new IllegalArgumentException("Invalid UTF-8 text");
        }
        byte[] encoded = text.getBytes(StandardCharsets.UTF_8);
        if (encoded.length > MAX_FILE_BYTES) throw limit("Workspace file exceeds size limit");
        return encoded;
    }

    static String clip(String value, int maximum) {
        if (value == null) return "";
        if (value.length() <= maximum) return value;
        int end = maximum;
        if (Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end);
    }
}
