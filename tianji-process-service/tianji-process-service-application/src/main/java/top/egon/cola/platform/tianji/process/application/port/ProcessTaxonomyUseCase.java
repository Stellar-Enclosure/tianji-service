package top.egon.cola.platform.tianji.process.application.port;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.BindProcessDefinitionClassificationCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.CreateProcessGroupCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.CreateProcessTypeCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessDefinitionClassificationDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessGroupDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessTaxonomyTreeDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessTypeDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.UpdateProcessGroupCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.UpdateProcessTypeCommand;
import top.egon.cola.platform.tianji.process.common.constant.ProcessDraftPatterns;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;

public interface ProcessTaxonomyUseCase {
    String GROUP_CODE = ProcessDraftPatterns.GROUP_CODE;
    String TYPE_CODE = ProcessDraftPatterns.TYPE_CODE;

    ProcessTaxonomyTreeDTO tree(@NotNull ProcessActor actor);
    ProcessGroupDTO createGroup(@NotNull ProcessActor actor, @NotNull @Valid CreateProcessGroupCommand command);
    ProcessGroupDTO updateGroup(@NotNull ProcessActor actor, @NotNull @Pattern(regexp = GROUP_CODE) String groupCode, @NotNull @Valid UpdateProcessGroupCommand command);
    ProcessTypeDTO createType(@NotNull ProcessActor actor, @NotNull @Pattern(regexp = GROUP_CODE) String groupCode, @NotNull @Valid CreateProcessTypeCommand command);
    ProcessTypeDTO updateType(@NotNull ProcessActor actor, @NotNull @Pattern(regexp = GROUP_CODE) String groupCode,
                              @NotNull @Pattern(regexp = TYPE_CODE) String typeCode, @NotNull @Valid UpdateProcessTypeCommand command);
    ProcessDefinitionClassificationDTO getClassification(@NotNull ProcessActor actor, @NotNull @Pattern(regexp = ProcessDraftPatterns.DEFINITION_KEY) String definitionKey);
    ProcessDefinitionClassificationDTO bindClassification(@NotNull ProcessActor actor, @NotNull @Pattern(regexp = ProcessDraftPatterns.DEFINITION_KEY) String definitionKey,
                                                          @NotNull @Valid BindProcessDefinitionClassificationCommand command);
}
