package top.egon.cola.platform.tianji.process.common.constant;

/** Shared HTTP route path constants for Tianji Process Service. */
public final class ProcessRoutePaths {
    public static final String DRAFT_CREATE_PATH = "/api/tianji/v2/process-definitions/{definitionKey}/drafts";
    public static final String DRAFT_PATH = "/api/tianji/v2/process-drafts/{draftId}";
    public static final String DRAFT_LIST_PATH = "/api/tianji/v2/process-drafts";
    public static final String DRAFT_DISCARD_PATH = DRAFT_PATH + "/discard-commands";

    public static final String TAXONOMY_GROUPS_PATH = "/api/tianji/v2/process-groups";
    public static final String TAXONOMY_GROUP_PATH = TAXONOMY_GROUPS_PATH + "/{groupCode}";
    public static final String TAXONOMY_TYPES_PATH = TAXONOMY_GROUP_PATH + "/types";
    public static final String TAXONOMY_TYPE_PATH = TAXONOMY_TYPES_PATH + "/{typeCode}";
    public static final String TAXONOMY_DEFINITION_CLASSIFICATION_PATH = "/api/tianji/v2/process-definitions/{definitionKey}/classification";

    public static final String AUTOMATION_VALIDATE_PATH = "/api/tianji/v2/process-model-validations";
    public static final String AUTOMATION_RELEASES_PATH = "/api/tianji/v2/process-releases";
    public static final String AUTOMATION_RELEASE_PATH = AUTOMATION_RELEASES_PATH + "/{releaseVersion}";
    public static final String AUTOMATION_INSTANCES_PATH = "/api/tianji/v2/process-instances";
    public static final String AUTOMATION_INSTANCE_PATH = AUTOMATION_INSTANCES_PATH + "/{instanceId}";

    public static final String ACTIVATION_PATH = "/api/tianji/v2/process-definitions/{definitionKey}/activations";
    public static final String NODE_EXECUTION_PATH = AUTOMATION_INSTANCE_PATH + "/node-executions";
    public static final String NODE_RETRY_PATH = AUTOMATION_INSTANCE_PATH + "/node-retries";

    public static final String EVENTS_PATH = "/api/tianji/v2/process-events";
    public static final String EVENT_RECEIPT_PATH = "/api/tianji/v2/process-event-receipts/{receiptId}";

    public static final String ENGINE_TASK_PATH = "/api/tianji/v2/process-tasks/{taskId}";
    public static final String ENGINE_TASK_COMPLETION_PATH = ENGINE_TASK_PATH + "/completions";

    public static final String WORKER_AUTOMATION_PATH = "/api/tianji/v2/worker-tasks";
    public static final String WORKER_ACQUIRE_AUTOMATION_PATH = WORKER_AUTOMATION_PATH + "/acquire";
    public static final String WORKER_COMPLETE_AUTOMATION_PATH = WORKER_AUTOMATION_PATH + "/complete";
    public static final String WORKER_FAIL_AUTOMATION_PATH = WORKER_AUTOMATION_PATH + "/fail";

    public static final String PROCESS_CORRELATION_PATH = "/process-instance-correlations";
    public static final String CURRENT_PERMISSION_PATH = "/api/tianji/v1/authorization/effective-permissions";
    public static final String START_RECEIPT_PATH = "/api/tianji/v1/process-start-receipts";

    private ProcessRoutePaths() { }
}
