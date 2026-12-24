package top.egon.cola.platform.tianji.process.application.port;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AutomationReleaseDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.CreateProcessDraftCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DiscardProcessDraftCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DraftMutationResultDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DraftPublicationVO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DraftSummaryDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.DraftValidationResultDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.ProcessDraftDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.ProcessDraftPageDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.PublishProcessDraftCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.SaveProcessDraftCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.draft.ValidateProcessDraftQuery;
import top.egon.cola.platform.tianji.process.common.constant.ProcessDraftPatterns;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;

import java.time.Instant;

public interface ProcessDraftUseCase {
    String DEFINITION_KEY = ProcessDraftPatterns.DEFINITION_KEY;
    String DRAFT_ID = ProcessDraftPatterns.DRAFT_ID;
    String COMMAND_ID = ProcessDraftPatterns.COMMAND_ID;
    String RELEASE_VERSION = ProcessDraftPatterns.RELEASE_VERSION;

    DraftValidationResultDTO validate(@NotNull ProcessActor owner, @Valid @NotNull ValidateProcessDraftQuery query);
    DraftPublicationVO publish(@NotNull ProcessActor owner, @Valid @NotNull PublishProcessDraftCommand command, @NotNull Instant permissionNotAfter);
    AutomationReleaseDTO getAutomationRelease(@NotNull ProcessActor reader, @NotNull @Pattern(regexp = RELEASE_VERSION) String releaseVersion);
    DraftSummaryDTO create(@NotNull ProcessActor owner, @NotNull @Pattern(regexp = DEFINITION_KEY) String definitionKey, @NotNull @Valid CreateProcessDraftCommand command);
    ProcessDraftDTO get(@NotNull ProcessActor owner, @NotNull @Pattern(regexp = DRAFT_ID) String draftId, @Pattern(regexp = COMMAND_ID) String commandId);
    DraftMutationResultDTO save(@NotNull ProcessActor owner, @NotNull @Pattern(regexp = DRAFT_ID) String draftId, @NotNull @Valid SaveProcessDraftCommand command);
    ProcessDraftPageDTO list(@NotNull ProcessActor owner, @Pattern(regexp = DEFINITION_KEY) String definitionKey,
                             @Pattern(regexp = "EDITING|PUBLISHED|DISCARDED") String state,
                             @Min(1) Integer limit, @Size(min = 1, max = 2048) String cursor,
                             @Pattern(regexp = COMMAND_ID) String creationCommandId);
    ProcessDraftPageDTO list(@NotNull ProcessActor owner, @Pattern(regexp = DEFINITION_KEY) String definitionKey,
                             @Pattern(regexp = "EDITING|PUBLISHED|DISCARDED") String state,
                             @Pattern(regexp = ProcessDraftPatterns.GROUP_CODE) String groupCode,
                             @Pattern(regexp = ProcessDraftPatterns.TYPE_CODE) String typeCode,
                             @Min(1) Integer limit, @Size(min = 1, max = 2048) String cursor,
                             @Pattern(regexp = COMMAND_ID) String creationCommandId);
    DraftMutationResultDTO discard(@NotNull ProcessActor owner, @NotNull @Pattern(regexp = DRAFT_ID) String draftId, @NotNull @Valid DiscardProcessDraftCommand command);
}
