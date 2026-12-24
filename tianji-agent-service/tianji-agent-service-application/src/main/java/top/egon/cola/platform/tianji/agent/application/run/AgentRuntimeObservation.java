package top.egon.cola.platform.tianji.agent.application.run;

import org.springframework.lang.Nullable;
import top.egon.cola.platform.tianji.agent.domain.AgentRunAuthorization;
import top.egon.cola.platform.tianji.agent.domain.RuntimeCallReceiptBO;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;
import top.egon.cola.platform.tianji.contract.agent.AgentRunDTO;

import java.util.UUID;

/** Optional host-owned observation port. Only trusted identifiers, receipt digests and counters cross it. */
@FunctionalInterface
public interface AgentRuntimeObservation {

    Attempt begin(TrustedAgentActor actor, AgentRunDTO run, AgentRunAuthorization.Request authorization);

    public interface Attempt {
        Call call(UUID id, RuntimeCallReceiptBO.Kind kind, String name);

        void finish(String status, @Nullable Long revision, @Nullable String errorCode);
    }

    public interface Call {
        /** Enqueue while the corresponding receipt is still in its local write transaction. */
        void started(@Nullable String inputSha256);

        void finished(OutcomeVO outcome);

        /** Completes denied/pre-dispatch calls and replays that did not create an active dispatch. */
        void fallback(String status, @Nullable String errorCode);

        default void started(RuntimeCallReceiptBO receipt) {
            started(receipt.getInputSha256());
        }

        default void finished(RuntimeCallReceiptBO receipt) {
            finished(new OutcomeVO(receipt.getState().name(), receipt.getResultSha256(),
                    receipt.getInputTokens(), receipt.getOutputTokens(), receipt.getErrorCode()));
        }
    }

    public record OutcomeVO(String status, @Nullable String resultSha256, @Nullable Long inputTokens,
                     @Nullable Long outputTokens, @Nullable String errorCode) { }
}
