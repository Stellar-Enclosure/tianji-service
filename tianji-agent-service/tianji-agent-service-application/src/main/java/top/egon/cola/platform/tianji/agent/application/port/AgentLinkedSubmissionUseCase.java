package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.agent.application.run.TianjiSiExecutionBundleService.FrozenSiBundleVO;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.contract.agent.AgentRunDTO;
import top.egon.cola.platform.tianji.contract.orchestration.LinkedAgentLookupQuery;
import top.egon.cola.platform.tianji.contract.orchestration.LinkedAgentStartCommand;
import top.egon.cola.platform.tianji.contract.orchestration.LinkedAgentSubmissionDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.AgentRuntimeTemplateCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.LinkedAgentRuntimeCommand;

import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

public interface AgentLinkedSubmissionUseCase {
    AgentRunDTO submit(TrustedAgentActor actor, LinkedAgentStartCommand command);
    Optional<LinkedAgentSubmissionDTO> resolve(TrustedAgentActor actor, LinkedAgentLookupQuery query);
    LinkedAgentSubmissionDTO close(TrustedAgentActor actor, LinkedAgentLookupQuery query);
    AgentRunDTO submitRuntimeV2(TrustedAgentActor actor, LinkedAgentRuntimeCommand command);
    AgentRunDTO submitRuntimeV2(TrustedAgentActor actor, LinkedAgentRuntimeCommand command, BooleanSupplier newAdmissionEnabled);
    AgentRunDTO submitRuntimeV2(TrustedAgentActor actor, LinkedAgentRuntimeCommand command, BooleanSupplier newAdmissionEnabled,
                                Function<AgentRuntimeTemplateCommand, FrozenSiBundleVO> prepare);
    Optional<LinkedAgentSubmissionDTO> resolveRuntimeV2(TrustedAgentActor actor, LinkedAgentLookupQuery query);
}
