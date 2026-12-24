package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.agent.application.tool.HistoricalToolReceiptAuthorization;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;

import java.util.UUID;
import java.util.function.Function;

public interface HistoricalStartReceiptServletUseCase extends HistoricalToolReceiptAuthorization, HistoricalStartReceiptTypes {
    ReceiptVO reconcile(String runId, UUID intentId, Function<TrustedAgentActor, ReceiptVO> command);
}
