package top.egon.cola.platform.tianji.agent.server.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiAgentObjectStorageService.AttachmentViewVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiAgentObjectStorageService.DownloadedAssetVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentChatRepository.ChatSessionDetailVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentChatRepository.ChatSessionSummaryVO;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentChatService;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentChatService.CreateChatCommand;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentChatService.SendChatMessageCommand;
import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiSiAgentChatService.UpdateChatCommand;
import top.egon.cola.platform.tianji.agent.server.security.TianjiAgentAccess;
import top.egon.cola.platform.tianji.agent.server.security.TianjiAgentPermissions;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import top.egon.cola.platform.tianji.agent.server.integration.live.TianjiWorkspaceService.WorkspaceInventoryVO;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Interactive multi-turn SI Agent chat session REST & SSE endpoints mounted under
 * {@code /api/tianji/v1/agent-runs/chats} so existing Gateway HTTPRoute rules route
 * Portal {@code /tianji/api/tianji/v1/agent-runs/chats/**} directly to {@code tianji-agent-api}.
 */
@Slf4j
@RestController("tianjiSiAgentChatController")
@RequestMapping(path = "/api/tianji/v1/agent-runs/chats", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(prefix = "stellar.tianji.agent.integrated-runtime", name = "enabled", havingValue = "true")
@Validated
@RequiredArgsConstructor(onConstructor_ = @Autowired)
@Tag(name = "tianji-agent")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-agent",
        entityDomainName = "天机智能体运行时实体域",
        interfaceGroupCode = "tianji-agent")
@TianquanDataScope(menu = "portal.page.agent", fallbackMenus = {"tianji.page.runs", "tianji.page.dashboard"})
public class TianjiSiAgentChatController {

    private final TianjiSiAgentChatService chatService;
    private final TianjiAgentAccess access;

    @Operation(operationId = "tianji.agent.chat.create", summary = "Create an interactive SI Agent chat session")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.CHAT_CREATE_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.chatCreate",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.START_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.START)
    @TianquanDataScope(menu = "portal.page.agent", fallbackMenus = {"tianji.page.runs", "tianji.page.dashboard"}, mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ChatSessionDetailVO> createChat(
            @Valid @RequestBody(required = false) CreateChatCommand command) {
        var actor = access.require(TianjiAgentPermissions.CHAT_CREATE_API).actor();
        ChatSessionDetailVO created = chatService.createChat(actor, command);
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(created);
    }

    @Operation(operationId = "tianji.agent.chat.list", summary = "List owned SI Agent chat sessions")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.CHAT_LIST_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.chatList",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping
    public ResponseEntity<Map<String, Object>> listChats(
            @RequestParam(name = "limit", defaultValue = "50") @Min(1) int limit) {
        var actor = access.require(TianjiAgentPermissions.CHAT_LIST_API).actor();
        List<ChatSessionSummaryVO> items = chatService.listChats(actor, limit);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(Map.of("items", items, "total", items.size()));
    }

    @Operation(operationId = "tianji.agent.chat.get", summary = "Read an owned SI Agent chat session and messages")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.CHAT_GET_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.chatGet",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping("/{chatId}")
    public ResponseEntity<ChatSessionDetailVO> getChat(
            @PathVariable("chatId") @NotBlank @Size(max = 128) String chatId) {
        var actor = access.require(TianjiAgentPermissions.CHAT_GET_API).actor();
        ChatSessionDetailVO detail = chatService.getChat(actor, chatId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(detail);
    }

    @Operation(operationId = "tianji.agent.chat.workspace", summary = "Inspect an owned coding workspace or one text file")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.CHAT_WORKSPACE_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.chatWorkspace",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping("/{chatId}/workspace")
    public ResponseEntity<WorkspaceInventoryVO> workspace(
            @PathVariable("chatId") @NotBlank @Size(max = 128) String chatId,
            @RequestParam(name = "path", required = false) @Size(min = 1, max = 240) String path) {
        var actor = access.require(TianjiAgentPermissions.CHAT_WORKSPACE_API).actor();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(chatService.workspace(actor, chatId, path));
    }

    @Operation(operationId = "tianji.agent.chat.update", summary = "Update owned SI Agent chat session metadata")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.CHAT_UPDATE_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.chatUpdate",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.START_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.START)
    @TianquanDataScope(menu = "portal.page.agent", fallbackMenus = {"tianji.page.runs", "tianji.page.dashboard"}, mode = TianquanDataScope.Mode.WRITE)
    @PatchMapping(path = "/{chatId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ChatSessionDetailVO> updateChat(
            @PathVariable("chatId") @NotBlank @Size(max = 128) String chatId,
            @Valid @RequestBody UpdateChatCommand command) {
        var actor = access.require(TianjiAgentPermissions.CHAT_UPDATE_API).actor();
        ChatSessionDetailVO updated = chatService.updateChat(actor, chatId, command);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(updated);
    }

    @Operation(operationId = "tianji.agent.chat.delete", summary = "Delete an owned SI Agent chat session")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.CHAT_DELETE_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.chatDelete",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.SESSION_DELETE_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.SESSION_DELETE)
    @TianquanDataScope(menu = "portal.page.agent", fallbackMenus = {"tianji.page.runs", "tianji.page.dashboard"}, mode = TianquanDataScope.Mode.WRITE)
    @DeleteMapping("/{chatId}")
    public ResponseEntity<Void> deleteChat(
            @PathVariable("chatId") @NotBlank @Size(max = 128) String chatId) {
        var actor = access.require(TianjiAgentPermissions.CHAT_DELETE_API).actor();
        chatService.deleteChat(actor, chatId);
        return ResponseEntity.noContent()
                .cacheControl(CacheControl.noStore())
                .build();
    }

    @Operation(operationId = "tianji.agent.chat.sendMessage", summary = "Send a message and stream SI Agent SSE events")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.CHAT_SEND_MESSAGE_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.chatSendMessage",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.START_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.START)
    @TianquanDataScope(menu = "portal.page.agent", fallbackMenus = {"tianji.page.runs", "tianji.page.dashboard"}, mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(path = "/{chatId}/messages:stream",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public void streamMessage(
            @PathVariable("chatId") @NotBlank @Size(max = 128) String chatId,
            @Valid @RequestBody SendChatMessageCommand command,
            @RequestHeader(name = "Last-Event-ID", required = false) @Size(max = 64) String lastEventId,
            HttpServletResponse response) throws IOException {
        var actor = access.require(TianjiAgentPermissions.CHAT_SEND_MESSAGE_API).actor();
        chatService.streamMessage(actor, chatId, command, lastEventId, response, response.getOutputStream());
    }

    @Operation(operationId = "tianji.agent.chat.resumeRunStream",
            summary = "Resume or tail an owned SI Agent chat run SSE stream from Last-Event-ID")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.CHAT_RESUME_STREAM_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.chatResumeStream",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping(path = "/{chatId}/runs/{runId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public void resumeRunStream(
            @PathVariable("chatId") @NotBlank @Size(max = 128) String chatId,
            @PathVariable("runId") @NotBlank @Size(max = 128) String runId,
            @RequestHeader(name = "Last-Event-ID", required = false) @Size(max = 64) String lastEventId,
            @RequestParam(name = "afterEventId", required = false) @Size(max = 64) String afterEventId,
            HttpServletResponse response) throws IOException {
        var actor = access.require(TianjiAgentPermissions.CHAT_RESUME_STREAM_API).actor();
        String effectiveCursor = (lastEventId != null && !lastEventId.isBlank()) ? lastEventId : afterEventId;
        chatService.resumeRunStream(actor, chatId, runId, effectiveCursor, response, response.getOutputStream());
    }

    @Operation(operationId = "tianji.agent.chat.cancelRun", summary = "Cancel an active SI Agent chat generation run")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.CHAT_CANCEL_RUN_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.chatCancelRun",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.CANCEL_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.CANCEL)
    @TianquanDataScope(menu = "portal.page.agent", fallbackMenus = {"tianji.page.runs", "tianji.page.dashboard"}, mode = TianquanDataScope.Mode.WRITE)
    @PostMapping("/{chatId}/runs/{runId}:cancel")
    public ResponseEntity<Map<String, Object>> cancelRun(
            @PathVariable("chatId") @NotBlank @Size(max = 128) String chatId,
            @PathVariable("runId") @NotBlank @Size(max = 128) String runId) {
        var actor = access.require(TianjiAgentPermissions.CHAT_CANCEL_RUN_API).actor();
        Map<String, Object> result = chatService.cancelRun(actor, chatId, runId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(result);
    }

    @Operation(operationId = "tianji.agent.chat.uploadAttachment", summary = "Upload a multimodal attachment to an owned chat session")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.CHAT_ATTACHMENT_UPLOAD_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.chatAttachmentUpload",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.START_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.START)
    @TianquanDataScope(menu = "portal.page.agent", fallbackMenus = {"tianji.page.runs", "tianji.page.dashboard"}, mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(path = "/{chatId}/attachments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<AttachmentViewVO> uploadAttachment(
            @PathVariable("chatId") @NotBlank @Size(max = 128) String chatId,
            @RequestPart("file") MultipartFile file) throws IOException {
        var actor = access.require(TianjiAgentPermissions.CHAT_ATTACHMENT_UPLOAD_API).actor();
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("file is required");
        }
        String fileName = file.getOriginalFilename() == null ? "attachment.bin" : file.getOriginalFilename();
        AttachmentViewVO uploaded = chatService.uploadAttachment(
                actor, chatId, fileName, file.getContentType(), file.getBytes());
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(uploaded);
    }

    @Operation(operationId = "tianji.agent.chat.downloadAttachment", summary = "Download an owned chat session attachment")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.CHAT_ATTACHMENT_READ_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.chatAttachmentRead",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping(path = "/{chatId}/attachments/{attachmentId}/content", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> downloadAttachment(
            @PathVariable("chatId") @NotBlank @Size(max = 128) String chatId,
            @PathVariable("attachmentId") @NotBlank @Size(max = 128) String attachmentId) {
        var actor = access.require(TianjiAgentPermissions.CHAT_ATTACHMENT_READ_API).actor();
        DownloadedAssetVO asset = chatService.downloadAttachment(actor, chatId, attachmentId);
        return buildBinaryDownloadResponse(asset);
    }

    @Operation(operationId = "tianji.agent.chat.deleteAttachment", summary = "Delete an owned chat session attachment")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.CHAT_ATTACHMENT_DELETE_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.chatAttachmentDelete",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.START_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.START)
    @TianquanDataScope(menu = "portal.page.agent", fallbackMenus = {"tianji.page.runs", "tianji.page.dashboard"}, mode = TianquanDataScope.Mode.WRITE)
    @DeleteMapping("/{chatId}/attachments/{attachmentId}")
    public ResponseEntity<Void> deleteAttachment(
            @PathVariable("chatId") @NotBlank @Size(max = 128) String chatId,
            @PathVariable("attachmentId") @NotBlank @Size(max = 128) String attachmentId) {
        var actor = access.require(TianjiAgentPermissions.CHAT_ATTACHMENT_DELETE_API).actor();
        chatService.deleteAttachment(actor, chatId, attachmentId);
        return ResponseEntity.noContent()
                .cacheControl(CacheControl.noStore())
                .build();
    }

    @Operation(operationId = "tianji.agent.chat.downloadArtifact", summary = "Download a sandbox-generated artifact from an owned chat session")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiAgentPermissions.CHAT_ARTIFACT_READ_API, type = ResourceType.API,
            labelPage = "tianji.permissions", labelKey = "api.agent.chatArtifactRead",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiAgentPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiAgentPermissions.READ)
    @GetMapping(path = "/{chatId}/artifacts/{artifactId}/content", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> downloadArtifact(
            @PathVariable("chatId") @NotBlank @Size(max = 128) String chatId,
            @PathVariable("artifactId") @NotBlank @Size(max = 128) String artifactId) {
        var actor = access.require(TianjiAgentPermissions.CHAT_ARTIFACT_READ_API).actor();
        DownloadedAssetVO asset = chatService.downloadArtifact(actor, chatId, artifactId);
        return buildBinaryDownloadResponse(asset);
    }

    private static ResponseEntity<byte[]> buildBinaryDownloadResponse(DownloadedAssetVO asset) {
        MediaType contentType;
        try {
            contentType = MediaType.parseMediaType(asset.meta().mimeType());
        } catch (Exception ignored) {
            contentType = MediaType.APPLICATION_OCTET_STREAM;
        }
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(asset.meta().fileName(), StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .contentType(contentType)
                .contentLength(asset.bytes().length)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("X-Content-Type-Options", "nosniff")
                .body(asset.bytes());
    }
}
