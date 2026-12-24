package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import java.util.Map;
import java.util.function.BooleanSupplier;

/** Executes a single bounded command with an isolated snapshot; all file results are untrusted. */
@FunctionalInterface
public interface TianjiWorkspaceExecutor {

    ResultVO execute(String execId, String language, String command, Map<String, byte[]> files,
                     int timeoutSeconds, BooleanSupplier cancelled);

    public record ResultVO(int exitCode, boolean timedOut, String stdout, String stderr,
                    Map<String, byte[]> updatedFiles, String sandboxId, long durationMs,
                    boolean stdoutTruncated, boolean stderrTruncated) {

        public ResultVO(int exitCode, boolean timedOut, String stdout, String stderr,
                        Map<String, byte[]> updatedFiles, String sandboxId, long durationMs) {
            this(exitCode, timedOut, stdout, stderr, updatedFiles, sandboxId, durationMs, false, false);
        }

        public ResultVO {
            stdoutTruncated |= stdout != null && stdout.length() > TianjiWorkspacePaths.MAX_OUTPUT_CHARS;
            stderrTruncated |= stderr != null && stderr.length() > TianjiWorkspacePaths.MAX_OUTPUT_CHARS;
            stdout = TianjiWorkspacePaths.clip(stdout, TianjiWorkspacePaths.MAX_OUTPUT_CHARS);
            stderr = TianjiWorkspacePaths.clip(stderr, TianjiWorkspacePaths.MAX_OUTPUT_CHARS);
            updatedFiles = TianjiWorkspacePaths.freeze(updatedFiles);
            sandboxId = TianjiWorkspacePaths.clip(sandboxId, 128);
            if (durationMs < 0 || durationMs > 600_000) {
                throw new IllegalArgumentException("Invalid sandbox duration");
            }
        }
    }
    /** Safe failure details for a workspace execution whose returned snapshot cannot be published. */
    public final class ProtocolFailure extends RuntimeException {
        private final String execId;
        private final long durationMs;

        ProtocolFailure(String execId, long durationMs, String diagnostic) {
            super(diagnostic);
            this.execId = execId;
            this.durationMs = durationMs;
        }

        String execId() { return execId; }
        long durationMs() { return durationMs; }
    }
}
