package top.egon.cola.platform.tianji.process.common.error;

public final class ProcessDecisionFailedException extends IllegalStateException {
    public ProcessDecisionFailedException() { super("Decision evaluation failed"); }
}
