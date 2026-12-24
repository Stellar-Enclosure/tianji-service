package top.egon.cola.platform.tianji.process.infrastructure.worker;

import org.flowable.spring.SpringProcessEngineConfiguration;

/** Worker leases require both native async completion and expired-lock recovery. */
public final class WorkerNativeAvailability {
    private WorkerNativeAvailability() { }

    public static void requireConfigured(SpringProcessEngineConfiguration process) {
        var configuration = process.getAsyncExecutorConfiguration();
        if (!process.isAsyncExecutorActivate() || configuration == null
                || !configuration.isAsyncJobAcquisitionEnabled() || !configuration.isResetExpiredJobEnabled()) {
            throw new IllegalStateException("Worker acquisition requires the native job executor and expired-lock reset");
        }
    }

    public static void require(SpringProcessEngineConfiguration process) {
        requireConfigured(process);
        if (process.getAsyncExecutor() == null || !process.getAsyncExecutor().isActive()) {
            throw new IllegalStateException("Worker acquisition requires the native job executor and expired-lock reset");
        }
    }
}
