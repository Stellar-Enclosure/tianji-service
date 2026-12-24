package top.egon.cola.platform.tianji.agent.application.port;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Size;
import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.application.live.TianjiAgentToolTraceVO;
import top.egon.cola.platform.tianji.agent.common.live.TianjiRagExecutionVO;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public interface TianjiLiveSharedTypes {
    public record ZoneMetricsVO(
            String zone,
            String label,
            int tokens,
            int itemCount,
            int limitTokens,
            boolean trimmable) {
    }

    public record ContextSourceItemVO(
            String kind,
            String id,
            String version,
            String sha256,
            int tokens,
            boolean included,
            @Nullable String trimReason,
            @Nullable Double score) {
    }

    public record ContextTrimStepVO(
            String zone,
            String kind,
            String targetId,
            String reason,
            int savedTokens) {
    }

    public record PreviousTurnDiffVO(
            String previousRunId,
            String previousTurnId,
            int deltaEstimatedInputTokens,
            @Nullable Integer deltaActualInputTokens,
            long previousSummaryRevision,
            long currentSummaryRevision,
            Map<String, Integer> zoneTokenDeltas,
            List<String> addedSources,
            List<String> removedSources) {
    }

    public record TurnContextManifestViewVO(
            String runId,
            String chatId,
            String turnId,
            String agentKey,
            long agentVersion,
            String agentContentSha256,
            String modelAlias,
            int windowTokens,
            int outputReserve,
            int estimatedInputTokens,
            @Nullable Integer actualInputTokens,
            @Nullable Integer cachedTokens,
            @Nullable Integer outputTokens,
            Map<String, ZoneMetricsVO> zones,
            List<ContextSourceItemVO> sources,
            List<ContextTrimStepVO> trims,
            Map<String, Object> compaction,
            Map<String, Object> memory,
            boolean contentAvailable,
            @Nullable String contentSha256,
            @Nullable Instant contentExpiresAt,
            Instant createdAt,
            @Nullable PreviousTurnDiffVO previousTurnDiff) {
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

    public record InspectedToolSummaryVO(
            String name,
            String description,
            boolean readOnly) {
    }

    public record InstallProposalVO(
            String proposalId,
            String assetKind,
            String resourceKey,
            String displayName,
            @Nullable String description,
            String sourceUrl,
            @Nullable String pinnedCommitSha,
            String riskLevel,
            boolean requiresSandbox,
            List<String> egressDomains,
            List<InspectedToolSummaryVO> tools,
            int filesCount,
            String visibilityScope,
            String status,
            @Nullable String installedResourceId,
            @Nullable String errorMessage) {
    }

    public record MemoryAccessLogVO(
            long logId,
            long tenantId,
            String ownerType,
            String ownerId,
            String scopeId,
            @Nullable String memoryId,
            @Nullable Long memoryRevision,
            String agentKey,
            @Nullable String chatId,
            @Nullable String runId,
            String action,
            @Nullable String reasonCode,
            @Nullable Double score,
            @Nullable Double confidence,
            Map<String, Object> details,
            Instant createdAt) {
    }

    public record ProfilePreferenceVO(boolean profileEnabled, Instant updatedAt) {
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

    public record AgentContextSummaryRowVO(
            String agentKey,
            long turnCount,
            int distinctUsers,
            int avgInputTokens,
            int p95InputTokens,
            double cachedTokensRatio,
            long trimTurnCount,
            long compactionTurnCount,
            long recalledMemoryHits,
            long autoWrittenCount,
            long gateDropCount,
            Map<String, Integer> avgZones,
            @Nullable Instant lastTurnAt) {
    }

    public record AgentsObservabilitySummaryVO(
            boolean canInspectContextContent,
            boolean canAuditMemories,
            long totalTurns,
            long totalCompactions,
            long totalMemoryRecalls,
            long totalMemoryWrites,
            long totalGateDrops,
            List<AgentContextSummaryRowVO> agents) {
    }

    public record DesensitizedObservedTurnVO(
            String runId,
            String chatId,
            String agentKey,
            long agentVersion,
            String modelAlias,
            String userPseudonym,
            int estimatedInputTokens,
            @Nullable Integer actualInputTokens,
            @Nullable Integer cachedTokens,
            @Nullable Integer outputTokens,
            int windowTokens,
            int trimCount,
            long summaryRevision,
            int recalledCount,
            int autoWrittenCount,
            boolean contentAvailable,
            Map<String, Integer> zones,
            Instant createdAt) {
    }

    public record AuditedMemoryInspectionResultVO(
            long auditId,
            String runId,
            String userPseudonym,
            List<MemoryCenterItemVO> items) {
    }

    public record ObservabilityAccessAuditVO(
            long auditId,
            long tenantId,
            String viewerSubject,
            String targetOwnerIssuer,
            String targetOwnerType,
            String targetOwnerId,
            String resourceKind,
            @Nullable String targetRunId,
            @Nullable String targetScopeId,
            @Nullable String targetMemoryId,
            String reason,
            Instant createdAt) {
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

    public record DownloadedAssetVO(
            StoredAssetMetaVO meta,
            byte[] bytes) {
    }

    public record YaoguangKnowledgeBaseVO(
            String id,
            String name,
            String description,
            String kbScope,
            String visibility,
            String chatModel,
            String embeddingModel,
            int documentCount) {
    }

    public record YaoguangHitVO(
            String id,
            String sourceType,
            String kbId,
            String kbName,
            String kbScope,
            String chunkId,
            String documentId,
            String title,
            String fileName,
            String headingPath,
            String excerpt,
            double score,
            Double vectorScore,
            Double ftsScore,
            String uri,
            String domain,
            String documentRevisionId,
            String sourceHash,
            Integer citationIndex) {
    
        public YaoguangHitVO(String id, String sourceType, String kbId, String kbName, String kbScope,
                String chunkId, String documentId, String title, String fileName, String headingPath, String excerpt,
                double score, Double vectorScore, Double ftsScore, String uri, String domain) {
            this(id, sourceType, kbId, kbName, kbScope, chunkId, documentId, title, fileName, headingPath, excerpt,
                    score, vectorScore, ftsScore, uri, domain, null, null, null);
        }
    
        public YaoguangHitVO {
            sourceType = (sourceType == null || sourceType.isBlank()) ? "KB" : sourceType.trim();
            if (id == null || id.isBlank()) {
                if (chunkId != null && !chunkId.isBlank()) {
                    id = chunkId;
                } else if (uri != null && !uri.isBlank()) {
                    id = uri;
                } else {
                    id = (documentId == null ? "" : documentId) + ":" + (title == null ? "" : title);
                }
            }
        }
    
        public YaoguangHitVO(
                String kbId,
                String kbName,
                String kbScope,
                String chunkId,
                String documentId,
                String title,
                String fileName,
                String headingPath,
                String excerpt,
                double score,
                Double vectorScore,
                Double ftsScore) {
            this(chunkId, "KB", kbId, kbName, kbScope, chunkId, documentId, title, fileName, headingPath,
                    excerpt, score, vectorScore, ftsScore, null, null);
        }
    
        public YaoguangHitVO(String kbId, String kbName, String kbScope, String chunkId, String documentId,
                String title, String fileName, String headingPath, String excerpt, double score,
                Double vectorScore, Double ftsScore, String revision, String hash) {
            this(chunkId, "KB", kbId, kbName, kbScope, chunkId, documentId, title, fileName, headingPath,
                    excerpt, score, vectorScore, ftsScore, null, null, revision, hash, null);
        }
    
        public YaoguangHitVO withCitationIndex(int index) {
            return new YaoguangHitVO(id, sourceType, kbId, kbName, kbScope, chunkId, documentId, title, fileName,
                    headingPath, excerpt, score, vectorScore, ftsScore, uri, domain, documentRevisionId, sourceHash, index);
        }
    
        public static YaoguangHitVO webSource(String id, String title, String uri, String domain, String excerpt, double score) {
            return new YaoguangHitVO(
                    id,
                    "WEB",
                    "web-grounding",
                    "Google Search Grounding",
                    "WEB_GROUNDING",
                    id,
                    uri,
                    title,
                    domain,
                    domain,
                    excerpt,
                    score,
                    null,
                    null,
                    uri,
                    domain);
        }
    }

    public record ToolCallTraceVO(
            String toolName,
            String argumentsJson,
            int hitCount,
            long latencyMs,
            String status) {
    }

    public record SiAgentSummaryVO(
            long resourceId,
            String resourceKey,
            String displayName,
            String description,
            String envCode,
            long version,
            String contentSha256,
            String modelKey,
            String systemInstruction,
            List<String> promptKeys,
            List<String> skillKeys,
            List<String> mcpServerKeys,
            List<String> subAgentKeys,
            List<String> capabilities,
            boolean ragEnabled,
            Map<String, Object> inputSchema,
            Map<String, Object> outputSchema,
            List<String> tags) {
    
        public SiAgentSummaryVO(
                long resourceId,
                String resourceKey,
                String displayName,
                String description,
                String envCode,
                long version,
                String contentSha256,
                String modelKey,
                String systemInstruction,
                List<String> promptKeys,
                List<String> skillKeys,
                List<String> mcpServerKeys,
                List<String> capabilities,
                boolean ragEnabled,
                Map<String, Object> inputSchema,
                Map<String, Object> outputSchema,
                List<String> tags) {
            this(resourceId, resourceKey, displayName, description, envCode, version, contentSha256,
                    modelKey, systemInstruction, promptKeys, skillKeys, mcpServerKeys, List.of(),
                    capabilities, ragEnabled, inputSchema, outputSchema, tags);
        }
    }

    public record ExecuteSiAgentCommand(
            String agentKey,
            Long version,
            String prompt,
            Map<String, Object> input,
            List<String> kbIds,
            Boolean enableRag,
            Integer topK,
            String businessKey,
            String correlationId,
            String orchestrationMode,
            String searchMode) {
        public ExecuteSiAgentCommand(String agentKey, Long version, String prompt, Map<String, Object> input,
                List<String> kbIds, Boolean enableRag, Integer topK, String businessKey, String correlationId) {
            this(agentKey, version, prompt, input, kbIds, enableRag, topK, businessKey, correlationId, null, null);
        }
    }

    public record TokenUsageVO(long inputTokens, long outputTokens, long totalTokens) {
    }

    public record SiAgentExecutionResultVO(
            String runId,
            String status,
            String agentKey,
            String agentDisplayName,
            long agentVersion,
            String contentSha256,
            String modelName,
            String engine,
            String answer,
            List<ToolCallTraceVO> toolCalls,
            List<YaoguangHitVO> citations,
            TokenUsageVO usage,
            long durationMs,
            TianjiRagExecutionVO ragExecution) {
    }

    public record WorkspaceFileVO(String path, int sizeBytes) { }

    public record WorkspacePreviewVO(String path, @Nullable String text, boolean truncated, boolean binary) {
        @Override public String toString() { return "WorkspacePreviewVO[redacted]"; }
    }

    public record WorkspaceInventoryVO(long revision, @Nullable String expiresAt, List<String> checkpoints,
                                       List<WorkspaceFileVO> files, @Nullable WorkspacePreviewVO preview) {
        public WorkspaceInventoryVO {
            checkpoints = List.copyOf(checkpoints);
            files = List.copyOf(files);
        }
    }

    public record ChatMessageVO(
            String messageId,
            String role,
            String content,
            @Nullable String clientMessageId,
            @Nullable String runId,
            @Nullable String agentKey,
            @Nullable String agentDisplayName,
            @Nullable Long agentVersion,
            @Nullable String modelName,
            @Nullable String activeSkillKey,
            List<AttachmentViewVO> attachments,
            List<TianjiAgentToolTraceVO> toolCalls,
            List<YaoguangHitVO> citations,
            @Nullable String searchEntryPointHtml,
            List<InstallProposalVO> installProposals,
            List<ArtifactViewVO> artifacts,
            @Nullable TokenUsageVO usage,
            String status,
            Instant createdAt,
            TianjiRagExecutionVO ragExecution) {
    
        public ChatMessageVO {
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
            toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
            citations = citations == null ? List.of() : List.copyOf(citations);
            installProposals = installProposals == null ? List.of() : List.copyOf(installProposals);
            artifacts = artifacts == null ? List.of() : List.copyOf(artifacts);
        }
    
        public ChatMessageVO(String messageId, String role, String content, String clientMessageId, String runId,
                String agentKey, String displayName, Long agentVersion, String modelName, String activeSkillKey,
                List<AttachmentViewVO> attachments, List<TianjiAgentToolTraceVO> tools, List<YaoguangHitVO> citations,
                String searchEntryPointHtml, List<InstallProposalVO> proposals, List<ArtifactViewVO> artifacts,
                TokenUsageVO usage, String status, Instant createdAt) {
            this(messageId, role, content, clientMessageId, runId, agentKey, displayName, agentVersion, modelName,
                    activeSkillKey, attachments, tools, citations, searchEntryPointHtml, proposals, artifacts,
                    usage, status, createdAt, null);
        }
    
        public ChatMessageVO(
                String messageId,
                String role,
                String content,
                @Nullable String clientMessageId,
                @Nullable String runId,
                @Nullable String agentKey,
                @Nullable String agentDisplayName,
                @Nullable Long agentVersion,
                @Nullable String modelName,
                List<TianjiAgentToolTraceVO> toolCalls,
                List<YaoguangHitVO> citations,
                @Nullable TokenUsageVO usage,
                String status,
                Instant createdAt) {
            this(messageId, role, content, clientMessageId, runId, agentKey, agentDisplayName, agentVersion,
                    modelName, null, List.of(), toolCalls, citations, null, List.of(), List.of(), usage, status, createdAt);
        }
    }

    public record RollingSummaryStateVO(
            String summary,
            long summaryRevision,
            @Nullable String summarizedThroughTurnId,
            @Nullable String summaryModel,
            @Nullable String summaryPromptRef,
            @Nullable Instant updatedAt) {
    }

    public record ChatSessionSummaryVO(
            String chatId,
            String title,
            String agentKey,
            List<String> kbIds,
            int messageCount,
            String lastMessagePreview,
            long revision,
            Instant createdAt,
            Instant updatedAt) {
    }

    public record ActiveChatRunVO(
            String runId,
            String clientMessageId,
            String agentKey,
            @Nullable String agentDisplayName,
            @Nullable String userMessageId,
            String userMessageContent,
            @Nullable String activeSkillKey,
            String status,
            Instant startedAt) {
    }

    public record ChatSessionDetailVO(
            String chatId,
            String title,
            String agentKey,
            List<String> kbIds,
            List<ChatMessageVO> messages,
            long revision,
            Instant createdAt,
            Instant updatedAt,
            @Nullable RollingSummaryStateVO rollingSummary,
            @Nullable ActiveChatRunVO activeRun) {
    
        public ChatSessionDetailVO(
                String chatId,
                String title,
                String agentKey,
                List<String> kbIds,
                List<ChatMessageVO> messages,
                long revision,
                Instant createdAt,
                Instant updatedAt,
                @Nullable RollingSummaryStateVO rollingSummary) {
            this(chatId, title, agentKey, kbIds, messages, revision, createdAt, updatedAt, rollingSummary, null);
        }
    
        public ChatSessionDetailVO(
                String chatId,
                String title,
                String agentKey,
                List<String> kbIds,
                List<ChatMessageVO> messages,
                long revision,
                Instant createdAt,
                Instant updatedAt) {
            this(chatId, title, agentKey, kbIds, messages, revision, createdAt, updatedAt, null, null);
        }
    
        public ChatSessionDetailVO withActiveRun(@Nullable ActiveChatRunVO nextActiveRun) {
            return new ChatSessionDetailVO(
                    chatId, title, agentKey, kbIds, messages, revision, createdAt, updatedAt, rollingSummary, nextActiveRun);
        }
    }

    public record CreateChatCommand(
            @Nullable @Size(max = 80) String title,
            @Nullable @Size(max = 128) String agentKey,
            @Nullable List<String> kbIds) {
    }

    public record SendChatMessageCommand(
            @Nullable @Size(max = 128) String clientMessageId,
            @Nullable @Size(max = 16_000) String message,
            @Nullable @Size(max = 128) String agentKey,
            @Nullable List<String> kbIds,
            @Nullable Boolean enableRag,
            @Nullable @Size(max = 10) List<String> attachmentIds,
            @Nullable @Size(max = 128) String activeSkillKey,
            @Nullable @jakarta.validation.constraints.Pattern(regexp = "WORKFLOW|AGENTIC|AUTO") String orchestrationMode,
            @Nullable @jakarta.validation.constraints.Pattern(regexp = "HYBRID|VECTOR|KEYWORD") String searchMode) {
    
        public SendChatMessageCommand(String clientMessageId, String message, String agentKey, List<String> kbIds,
                Boolean enableRag, List<String> attachmentIds, String activeSkillKey) {
            this(clientMessageId, message, agentKey, kbIds, enableRag, attachmentIds, activeSkillKey, null, null);
        }
    
        public SendChatMessageCommand(
                @Nullable String clientMessageId,
                @Nullable String message,
                @Nullable String agentKey,
                @Nullable List<String> kbIds,
                @Nullable Boolean enableRag) {
            this(clientMessageId, message, agentKey, kbIds, enableRag, null, null);
        }
    
        @JsonIgnore
        @AssertTrue(message = "message or attachmentIds must not both be empty")
        public boolean isMessageOrAttachmentPresent() {
            boolean hasText = message != null && !message.isBlank();
            boolean hasAttachments = attachmentIds != null
                    && attachmentIds.stream().anyMatch(id -> id != null && !id.isBlank());
            return hasText || hasAttachments;
        }
    }

    public record UpdateChatCommand(
            @Nullable @Size(max = 80) String title,
            @Nullable List<String> kbIds) {
    }
}
