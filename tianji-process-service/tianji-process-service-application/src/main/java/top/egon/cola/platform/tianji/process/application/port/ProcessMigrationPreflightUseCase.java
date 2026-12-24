package top.egon.cola.platform.tianji.process.application.port;

import top.egon.cola.platform.tianji.contract.orchestration.GetProcessInstanceQuery;
import top.egon.cola.platform.tianji.contract.orchestration.GetProcessReleaseQuery;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;

import java.time.Instant;

public interface ProcessMigrationPreflightUseCase {
    ProcessMigrationPreflightDTO inspectForResourceActor(ProcessActor resourceActor, ValidateProcessMigrationQuery query);

    public record ValidateProcessMigrationQuery(String instanceId, String targetReleaseVersion,
                                                String expectedTargetManifestSha256) {
        public ValidateProcessMigrationQuery {
            instanceId = new GetProcessInstanceQuery(instanceId).instanceId();
            targetReleaseVersion = new GetProcessReleaseQuery(targetReleaseVersion).releaseVersion();
            if (expectedTargetManifestSha256 == null || !expectedTargetManifestSha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Process migration preflight query is invalid");
            }
        }
    }

    public record ProcessMigrationPreflightDTO(String instanceId, String sourceReleaseVersion,
                                               String targetReleaseVersion, ProcessMigrationPreflightStatusEnum status,
                                               String activityId, Instant observedAt) { }

    public enum ProcessMigrationPreflightStatusEnum {
        NATIVE_STRUCTURE_VALIDATED_ONLY, INSTANCE_NOT_LIVE, TARGET_UNAVAILABLE, TARGET_PIN_MISMATCH,
        RELEASE_PAIR_UNSUPPORTED, SHAPE_UNSUPPORTED, ACTIVE_EVIDENCE_UNSAFE, NATIVE_REJECTED
    }
}
