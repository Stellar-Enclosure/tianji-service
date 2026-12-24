package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.agent.common.AgentLedgerException;
import top.egon.cola.platform.tianji.agent.domain.AgentExecutionGrant;
import top.egon.cola.platform.tianji.agent.domain.AgentRunAuthorization;
import top.egon.cola.platform.tianji.contract.agent.AgentErrorCodeEnum;
import top.egon.cola.platform.tianji.contract.agent.AgentRunStatusEnum;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

public interface AgentCheckpointResumeTypes {
    String PURPOSE = "TIANJI_AGENT_RUN_RESUME";

    public interface ResumeAuthorization {
        Optional<ResumePermit> authorize(ResumeRequest request);
    }

    public record ResumeCommand(String runId, String commandId, long expectedRevision) {
        public ResumeCommand {
            if (!text(runId, 64) || !text(commandId, 128) || expectedRevision < 0 || expectedRevision > Long.MAX_VALUE - 2) {
                throw new IllegalArgumentException("Agent checkpoint takeover command is invalid");
            }
        }
    
        @Override public String toString() { return "ResumeCommand[redacted]"; }
    }

    public record ResumeRequest(AgentRunAuthorization.Request execution, ResumeCommand command, String cutSha256) {
        public ResumeRequest {
            Objects.requireNonNull(execution, "execution");
            Objects.requireNonNull(command, "command");
            if (!execution.runId().equals(command.runId()) || !execution.sessionRequired()
                    || cutSha256 == null || !cutSha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Agent checkpoint takeover authorization binding is invalid");
            }
        }
    
        /** Fixed domain separation for an authority binding this exact owner, checkpoint and command to its resource. */
        public String bindingSha256(URI resource) {
            return hash(List.of(PURPOSE, AgentExecutionGrant.fingerprint(execution, resource),
                    command.runId(), command.commandId(), Long.toString(command.expectedRevision()), cutSha256));
        }
    
        @Override public String toString() { return "ResumeRequest[redacted]"; }
    }

    public record ResumePermit(ResumeRequest request, Instant expiresAt) {
        public ResumePermit {
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(expiresAt, "expiresAt");
            if (expiresAt.isAfter(request.execution().deadlineAt())) {
                throw new IllegalArgumentException("Agent checkpoint takeover authorization expiry is invalid");
            }
        }
    
        @Override public String toString() { return "ResumePermit[redacted]"; }
    }

    public record Acknowledgement(String runId, AgentRunStatusEnum status, int attempt, long revision) { }

    private static boolean text(String value, int max) {
        return value != null && !value.isBlank() && value.length() <= max && value.equals(value.trim())
                && value.chars().noneMatch(Character::isISOControl) && StandardCharsets.UTF_8.newEncoder().canEncode(value);
    }

    private static String hash(List<String> fields) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                byte[] value = field.getBytes(StandardCharsets.UTF_8);
                digest.update((byte) (value.length >>> 24));
                digest.update((byte) (value.length >>> 16));
                digest.update((byte) (value.length >>> 8));
                digest.update((byte) value.length);
                digest.update(value);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException failure) {
            throw new AgentLedgerException(AgentErrorCodeEnum.TIANJI_DEPENDENCY_UNAVAILABLE, "SHA-256 unavailable");
        }
    }
}
