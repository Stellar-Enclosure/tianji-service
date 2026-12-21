package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import lombok.extern.slf4j.Slf4j;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Per-tenant HKDF-SHA256 + AES-256-GCM cipher for turn context full-content payloads stored in S3
 * under {@code tianji-context/{tenant}/{ownerHash}/{chatId}/{runId}} with mandatory secret redaction
 * and 7-day retention (§5.1).
 */
@Slf4j
public class TianjiContextContentCryptoService {

    private static final byte FORMAT_VERSION = 1;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final byte[] HKDF_SALT = "stellar-tianji-context-hkdf-v1".getBytes(StandardCharsets.UTF_8);

    private final byte[] masterKeyMaterial;
    private final Duration retentionTtl;
    private final ObjectMapper objectMapper;
    private final SecureRandom secureRandom = new SecureRandom();

    public TianjiContextContentCryptoService(
            TianjiIntegratedRuntimeProperties properties,
            ObjectMapper objectMapper) {
        Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper")
                .copy()
                .findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        Duration configuredTtl = properties.getContextContentTtl();
        this.retentionTtl = (configuredTtl == null || configuredTtl.isNegative() || configuredTtl.isZero())
                ? Duration.ofDays(7)
                : configuredTtl;
        this.masterKeyMaterial = loadMasterKey(properties);
    }

    /** Package-private constructor for deterministic unit tests without filesystem secrets. */
    TianjiContextContentCryptoService(byte[] masterKeyMaterial, Duration retentionTtl, ObjectMapper objectMapper) {
        if (masterKeyMaterial == null || masterKeyMaterial.length < 16) {
            throw new IllegalArgumentException("Master key material must be at least 16 bytes");
        }
        this.masterKeyMaterial = masterKeyMaterial.clone();
        this.retentionTtl = Objects.requireNonNull(retentionTtl, "retentionTtl");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper")
                .copy()
                .findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    public EncryptedPayloadVO encryptPayload(
            long tenantId,
            String ownerHash,
            String chatId,
            String runId,
            TurnContextContentVO rawContent,
            Instant now) {
        Objects.requireNonNull(rawContent, "rawContent");
        Objects.requireNonNull(now, "now");
        TurnContextContentVO redacted = redactContent(rawContent);
        String objectKey = buildObjectKey(tenantId, ownerHash, chatId, runId);
        try {
            byte[] plaintext = objectMapper.writeValueAsBytes(redacted);
            String sha256 = sha256Hex(plaintext);
            byte[] tenantKey = deriveTenantKey(tenantId);
            byte[] iv = new byte[GCM_IV_BYTES];
            secureRandom.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(tenantKey, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(aadBytes(tenantId, ownerHash, chatId, runId));
            byte[] ciphertext = cipher.doFinal(plaintext);

            ByteBuffer envelope = ByteBuffer.allocate(1 + GCM_IV_BYTES + ciphertext.length);
            envelope.put(FORMAT_VERSION);
            envelope.put(iv);
            envelope.put(ciphertext);
            return new EncryptedPayloadVO(
                    objectKey,
                    envelope.array(),
                    sha256,
                    now.plus(retentionTtl));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to encrypt turn context content", ex);
        }
    }

    public TurnContextContentVO decryptPayload(
            long tenantId,
            String ownerHash,
            String chatId,
            String runId,
            byte[] envelopeBytes) {
        if (envelopeBytes == null || envelopeBytes.length <= 1 + GCM_IV_BYTES + 16) {
            throw new IllegalArgumentException("Invalid encrypted context envelope");
        }
        try {
            ByteBuffer buf = ByteBuffer.wrap(envelopeBytes);
            byte version = buf.get();
            if (version != FORMAT_VERSION) {
                throw new IllegalStateException("Unsupported context cipher version: " + version);
            }
            byte[] iv = new byte[GCM_IV_BYTES];
            buf.get(iv);
            byte[] ciphertext = new byte[buf.remaining()];
            buf.get(ciphertext);

            byte[] tenantKey = deriveTenantKey(tenantId);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(tenantKey, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(aadBytes(tenantId, ownerHash, chatId, runId));
            byte[] plaintext = cipher.doFinal(ciphertext);
            return objectMapper.readValue(plaintext, TurnContextContentVO.class);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to decrypt turn context content", ex);
        }
    }

    public static String buildObjectKey(long tenantId, String ownerHash, String chatId, String runId) {
        String safeOwner = sanitizeSegment(ownerHash, "owner");
        String safeChat = sanitizeSegment(chatId, "chat-ephemeral");
        String safeRun = sanitizeSegment(runId, "run");
        return "tianji-context/" + tenantId + "/" + safeOwner + "/" + safeChat + "/" + safeRun;
    }

    private static TurnContextContentVO redactContent(TurnContextContentVO raw) {
        List<RenderedMessageVO> redactedMessages = raw.messages() == null ? List.of() : raw.messages().stream()
                .map(m -> new RenderedMessageVO(
                        m.zone(),
                        m.role(),
                        TianjiSensitiveTextRedactor.redactSecrets(m.content()),
                        m.toolCalls() == null ? List.of() : m.toolCalls().stream()
                                .map(tc -> {
                                    Map<String, Object> copy = new LinkedHashMap<>();
                                    tc.forEach((k, v) -> copy.put(k, v instanceof String s
                                            ? TianjiSensitiveTextRedactor.redactSecrets(s) : v));
                                    return Map.copyOf(copy);
                                })
                                .toList()))
                .toList();
        return new TurnContextContentVO(
                1,
                raw.runId(),
                raw.chatId(),
                raw.agentKey(),
                raw.agentVersion(),
                raw.modelAlias(),
                TianjiSensitiveTextRedactor.redactSecrets(raw.systemInstruction()),
                TianjiSensitiveTextRedactor.redactSecrets(raw.rollingSummary()),
                TianjiSensitiveTextRedactor.redactSecrets(raw.userMemoryBlock()),
                TianjiSensitiveTextRedactor.redactSecrets(raw.retrievedEvidenceBlock()),
                redactedMessages,
                raw.toolNames() == null ? List.of() : List.copyOf(raw.toolNames()),
                TianjiSensitiveTextRedactor.redactSecrets(raw.modelAnswer()),
                raw.capturedAt());
    }

    private byte[] deriveTenantKey(long tenantId) throws Exception {
        Mac prkMac = Mac.getInstance("HmacSHA256");
        prkMac.init(new SecretKeySpec(HKDF_SALT, "HmacSHA256"));
        byte[] prk = prkMac.doFinal(masterKeyMaterial);

        Mac okmMac = Mac.getInstance("HmacSHA256");
        okmMac.init(new SecretKeySpec(prk, "HmacSHA256"));
        byte[] info = ("tianji-context-aes256gcm:tenant:" + tenantId).getBytes(StandardCharsets.UTF_8);
        okmMac.update(info);
        okmMac.update((byte) 0x01);
        return okmMac.doFinal();
    }

    private static byte[] aadBytes(long tenantId, String ownerHash, String chatId, String runId) {
        String aad = tenantId + "|" + sanitizeSegment(ownerHash, "owner") + "|"
                + sanitizeSegment(chatId, "chat-ephemeral") + "|" + sanitizeSegment(runId, "run");
        return aad.getBytes(StandardCharsets.UTF_8);
    }

    private byte[] loadMasterKey(TianjiIntegratedRuntimeProperties properties) {
        String keyFile = properties.getContextEncryptionKeyFile();
        if (keyFile != null && !keyFile.isBlank()) {
            Path path = Path.of(keyFile.trim());
            if (Files.isReadable(path)) {
                try {
                    String raw = Files.readString(path, StandardCharsets.UTF_8).trim();
                    byte[] decoded = decodeKeyText(raw);
                    if (decoded.length >= 16) {
                        log.info("Loaded Tianji context encryption master key from mounted secret file");
                        return decoded;
                    }
                } catch (Exception ex) {
                    throw new IllegalStateException("Failed to load Tianji context encryption key file", ex);
                }
            }
            if ("S3".equalsIgnoreCase(properties.getStorageMode())) {
                throw new IllegalStateException("Required Tianji context encryption key file is missing in S3 mode");
            }
        } else if ("S3".equalsIgnoreCase(properties.getStorageMode())) {
            throw new IllegalStateException("contextEncryptionKeyFile must be configured when storageMode=S3");
        }
        byte[] ephemeral = new byte[32];
        secureRandom.nextBytes(ephemeral);
        log.info("Initialized ephemeral in-memory context encryption key for INLINE mode");
        return ephemeral;
    }

    private static byte[] decodeKeyText(String raw) {
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("Context encryption key file is empty");
        }
        try {
            byte[] b64 = Base64.getDecoder().decode(raw);
            if (b64.length >= 16) {
                return b64;
            }
        } catch (IllegalArgumentException ignored) {
            // Fall back to raw UTF-8 key material
        }
        return raw.getBytes(StandardCharsets.UTF_8);
    }

    private static String sanitizeSegment(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String cleaned = raw.trim().replaceAll("[^A-Za-z0-9_.-]", "_");
        return cleaned.isEmpty() ? fallback : cleaned;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    public record EncryptedPayloadVO(
            String objectKey,
            byte[] ciphertext,
            String plaintextSha256,
            Instant expiresAt) {
    }

    public record RenderedMessageVO(
            String zone,
            String role,
            String content,
            List<Map<String, Object>> toolCalls) {
    }

    public record TurnContextContentVO(
            int schemaVersion,
            String runId,
            String chatId,
            String agentKey,
            long agentVersion,
            String modelAlias,
            String systemInstruction,
            String rollingSummary,
            String userMemoryBlock,
            String retrievedEvidenceBlock,
            List<RenderedMessageVO> messages,
            List<String> toolNames,
            String modelAnswer,
            Instant capturedAt) {
    }
}
