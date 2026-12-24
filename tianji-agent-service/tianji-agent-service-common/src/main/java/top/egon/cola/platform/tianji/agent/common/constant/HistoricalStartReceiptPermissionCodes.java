package top.egon.cola.platform.tianji.agent.common.constant;

/** Shared constants for historical START receipt reconciliation. */
public final class HistoricalStartReceiptPermissionCodes {
    public static final String RECONCILE = "TIANJI_AGENT_TOOL_RECEIPT_RECONCILE";
    public static final String SCOPE = "tianji:agent:tool-receipt:reconcile";
    public static final String RESOURCE = "tianji.api.agent.toolReceipt.reconcile";
    public static final String PATH = "/api/tianji/v1/agent-checkpoints/reconcile-start-receipt";
    public static final String ENABLED = "stellar.tianji.agent.recovery.historical-start-receipt.enabled";

    private HistoricalStartReceiptPermissionCodes() { }
}
