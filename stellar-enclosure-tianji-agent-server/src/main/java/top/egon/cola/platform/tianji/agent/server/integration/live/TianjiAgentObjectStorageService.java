package top.egon.cola.platform.tianji.agent.server.integration.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import top.egon.cola.platform.tianji.agent.domain.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.domain.TrustedAgentActor;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeSqlHelper;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tenant- and owner-isolated multimodal attachment & sandbox artifact storage backed by Ceph RGW S3
 * ({@code business-files}: {@code agent-attachments/...} and {@code agent-artifacts/...}) with strict
 * 16-format MIME + magic-byte validation, 20 MiB cap, Yaoguang stateless document parsing, Yuheng audio
 * transcription, and INLINE memory fallback for local unit tests.
 */
@Slf4j
public class TianjiAgentObjectStorageService implements DisposableBean {

    public static final String ASSET_APP_NAME = "tianji-si-chat-asset";
    private static final int INLINE_PREVIEW_IMAGE_MAX_BYTES = 512 * 1024;
    private static final Set<String> TEXT_EXTS = Set.of("csv", "md", "txt");
    private static final Set<String> OOXML_EXTS = Set.of("docx", "pptx", "xlsx");

    @Nullable
    private final JdbcTemplate jdbc;
    private final TianjiIntegratedRuntimeProperties properties;
    private final YaoguangKnowledgeHttpClient yaoguangClient;
    private final YuhengCapabilitiesHttpClient yuhengCapabilitiesClient;
    private final ObjectMapper objectMapper;
    @Nullable
    private final S3Client s3Client;
    private final String s3Bucket;
    private final TianjiWorkspaceService workspaces;

    private final Map<String, byte[]> inlineBlobs = new ConcurrentHashMap<>();
    private final Map<String, StoredAssetMetaVO> inlineMetadata = new ConcurrentHashMap<>();

    public TianjiAgentObjectStorageService(
            @Nullable JdbcTemplate jdbc,
            TianjiIntegratedRuntimeProperties properties,
            YaoguangKnowledgeHttpClient yaoguangClient,
            YuhengCapabilitiesHttpClient yuhengCapabilitiesClient,
            ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.properties = Objects.requireNonNull(properties, "properties");
        this.yaoguangClient = Objects.requireNonNull(yaoguangClient, "yaoguangClient");
        this.yuhengCapabilitiesClient = Objects.requireNonNull(yuhengCapabilitiesClient, "yuhengCapabilitiesClient");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper")
                .copy()
                .findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        this.s3Bucket = properties.getS3Bucket() == null || properties.getS3Bucket().isBlank()
                ? "business-files" : properties.getS3Bucket().trim();

        boolean useS3 = "S3".equalsIgnoreCase(properties.getStorageMode())
                && properties.getS3Endpoint() != null
                && properties.getS3AccessKeyId() != null && !properties.getS3AccessKeyId().isBlank()
                && properties.getS3SecretAccessKey() != null && !properties.getS3SecretAccessKey().isBlank();
        if (useS3) {
            S3Client client = S3Client.builder()
                    .endpointOverride(properties.getS3Endpoint())
                    .region(Region.of(properties.getS3Region() == null || properties.getS3Region().isBlank()
                            ? "us-east-1" : properties.getS3Region()))
                    .credentialsProvider(StaticCredentialsProvider.create(
                            AwsBasicCredentials.create(properties.getS3AccessKeyId(), properties.getS3SecretAccessKey())))
                    .forcePathStyle(true)
                    .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                    .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                    .httpClientBuilder(UrlConnectionHttpClient.builder()
                            .connectionTimeout(Duration.ofSeconds(5))
                            .socketTimeout(Duration.ofSeconds(30)))
                    .overrideConfiguration(b -> b.apiCallTimeout(Duration.ofSeconds(45)))
                    .build();
            if (properties.isS3AutoCreateBucket()) {
                try {
                    client.headBucket(HeadBucketRequest.builder().bucket(this.s3Bucket).build());
                } catch (NoSuchBucketException missing) {
                    client.createBucket(CreateBucketRequest.builder().bucket(this.s3Bucket).build());
                } catch (Exception ex) {
                    log.warn("S3 bucket check skipped for {}: {}", this.s3Bucket, ex.getClass().getSimpleName());
                }
            }
            this.s3Client = client;
            log.info("Initialized TianjiAgentObjectStorageService in S3 mode: endpoint={}, bucket={}",
                    properties.getS3Endpoint(), this.s3Bucket);
        } else {
            this.s3Client = null;
            log.info("Initialized TianjiAgentObjectStorageService in INLINE mode");
        }
        this.workspaces = new TianjiWorkspaceService(jdbc, this, this.objectMapper);
    }

    @Override
    public void destroy() {
        if (s3Client != null) {
            s3Client.close();
        }
    }

    public AttachmentViewVO uploadAttachment(
            TrustedAgentActor actor,
            String chatId,
            String originalFileName,
            @Nullable String declaredMimeType,
            byte[] bytes) {
        Objects.requireNonNull(actor, "actor");
        if (chatId == null || chatId.isBlank()) {
            throw new IllegalArgumentException("chatId is required");
        }
        int maxBytes = Math.max(1024, properties.getMaxAttachmentBytes());
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("Uploaded file must not be empty");
        }
        if (bytes.length > maxBytes) {
            throw new IllegalArgumentException("Attachment exceeds maximum size of " + (maxBytes / (1024 * 1024)) + " MiB");
        }
        String safeName = sanitizeFileName(originalFileName);
        ValidatedMediaVO media = validateWhitelistAndMagicBytes(safeName, declaredMimeType, bytes);
        String attachmentId = "att-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        String objectKey = "agent-attachments/" + actor.tenantId() + "/" + sanitizePathSegment(chatId)
                + "/" + attachmentId + "-" + safeName;
        String sha256 = sha256Hex(bytes);

        putRawObject(objectKey, media.canonicalMimeType(), bytes);

        String extractedText = null;
        String transcriptText = null;
        if ("DOCUMENT".equals(media.kind())) {
            if (TEXT_EXTS.contains(media.extension())) {
                extractedText = new String(bytes, StandardCharsets.UTF_8);
            } else {
                extractedText = yaoguangClient.parseDocumentOnly(
                        actor.tenantId(), safeName, media.canonicalMimeType(), bytes);
            }
            if (extractedText != null && extractedText.length() > properties.getMaxExtractedDocumentChars()) {
                extractedText = extractedText.substring(0, properties.getMaxExtractedDocumentChars())
                        + "\n...[truncated to budget]";
            }
        } else if ("AUDIO".equals(media.kind())) {
            transcriptText = yuhengCapabilitiesClient.transcribeAudio(
                    actor.tenantId(), safeName, media.canonicalMimeType(), bytes, properties.getDefaultModel());
        }

        Instant now = Instant.now();
        StoredAssetMetaVO meta = new StoredAssetMetaVO(
                attachmentId,
                "ATTACHMENT",
                chatId.trim(),
                safeName,
                media.canonicalMimeType(),
                media.kind(),
                bytes.length,
                sha256,
                objectKey,
                transcriptText,
                extractedText,
                now);
        saveAssetMetadata(actor, meta);
        return toAttachmentView(meta, bytes);
    }

    public ArtifactViewVO storeSandboxArtifact(
            TrustedAgentActor actor,
            String chatId,
            String fileName,
            String mimeType,
            byte[] bytes) {
        Objects.requireNonNull(actor, "actor");
        String safeName = sanitizeFileName(fileName);
        String cleanMime = normalizeMime(mimeType, "application/octet-stream");
        String artifactId = "art-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        String objectKey = "agent-artifacts/" + actor.tenantId() + "/" + sanitizePathSegment(chatId)
                + "/" + artifactId + "-" + safeName;
        String sha256 = sha256Hex(bytes);
        putRawObject(objectKey, cleanMime, bytes);

        String previewText = null;
        if ((cleanMime.startsWith("text/") || cleanMime.contains("json") || cleanMime.contains("csv"))
                && bytes.length <= 32_768) {
            previewText = new String(bytes, StandardCharsets.UTF_8);
        }
        Instant now = Instant.now();
        StoredAssetMetaVO meta = new StoredAssetMetaVO(
                artifactId,
                "ARTIFACT",
                chatId.trim(),
                safeName,
                cleanMime,
                cleanMime.startsWith("image/") ? "IMAGE" : "DOCUMENT",
                bytes.length,
                sha256,
                objectKey,
                null,
                previewText,
                now);
        saveAssetMetadata(actor, meta);
        return toArtifactView(meta, bytes);
    }

    public List<LoadedAttachmentVO> loadAttachmentsForTurn(
            TrustedAgentActor actor,
            String chatId,
            List<String> attachmentIds) {
        if (attachmentIds == null || attachmentIds.isEmpty()) {
            return List.of();
        }
        List<LoadedAttachmentVO> loaded = new ArrayList<>();
        for (String rawId : attachmentIds) {
            if (rawId == null || rawId.isBlank()) {
                continue;
            }
            StoredAssetMetaVO meta = findAssetMetadata(actor, rawId.trim())
                    .filter(m -> "ATTACHMENT".equals(m.assetType()) && chatId.trim().equals(m.chatId()))
                    .orElseThrow(() -> new AgentLedgerException(
                            AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                            "Attachment not found in chat session: " + rawId));
            byte[] content = getRawObject(meta.objectKey());
            loaded.add(new LoadedAttachmentVO(meta, content, toAttachmentView(meta, content)));
        }
        return List.copyOf(loaded);
    }

    public DownloadedAssetVO downloadAsset(
            TrustedAgentActor actor,
            String chatId,
            String assetId,
            String expectedAssetType) {
        StoredAssetMetaVO meta = findAssetMetadata(actor, assetId)
                .filter(m -> expectedAssetType.equals(m.assetType()) && chatId.trim().equals(m.chatId()))
                .orElseThrow(() -> new AgentLedgerException(
                        AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                        expectedAssetType + " not found: " + assetId));
        byte[] bytes = getRawObject(meta.objectKey());
        return new DownloadedAssetVO(meta, bytes);
    }

    public void deleteAttachment(TrustedAgentActor actor, String chatId, String attachmentId) {
        StoredAssetMetaVO meta = findAssetMetadata(actor, attachmentId)
                .filter(m -> "ATTACHMENT".equals(m.assetType()) && chatId.trim().equals(m.chatId()))
                .orElseThrow(() -> new AgentLedgerException(
                        AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                        "Attachment not found: " + attachmentId));
        deleteRawObject(meta.objectKey());
        removeAssetMetadata(actor, meta.assetId());
    }

    public AttachmentViewVO hydrateAttachmentPreview(TrustedAgentActor actor, AttachmentViewVO stored) {
        if (stored == null || stored.previewUrl() != null) {
            return stored;
        }
        if ("IMAGE".equals(stored.kind())
                && stored.mimeType() != null && stored.mimeType().startsWith("image/")
                && stored.sizeBytes() > 0 && stored.sizeBytes() <= INLINE_PREVIEW_IMAGE_MAX_BYTES) {
            try {
                Optional<StoredAssetMetaVO> metaOpt = findAssetMetadata(actor, stored.attachmentId());
                if (metaOpt.isPresent()) {
                    byte[] bytes = getRawObject(metaOpt.get().objectKey());
                    String dataUri = "data:" + stored.mimeType() + ";base64," + Base64.getEncoder().encodeToString(bytes);
                    return new AttachmentViewVO(
                            stored.attachmentId(),
                            stored.name(),
                            stored.mimeType(),
                            stored.sizeBytes(),
                            stored.kind(),
                            stored.status(),
                            dataUri,
                            stored.downloadUrl(),
                            stored.transcriptText(),
                            stored.extractedPreview());
                }
            } catch (Exception ex) {
                log.debug("Unable to hydrate inline preview for attachmentId={}: {}", stored.attachmentId(), ex.getMessage());
            }
        }
        return stored;
    }

    public ArtifactViewVO hydrateArtifactPreview(TrustedAgentActor actor, ArtifactViewVO stored) {
        if (stored == null || stored.previewUrl() != null) {
            return stored;
        }
        if (stored.mimeType() != null && stored.mimeType().startsWith("image/")
                && stored.sizeBytes() > 0 && stored.sizeBytes() <= INLINE_PREVIEW_IMAGE_MAX_BYTES) {
            try {
                Optional<StoredAssetMetaVO> metaOpt = findAssetMetadata(actor, stored.artifactId());
                if (metaOpt.isPresent()) {
                    byte[] bytes = getRawObject(metaOpt.get().objectKey());
                    String dataUri = "data:" + stored.mimeType() + ";base64," + Base64.getEncoder().encodeToString(bytes);
                    return new ArtifactViewVO(
                            stored.artifactId(),
                            stored.fileName(),
                            stored.mimeType(),
                            stored.sizeBytes(),
                            stored.downloadUrl(),
                            dataUri,
                            stored.previewText(),
                            stored.createdAt());
                }
            } catch (Exception ex) {
                log.debug("Unable to hydrate inline preview for artifactId={}: {}", stored.artifactId(), ex.getMessage());
            }
        }
        return stored;
    }

    static ValidatedMediaVO validateWhitelistAndMagicBytes(
            String fileName,
            @Nullable String declaredMime,
            byte[] bytes) {
        String ext = extractExtension(fileName);
        String cleanDeclared = normalizeMime(declaredMime, "");

        // 1. Images: PNG, JPG, WEBP, GIF
        if ("png".equals(ext) || "image/png".equals(cleanDeclared)) {
            requireMagic(bytes, "PNG", bytes.length >= 8
                    && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G');
            return new ValidatedMediaVO("IMAGE", "image/png", "png");
        }
        if ("jpg".equals(ext) || "jpeg".equals(ext) || "image/jpeg".equals(cleanDeclared)) {
            requireMagic(bytes, "JPEG", bytes.length >= 3
                    && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF);
            return new ValidatedMediaVO("IMAGE", "image/jpeg", "jpg");
        }
        if ("webp".equals(ext) || "image/webp".equals(cleanDeclared)) {
            requireMagic(bytes, "WEBP", bytes.length >= 12
                    && asciiMatch(bytes, 0, "RIFF") && asciiMatch(bytes, 8, "WEBP"));
            return new ValidatedMediaVO("IMAGE", "image/webp", "webp");
        }
        if ("gif".equals(ext) || "image/gif".equals(cleanDeclared)) {
            requireMagic(bytes, "GIF", bytes.length >= 6
                    && (asciiMatch(bytes, 0, "GIF87a") || asciiMatch(bytes, 0, "GIF89a")));
            return new ValidatedMediaVO("IMAGE", "image/gif", "gif");
        }

        // 2. Documents: PDF, DOCX, PPTX, XLSX, CSV, MD, TXT
        if ("pdf".equals(ext) || "application/pdf".equals(cleanDeclared)) {
            requireMagic(bytes, "PDF", bytes.length >= 5 && asciiMatch(bytes, 0, "%PDF-"));
            return new ValidatedMediaVO("DOCUMENT", "application/pdf", "pdf");
        }
        if (OOXML_EXTS.contains(ext)) {
            requireMagic(bytes, ext.toUpperCase(Locale.ROOT), bytes.length >= 4
                    && bytes[0] == 'P' && bytes[1] == 'K' && bytes[2] == 0x03 && bytes[3] == 0x04);
            String ooxmlMime = switch (ext) {
                case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
                case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
                default -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            };
            return new ValidatedMediaVO("DOCUMENT", ooxmlMime, ext);
        }
        if (TEXT_EXTS.contains(ext)) {
            requireUtf8Text(bytes, ext);
            String textMime = switch (ext) {
                case "csv" -> "text/csv";
                case "md" -> "text/markdown";
                default -> "text/plain";
            };
            return new ValidatedMediaVO("DOCUMENT", textMime, ext);
        }

        // 3. Audio: WEBM, MP3, WAV, M4A
        if ("webm".equals(ext) || "audio/webm".equals(cleanDeclared) || "video/webm".equals(cleanDeclared)) {
            requireMagic(bytes, "WEBM", bytes.length >= 4
                    && (bytes[0] & 0xFF) == 0x1A && (bytes[1] & 0xFF) == 0x45
                    && (bytes[2] & 0xFF) == 0xDF && (bytes[3] & 0xFF) == 0xA3);
            return new ValidatedMediaVO("AUDIO", "audio/webm", "webm");
        }
        if ("mp3".equals(ext) || "audio/mpeg".equals(cleanDeclared) || "audio/mp3".equals(cleanDeclared)) {
            boolean id3 = bytes.length >= 3 && asciiMatch(bytes, 0, "ID3");
            boolean frameSync = bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && ((bytes[1] & 0xE0) == 0xE0);
            requireMagic(bytes, "MP3", id3 || frameSync);
            return new ValidatedMediaVO("AUDIO", "audio/mp3", "mp3");
        }
        if ("wav".equals(ext) || "audio/wav".equals(cleanDeclared) || "audio/x-wav".equals(cleanDeclared)) {
            requireMagic(bytes, "WAV", bytes.length >= 12
                    && asciiMatch(bytes, 0, "RIFF") && asciiMatch(bytes, 8, "WAVE"));
            return new ValidatedMediaVO("AUDIO", "audio/wav", "wav");
        }
        if ("m4a".equals(ext) || "audio/mp4".equals(cleanDeclared) || "audio/x-m4a".equals(cleanDeclared)
                || "audio/m4a".equals(cleanDeclared)) {
            requireMagic(bytes, "M4A", bytes.length >= 8 && asciiMatch(bytes, 4, "ftyp"));
            return new ValidatedMediaVO("AUDIO", "audio/m4a", "m4a");
        }

        throw new IllegalArgumentException(
                "Unsupported file format '" + fileName + "' (" + cleanDeclared + "). Allowed: "
                        + "PNG, JPG, WEBP, GIF, PDF, DOCX, PPTX, XLSX, CSV, MD, TXT, WEBM, MP3, WAV, M4A");
    }

    private static void requireMagic(byte[] bytes, String label, boolean matched) {
        if (!matched) {
            throw new IllegalArgumentException("File content magic bytes do not match declared " + label + " format");
        }
    }

    private static void requireUtf8Text(byte[] bytes, String ext) {
        for (int i = 0; i < Math.min(bytes.length, 4096); i++) {
            if (bytes[i] == 0x00) {
                throw new IllegalArgumentException("Binary NUL byte rejected in text format: " + ext);
            }
        }
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, 0, Math.min(bytes.length, 65_536)));
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("Text attachment must be valid UTF-8: " + ext);
        }
    }

    private static boolean asciiMatch(byte[] bytes, int offset, String ascii) {
        if (bytes.length < offset + ascii.length()) {
            return false;
        }
        for (int i = 0; i < ascii.length(); i++) {
            if ((bytes[offset + i] & 0xFF) != ascii.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    public TianjiWorkspaceService workspaces() {
        return workspaces;
    }

    TianjiWorkspaceService.SnapshotRefVO storeWorkspaceSnapshot(TrustedAgentActor actor, String chatId, byte[] bytes) {
        requireWorkspaceStorage();
        var reference = new TianjiWorkspaceService.SnapshotRefVO(
                UUID.randomUUID().toString().replace("-", ""), sha256Hex(bytes), bytes.length);
        putRawObject(workspaceKey(actor, chatId, reference), "application/json", bytes);
        return reference;
    }

    byte[] loadWorkspaceSnapshot(TrustedAgentActor actor, String chatId,
                                 TianjiWorkspaceService.SnapshotRefVO reference) {
        requireWorkspaceStorage();
        String key = workspaceKey(actor, chatId, reference);
        byte[] data;
        if (s3Client == null) {
            data = getRawObject(key);
        } else {
            // Do not allocate unbounded response buffers for untrusted or corrupted objects.
            try (var stream = s3Client.getObject(GetObjectRequest.builder().bucket(s3Bucket).key(key).build())) {
                Long length = stream.response().contentLength();
                if (length == null || length != reference.sizeBytes()) {
                    throw new IllegalStateException("Workspace snapshot length mismatch");
                }
                data = stream.readNBytes(reference.sizeBytes() + 1);
            } catch (IOException failure) {
                throw new IllegalStateException("Workspace snapshot read failed", failure);
            }
        }
        if (data.length != reference.sizeBytes() || !sha256Hex(data).equals(reference.sha256())) {
            throw new IllegalStateException("Workspace snapshot integrity check failed");
        }
        return data;
    }

    void deleteWorkspaceSnapshot(TrustedAgentActor actor, String chatId,
                                 TianjiWorkspaceService.SnapshotRefVO reference) {
        requireWorkspaceStorage();
        String key = workspaceKey(actor, chatId, reference);
        if (s3Client == null) {
            inlineBlobs.remove(key);
        } else {
            // The workspace tombstone retains the reference if deletion fails.
            s3Client.deleteObject(DeleteObjectRequest.builder().bucket(s3Bucket).key(key).build());
        }
    }

    public String storeToolResultOffload(
            TrustedAgentActor actor,
            String chatId,
            String toolName,
            byte[] utf8Bytes) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(utf8Bytes, "utf8Bytes");
        String safeChatId = (chatId == null || chatId.isBlank()) ? "chat-ephemeral" : chatId.trim();
        String safeTool = sanitizeFileName(toolName == null ? "tool" : toolName);
        String offloadId = "offload-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        String objectKey = "agent-tool-offloads/" + actor.tenantId() + "/" + actor.identityFingerprint()
                + "/" + sanitizePathSegment(safeChatId) + "/" + offloadId + "-" + safeTool + ".txt";
        putRawObject(objectKey, "text/plain", utf8Bytes);
        StoredAssetMetaVO meta = new StoredAssetMetaVO(
                offloadId,
                "TOOL_OFFLOAD",
                safeChatId,
                safeTool + ".txt",
                "text/plain",
                "DOCUMENT",
                utf8Bytes.length,
                sha256Hex(utf8Bytes),
                objectKey,
                null,
                null,
                Instant.now());
        saveAssetMetadata(actor, meta);
        return offloadId;
    }

    public String readToolResultOffload(TrustedAgentActor actor, String chatId, String offloadId) {
        Objects.requireNonNull(actor, "actor");
        String safeChatId = (chatId == null || chatId.isBlank()) ? "chat-ephemeral" : chatId.trim();
        StoredAssetMetaVO meta = findAssetMetadata(actor, offloadId)
                .filter(m -> "TOOL_OFFLOAD".equals(m.assetType()) && safeChatId.equals(m.chatId()))
                .orElseThrow(() -> new AgentLedgerException(
                        AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND,
                        "Offloaded tool output not found: " + offloadId));
        byte[] bytes = getRawObject(meta.objectKey());
        return new String(bytes, StandardCharsets.UTF_8);
    }

    public void putEncryptedContextObject(String objectKey, byte[] ciphertext) {
        Objects.requireNonNull(objectKey, "objectKey");
        Objects.requireNonNull(ciphertext, "ciphertext");
        putRawObject(objectKey, "application/octet-stream", ciphertext);
    }

    public byte[] getEncryptedContextObject(String objectKey) {
        Objects.requireNonNull(objectKey, "objectKey");
        return getRawObject(objectKey);
    }

    public void deleteEncryptedContextObject(String objectKey) {
        if (objectKey != null && !objectKey.isBlank()) {
            deleteRawObject(objectKey);
        }
    }

    private void requireWorkspaceStorage() {
        if ("S3".equalsIgnoreCase(properties.getStorageMode()) && s3Client == null) {
            throw new IllegalStateException("Workspace object storage is unavailable");
        }
    }

    private static String workspaceKey(TrustedAgentActor actor, String chatId,
                                       TianjiWorkspaceService.SnapshotRefVO reference) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(reference, "snapshot reference");
        if (chatId == null || !chatId.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new IllegalArgumentException("Invalid workspace chat identifier");
        }
        return "agent-workspaces/" + actor.tenantId() + "/" + actor.identityFingerprint() + "/"
                + sha256Hex(chatId.getBytes(StandardCharsets.UTF_8)) + "/" + reference.snapshotId() + ".json";
    }

    private void putRawObject(String objectKey, String mimeType, byte[] bytes) {
        if (s3Client == null) {
            inlineBlobs.put(objectKey, bytes.clone());
            return;
        }
        s3Client.putObject(
                PutObjectRequest.builder()
                        .bucket(s3Bucket)
                        .key(objectKey)
                        .contentType(mimeType)
                        .contentLength((long) bytes.length)
                        .build(),
                RequestBody.fromBytes(bytes));
    }

    private byte[] getRawObject(String objectKey) {
        if (s3Client == null) {
            byte[] data = inlineBlobs.get(objectKey);
            if (data == null) {
                throw new AgentLedgerException(
                        AgentErrorCodeEnum.TIANJI_RESOURCE_NOT_FOUND, "Stored object missing: " + objectKey);
            }
            return data.clone();
        }
        ResponseBytes<GetObjectResponse> res = s3Client.getObjectAsBytes(
                GetObjectRequest.builder().bucket(s3Bucket).key(objectKey).build());
        return res.asByteArray();
    }

    private void deleteRawObject(String objectKey) {
        if (s3Client == null) {
            inlineBlobs.remove(objectKey);
            return;
        }
        try {
            s3Client.deleteObject(DeleteObjectRequest.builder().bucket(s3Bucket).key(objectKey).build());
        } catch (Exception ex) {
            log.warn("Failed to delete S3 object {}: {}", objectKey, ex.getMessage());
        }
    }

    private void saveAssetMetadata(TrustedAgentActor actor, StoredAssetMetaVO meta) {
        if (jdbc == null) {
            inlineMetadata.put(metaKey(actor, meta.assetId()), meta);
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(meta);
            jdbc.update("""
                            INSERT INTO tianji_agent.agent_session
                                (tenant_id, subject_type, subject_issuer, subject_id, app_name, session_id,
                                 session_state, state_codec_version, revision, last_event_sequence,
                                 org_id, dept_id, create_user_id, created_at, updated_at)
                            VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), 1, 1, 0, ?, ?, ?, ?, ?)
                            """,
                    actor.tenantId(),
                    actor.subjectType().name(),
                    actor.issuerFingerprint(),
                    actor.subjectId(),
                    ASSET_APP_NAME,
                    meta.assetId(),
                    json,
                    TianquanDataScopeContext.currentOrgId(),
                    TianquanDataScopeContext.currentDeptId(),
                    TianquanDataScopeSqlHelper.currentCreateUserId(actor.subjectId()),
                    Timestamp.from(meta.createdAt()),
                    Timestamp.from(meta.createdAt()));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to persist asset metadata " + meta.assetId(), ex);
        }
    }

    private Optional<StoredAssetMetaVO> findAssetMetadata(TrustedAgentActor actor, String assetId) {
        if (assetId == null || assetId.isBlank()) {
            return Optional.empty();
        }
        if (jdbc == null) {
            return Optional.ofNullable(inlineMetadata.get(metaKey(actor, assetId.trim())));
        }
        List<StoredAssetMetaVO> rows = jdbc.query("""
                        SELECT session_state::text AS session_state
                        FROM tianji_agent.agent_session
                        WHERE tenant_id = ? AND subject_type = ? AND subject_issuer = ? AND subject_id = ?
                          AND app_name = ? AND session_id = ?
                        """,
                (rs, idx) -> {
                    try {
                        return objectMapper.readValue(rs.getString("session_state"), StoredAssetMetaVO.class);
                    } catch (Exception ex) {
                        throw new IllegalStateException(ex);
                    }
                },
                actor.tenantId(),
                actor.subjectType().name(),
                actor.issuerFingerprint(),
                actor.subjectId(),
                ASSET_APP_NAME,
                assetId.trim());
        return rows.stream().findFirst();
    }

    private void removeAssetMetadata(TrustedAgentActor actor, String assetId) {
        if (jdbc == null) {
            inlineMetadata.remove(metaKey(actor, assetId));
            return;
        }
        jdbc.update("""
                        DELETE FROM tianji_agent.agent_session
                        WHERE tenant_id = ? AND subject_type = ? AND subject_issuer = ? AND subject_id = ?
                          AND app_name = ? AND session_id = ?
                        """,
                actor.tenantId(),
                actor.subjectType().name(),
                actor.issuerFingerprint(),
                actor.subjectId(),
                ASSET_APP_NAME,
                assetId);
    }

    private static AttachmentViewVO toAttachmentView(StoredAssetMetaVO meta, @Nullable byte[] rawBytes) {
        String downloadPath = "/api/tianji/v1/agent-runs/chats/" + meta.chatId()
                + "/attachments/" + meta.assetId() + "/content";
        String previewUrl = null;
        if ("IMAGE".equals(meta.kind()) && rawBytes != null && rawBytes.length <= INLINE_PREVIEW_IMAGE_MAX_BYTES) {
            previewUrl = "data:" + meta.mimeType() + ";base64," + Base64.getEncoder().encodeToString(rawBytes);
        }
        String previewText = meta.extractedText() != null && !meta.extractedText().isBlank()
                ? (meta.extractedText().length() <= 240 ? meta.extractedText() : meta.extractedText().substring(0, 240) + "...")
                : null;
        return new AttachmentViewVO(
                meta.assetId(),
                meta.fileName(),
                meta.mimeType(),
                meta.sizeBytes(),
                meta.kind(),
                "ready",
                previewUrl,
                downloadPath,
                meta.transcriptText(),
                previewText);
    }

    private static ArtifactViewVO toArtifactView(StoredAssetMetaVO meta, @Nullable byte[] rawBytes) {
        String downloadPath = "/api/tianji/v1/agent-runs/chats/" + meta.chatId()
                + "/artifacts/" + meta.assetId() + "/content";
        String previewUrl = null;
        if (meta.mimeType().startsWith("image/") && rawBytes != null && rawBytes.length <= INLINE_PREVIEW_IMAGE_MAX_BYTES) {
            previewUrl = "data:" + meta.mimeType() + ";base64," + Base64.getEncoder().encodeToString(rawBytes);
        }
        return new ArtifactViewVO(
                meta.assetId(),
                meta.fileName(),
                meta.mimeType(),
                meta.sizeBytes(),
                downloadPath,
                previewUrl,
                meta.extractedText(),
                meta.createdAt().toString());
    }

    private static String metaKey(TrustedAgentActor actor, String assetId) {
        return actor.tenantId() + "|" + actor.subjectType().name() + "|"
                + actor.issuerFingerprint() + "|" + actor.subjectId() + "|" + assetId;
    }

    private static String sanitizeFileName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "attachment.bin";
        }
        String base = raw.trim().replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        String cleaned = base.replaceAll("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]", "_");
        if (cleaned.isBlank() || ".".equals(cleaned) || "..".equals(cleaned)) {
            return "attachment.bin";
        }
        return cleaned.length() <= 96 ? cleaned : cleaned.substring(cleaned.length() - 96);
    }

    private static String sanitizePathSegment(String raw) {
        return raw == null ? "chat" : raw.trim().replaceAll("[^A-Za-z0-9_-]", "");
    }

    private static String extractExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String normalizeMime(@Nullable String rawMime, String fallback) {
        if (rawMime == null || rawMime.isBlank()) {
            return fallback;
        }
        String trimmed = rawMime.trim().toLowerCase(Locale.ROOT);
        int semi = trimmed.indexOf(';');
        return semi > 0 ? trimmed.substring(0, semi).trim() : trimmed;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    record ValidatedMediaVO(String kind, String canonicalMimeType, String extension) {
    }

    public record StoredAssetMetaVO(
            String assetId,
            String assetType,
            String chatId,
            String fileName,
            String mimeType,
            String kind,
            long sizeBytes,
            String sha256,
            String objectKey,
            @Nullable String transcriptText,
            @Nullable String extractedText,
            Instant createdAt) {
    }

    public record AttachmentViewVO(
            String attachmentId,
            String name,
            String mimeType,
            long sizeBytes,
            String kind,
            String status,
            @Nullable String previewUrl,
            @Nullable String downloadUrl,
            @Nullable String transcriptText,
            @Nullable String extractedPreview) {
    }

    public record ArtifactViewVO(
            String artifactId,
            String fileName,
            String mimeType,
            long sizeBytes,
            @Nullable String downloadUrl,
            @Nullable String previewUrl,
            @Nullable String previewText,
            String createdAt) {
    }

    public record LoadedAttachmentVO(
            StoredAssetMetaVO meta,
            byte[] bytes,
            AttachmentViewVO view) {
    }

    public record DownloadedAssetVO(
            StoredAssetMetaVO meta,
            byte[] bytes) {
    }
}
