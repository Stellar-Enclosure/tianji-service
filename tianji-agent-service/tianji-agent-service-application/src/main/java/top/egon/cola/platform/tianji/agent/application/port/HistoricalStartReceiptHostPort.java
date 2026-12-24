package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.agent.application.tool.HistoricalToolReceiptAuthorization;
import top.egon.cola.platform.tianji.agent.common.TrustedAgentActor;

import java.util.UUID;

public interface HistoricalStartReceiptHostPort extends HistoricalStartReceiptTypes, AutoCloseable {
    boolean usesAuthority(HistoricalToolReceiptAuthorization candidate);
    ReceiptVO observe(TrustedAgentActor owner, String dispatchRunId, UUID intentId);
}
