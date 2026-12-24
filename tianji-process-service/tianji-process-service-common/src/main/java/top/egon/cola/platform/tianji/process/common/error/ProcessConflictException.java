package top.egon.cola.platform.tianji.process.common.error;

public final class ProcessConflictException extends IllegalStateException {
    public ProcessConflictException() { super("Process command conflicts with an existing request"); }
}
