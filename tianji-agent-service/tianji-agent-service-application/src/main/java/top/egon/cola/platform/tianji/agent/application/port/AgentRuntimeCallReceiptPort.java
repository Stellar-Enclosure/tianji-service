package top.egon.cola.platform.tianji.agent.application.port;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.agent.domain.AgentRunLease;
import top.egon.cola.platform.tianji.agent.domain.RuntimeCallReceiptBO;
import top.egon.cola.platform.tianji.agent.domain.RuntimeCallReceiptBO.DispatchVO;
import top.egon.cola.platform.tianji.agent.domain.RuntimeCallReceiptBO.OutcomeVO;

import java.util.UUID;
import java.util.function.Consumer;

public interface AgentRuntimeCallReceiptPort {
    RuntimeCallReceiptBO prepare(@NotNull @Valid TrustedAgentActor owner, @NotNull @Valid AgentRunLease lease,
                                 @Positive long runRevision, @NotNull @Valid RuntimeCallReceiptBO request,
                                 @NotNull Runnable verifyCurrentPermit);
    RuntimeCallReceiptBO markDispatched(@NotNull @Valid TrustedAgentActor owner, @NotNull @Valid AgentRunLease lease,
                                        @Positive long runRevision, @NotNull UUID callId, @Positive long expectedRevision,
                                        @Valid DispatchVO dispatch, @NotNull Runnable verifyCurrentPermit);
    RuntimeCallReceiptBO markDispatched(@NotNull @Valid TrustedAgentActor owner, @NotNull @Valid AgentRunLease lease,
                                        @Positive long runRevision, @NotNull UUID callId, @Positive long expectedRevision,
                                        @Valid DispatchVO dispatch, @NotNull Runnable verifyCurrentPermit,
                                        Consumer<RuntimeCallReceiptBO> recordBusinessDispatch);
    RuntimeCallReceiptBO finish(@NotNull @Valid TrustedAgentActor owner, @NotNull @Valid AgentRunLease lease,
                                @Positive long runRevision, @NotNull UUID callId, @Positive long expectedRevision,
                                @Valid DispatchVO dispatch, @NotNull @Valid OutcomeVO outcome,
                                @NotNull Runnable verifyCurrentPermit);
    RuntimeCallReceiptBO finish(@NotNull @Valid TrustedAgentActor owner, @NotNull @Valid AgentRunLease lease,
                                @Positive long runRevision, @NotNull UUID callId, @Positive long expectedRevision,
                                @Valid DispatchVO dispatch, @NotNull @Valid OutcomeVO outcome,
                                @NotNull Runnable verifyCurrentPermit,
                                Consumer<RuntimeCallReceiptBO> recordBusinessOutcome);
}
