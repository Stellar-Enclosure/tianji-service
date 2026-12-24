package top.egon.cola.platform.tianji.process.common.constant;

/** Shared identifier validation patterns for drafts, releases, and taxonomy. */
public final class ProcessDraftPatterns {
    public static final String DEFINITION_KEY = "[A-Za-z_][A-Za-z0-9_.-]{0,127}";
    public static final String DRAFT_ID = "[A-Za-z][A-Za-z0-9_.:-]{0,127}";
    public static final String COMMAND_ID = "[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}";
    public static final String RELEASE_VERSION = "[A-Za-z0-9][A-Za-z0-9_.-]{0,127}";
    public static final String GROUP_CODE = "pg-[A-Za-z0-9_.-]{1,125}";
    public static final String TYPE_CODE = "pt-[A-Za-z0-9_.-]{1,125}";

    private ProcessDraftPatterns() { }
}
