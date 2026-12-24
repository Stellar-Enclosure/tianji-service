package top.egon.cola.platform.tianji.agent.adapter.security;

import top.egon.cola.platform.tianji.contract.orchestration.LinkedAgentClient;
import top.egon.cola.platform.tianji.contract.memory.MemoryClient;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.LocalizedText;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionDefinition;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionMessage;

/** Resource identities and permission meanings owned by the Tianji Agent server. */
@PermissionDefinition(code = TianjiAgentPermissions.RESULT_RECEIVE, meaning = "Receive an authorized Agent terminal reference",
        labelPage = "tianji.permissions", labelKey = "permission.agent.result.receive")
@PermissionMessage(pageCode = "tianji.permissions", key = "permission.agent.result.receive", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Receive Agent results"))
@PermissionDefinition(code = TianjiAgentPermissions.START, meaning = "Start a tenant-scoped Agent run",
        labelPage = "tianji.permissions", labelKey = "permission.agent.start")
@PermissionDefinition(code = TianjiAgentPermissions.READ, meaning = "Read owned Agent runs and events",
        labelPage = "tianji.permissions", labelKey = "permission.agent.read")
@PermissionDefinition(code = TianjiAgentPermissions.CANCEL, meaning = "Request cancellation of an owned Agent run",
        labelPage = "tianji.permissions", labelKey = "permission.agent.cancel")
@PermissionDefinition(code = TianjiAgentPermissions.CHECKPOINT_RESUME, meaning = "Resume an owned Agent run from its verified expired checkpoint",
        labelPage = "tianji.permissions", labelKey = "permission.agent.checkpointResume")
@PermissionDefinition(code = TianjiAgentPermissions.SESSION_DELETE, meaning = "Delete an owned Agent session",
        labelPage = "tianji.permissions", labelKey = "permission.session.delete")
@PermissionDefinition(code = TianjiAgentPermissions.TEMPLATE_PUBLISH, meaning = "Publish an immutable Agent runtime template",
        labelPage = "tianji.permissions", labelKey = "permission.agent.templatePublish")
@PermissionMessage(pageCode = "tianji.permissions", key = "permission.agent.templatePublish", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Publish Agent runtime templates"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.templatePublish", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Publish an Agent runtime template"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.linked.runtimeSubmit", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Submit a process-linked Agent runtime node"))
@PermissionDefinition(code = TianjiAgentPermissions.LINKED_SUBMIT, meaning = "Submit an authorized process-linked Agent run",
        labelPage = "tianji.permissions", labelKey = "permission.linked.submit")
@PermissionDefinition(code = TianjiAgentPermissions.LINKED_RESOLVE, meaning = "Resolve an owned process-linked Agent submission",
        labelPage = "tianji.permissions", labelKey = "permission.linked.resolve")
@PermissionDefinition(code = TianjiAgentPermissions.LINKED_CLOSE, meaning = "Close an owned process-linked Agent submission",
        labelPage = "tianji.permissions", labelKey = "permission.linked.close")
@PermissionMessage(pageCode = "tianji.permissions", key = "permission.agent.start", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Start Agent runs"))
@PermissionMessage(pageCode = "tianji.permissions", key = "permission.agent.read", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Read Agent runs and events"))
@PermissionMessage(pageCode = "tianji.permissions", key = "permission.agent.cancel", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Cancel Agent runs"))
@PermissionMessage(pageCode = "tianji.permissions", key = "permission.agent.checkpointResume", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Resume owned Agent checkpoints"),
                @LocalizedText(locale = "zh-CN", text = "恢复本人 Agent 检查点")})
@PermissionMessage(pageCode = "tianji.permissions", key = "permission.session.delete", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Delete Agent sessions"))
@PermissionMessage(pageCode = "tianji.permissions", key = "permission.linked.submit", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Submit linked Agent runs"))
@PermissionMessage(pageCode = "tianji.permissions", key = "permission.linked.resolve", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Resolve linked Agent submissions"))
@PermissionMessage(pageCode = "tianji.permissions", key = "permission.linked.close", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Close linked Agent submissions"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.start", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Start an Agent run"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.startSession", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Start an Agent run with a session"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.get", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Read an Agent run"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.recoveryDisposition", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Read owned Agent recovery evidence"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.contextSnapshots", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Read prepared Agent context metadata"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.contextManifestSelf", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Read owned turn context manifest and zone token breakdown"),
                @LocalizedText(locale = "zh-CN", text = "查看本人运行轮次上下文清单与分区 Token 构成")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.contextContentSelf", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Read owned decrypted 7-day turn context payload"),
                @LocalizedText(locale = "zh-CN", text = "查看本人运行轮次 7 天内加密上下文正文")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.memoryCenterOverview", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Read personal dual-scope memory overview and profile toggle"),
                @LocalizedText(locale = "zh-CN", text = "查看个人双作用域记忆概览与画像开关")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.memoryCenterList", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "List personal long-term memories across profile and Agent scopes"),
                @LocalizedText(locale = "zh-CN", text = "查询个人长期记忆条目列表")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.memoryCenterUpdate", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Edit and correct a personal long-term memory entry"),
                @LocalizedText(locale = "zh-CN", text = "编辑修订个人长期记忆条目")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.memoryCenterForget", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Forget and erase a personal long-term memory entry"),
                @LocalizedText(locale = "zh-CN", text = "遗忘并擦除个人长期记忆条目")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.memoryCenterUndo", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Undo automatic memories written by an owned Agent turn"),
                @LocalizedText(locale = "zh-CN", text = "一键撤销指定轮次自动记住的记忆")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.memoryCenterProfilePref", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Toggle personal cross-Agent user profile memory sharing"),
                @LocalizedText(locale = "zh-CN", text = "切换本人跨 Agent 画像记忆开关")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.memoryCenterAccessLogs", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Read personal memory recall, write, and gate decision logs"),
                @LocalizedText(locale = "zh-CN", text = "查询个人记忆召回、写入与门禁日志")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.memoryCenterAuditTrail", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Read personal immutable audit trail of admin content inspections"),
                @LocalizedText(locale = "zh-CN", text = "查看谁查看过我的上下文与长期记忆内容")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.observabilitySummary", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Read desensitized per-Agent context and memory metrics within data scope"),
                @LocalizedText(locale = "zh-CN", text = "查看权限范围内按 Agent 聚合的脱敏上下文与记忆指标")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.observabilityRuns", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "List desensitized turn context manifests within data scope"),
                @LocalizedText(locale = "zh-CN", text = "查询权限范围内近期脱敏轮次上下文清单")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.observabilityInspectContent", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Audited high-privilege inspection of redacted turn context payload"),
                @LocalizedText(locale = "zh-CN", text = "强制事由留痕审计查看脱敏运行轮次上下文正文")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.observabilityInspectMemories", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Audited high-privilege inspection of user long-term memories"),
                @LocalizedText(locale = "zh-CN", text = "强制事由留痕审计查看目标用户长期记忆")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.list", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "List owned Agent runs"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.siCatalog", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "List published Tianshu SI Agents"),
                @LocalizedText(locale = "zh-CN", text = "查询天枢已发布 Agent 目录")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.knowledgeBases", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "List accessible Yaoguang knowledge bases"),
                @LocalizedText(locale = "zh-CN", text = "查询瑶光可检索知识库")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.siExecute", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Execute a published Tianshu SI Agent via Agent Flow"),
                @LocalizedText(locale = "zh-CN", text = "执行天枢已发布 Agent")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.chatCreate", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Create an interactive SI Agent chat session"),
                @LocalizedText(locale = "zh-CN", text = "创建智能助手对话会话")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.chatList", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "List owned SI Agent chat sessions"),
                @LocalizedText(locale = "zh-CN", text = "查询本人智能助手对话列表")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.chatGet", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Read an owned SI Agent chat session and messages"),
                @LocalizedText(locale = "zh-CN", text = "查看智能助手对话详情")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.chatWorkspace", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Read an owned coding workspace"),
                @LocalizedText(locale = "zh-CN", text = "查看本人智能助手编程工作区")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.chatUpdate", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Update owned SI Agent chat session metadata"),
                @LocalizedText(locale = "zh-CN", text = "更新智能助手对话配置")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.chatDelete", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Delete an owned SI Agent chat session"),
                @LocalizedText(locale = "zh-CN", text = "删除智能助手对话会话")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.chatSendMessage", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Send a message and stream SI Agent response"),
                @LocalizedText(locale = "zh-CN", text = "发送智能助手流式问答消息")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.chatResumeStream", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Resume an owned SI Agent chat SSE stream from Last-Event-ID"),
                @LocalizedText(locale = "zh-CN", text = "基于 Last-Event-ID 断点续订智能助手流式响应")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.chatCancelRun", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Cancel an active SI Agent chat generation run"),
                @LocalizedText(locale = "zh-CN", text = "终止智能助手当前生成任务")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.chatAttachmentUpload", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Upload multimodal attachment to an owned chat session"),
                @LocalizedText(locale = "zh-CN", text = "上传智能助手多模态会话附件")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.chatAttachmentRead", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Read or download an owned chat session attachment"),
                @LocalizedText(locale = "zh-CN", text = "读取或下载智能助手会话附件")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.chatAttachmentDelete", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Delete an owned chat session attachment"),
                @LocalizedText(locale = "zh-CN", text = "删除智能助手会话附件")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.chatArtifactRead", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Download a sandbox-generated artifact from an owned chat session"),
                @LocalizedText(locale = "zh-CN", text = "下载智能助手沙箱执行产物")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.extensionList", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "List visible SI Skills, MCP tools, and personal share requests"),
                @LocalizedText(locale = "zh-CN", text = "查询本人可见技能工具与共享申请")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.extensionInspect", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Inspect an external HTTPS MCP endpoint or GitHub Skill link"),
                @LocalizedText(locale = "zh-CN", text = "探测外部 HTTPS MCP 或 GitHub Skill 链接")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.extensionInstall", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Self-install an inspected MCP or Skill into personal SELF visibility"),
                @LocalizedText(locale = "zh-CN", text = "一键接入外部 MCP 或 Skill 到个人范围")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.extensionLifecycle", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Enable, disable, or delete a personal self-installed SI extension"),
                @LocalizedText(locale = "zh-CN", text = "启停或移除个人接入的技能与工具")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.extensionShareRequest", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Submit or withdraw a tenant-scoped SI visibility share request"),
                @LocalizedText(locale = "zh-CN", text = "提交或撤回租户内技能工具共享申请")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.result", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Read an Agent result"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.events", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Observe Agent events"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.cancel", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Cancel an Agent run"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.agent.checkpointResume", defaultLocale = "en-US",
        defaults = {@LocalizedText(locale = "en-US", text = "Resume an owned Agent run from its expired checkpoint"),
                @LocalizedText(locale = "zh-CN", text = "从已失联检查点恢复本人 Agent 运行")})
@PermissionMessage(pageCode = "tianji.permissions", key = "api.authorization.current", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Read the current permission view"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.session.create", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Create an Agent session"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.session.get", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Read an Agent session"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.session.list", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "List owned Agent sessions"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.session.delete", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Delete an Agent session"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.linked.submit", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Submit a linked Agent run"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.linked.resolve", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Resolve a linked Agent submission"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.linked.close", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Close a linked Agent submission"))
@PermissionDefinition(code = TianjiAgentPermissions.MEMORY_READ, meaning = "Read current authorized Memory facts",
        labelPage = "tianji.permissions", labelKey = "permission.memory.read")
@PermissionMessage(pageCode = "tianji.permissions", key = "permission.memory.read", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Read Memory"))
@PermissionDefinition(code = TianjiAgentPermissions.MEMORY_WRITE, meaning = "Create and correct explicit authorized Memory facts",
        labelPage = "tianji.permissions", labelKey = "permission.memory.write")
@PermissionMessage(pageCode = "tianji.permissions", key = "permission.memory.write", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Create and correct Memory"))
@PermissionDefinition(code = TianjiAgentPermissions.MEMORY_FORGET, meaning = "Forget authorized Memory facts and redact historical content",
        labelPage = "tianji.permissions", labelKey = "permission.memory.forget")
@PermissionMessage(pageCode = "tianji.permissions", key = "permission.memory.forget", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Forget Memory"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.memory.get", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Read an authorized Memory fact"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.memory.retrieve", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Retrieve authorized Memory facts"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.memory.candidates", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Review unconfirmed Memory candidates"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.memory.extractPreferences", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Extract candidates from approved owned preference sources"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.memory.preparePreferences", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Prepare an approved owned preference source"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.memory.mergeSuggestions", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Compare an unconfirmed Memory candidate with active facts"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.memory.preferenceIntentStatus", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Read owned preference extraction progress"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.memory.cancelPreferenceIntent", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Cancel pending owned preference extraction"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.memory.upsert", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Create or deduplicate a Memory fact"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.memory.correct", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Confirm or correct a Memory fact"))
@PermissionMessage(pageCode = "tianji.permissions", key = "api.memory.forget", defaultLocale = "en-US",
        defaults = @LocalizedText(locale = "en-US", text = "Forget a Memory fact"))
public final class TianjiAgentPermissions {
    public static final String MEMORY_READ = "TIANJI_MEMORY_READ";
    public static final String MEMORY_READ_SCOPE = MemoryClient.READ_SCOPE;
    public static final String MEMORY_WRITE = "TIANJI_MEMORY_WRITE";
    public static final String MEMORY_WRITE_SCOPE = MemoryClient.WRITE_SCOPE;
    public static final String MEMORY_FORGET = "TIANJI_MEMORY_FORGET";
    public static final String MEMORY_FORGET_SCOPE = MemoryClient.FORGET_SCOPE;
    public static final String MEMORY_GET_API = "tianji.api.memory.get";
    public static final String MEMORY_RETRIEVE_API = "tianji.api.memory.retrieve";
    public static final String MEMORY_CANDIDATES_API = "tianji.api.memory.candidates";
    public static final String MEMORY_EXTRACT_PREFERENCES_API = "tianji.api.memory.extractPreferences";
    public static final String MEMORY_PREPARE_PREFERENCES_API = "tianji.api.memory.preparePreferences";
    public static final String MEMORY_MERGE_SUGGESTIONS_API = "tianji.api.memory.mergeSuggestions";
    public static final String MEMORY_PREFERENCE_INTENT_STATUS_API = "tianji.api.memory.preferenceIntentStatus";
    public static final String MEMORY_PREFERENCE_INTENT_CANCEL_API = "tianji.api.memory.cancelPreferenceIntent";
    public static final String MEMORY_UPSERT_API = "tianji.api.memory.upsert";
    public static final String MEMORY_CORRECT_API = "tianji.api.memory.correct";
    public static final String MEMORY_FORGET_API = "tianji.api.memory.forget";

    public static final String RESULT_RECEIVE = "TIANJI_AGENT_RESULT_RECEIVE";
    public static final String START = "TIANJI_AGENT_START";
    public static final String READ = "TIANJI_AGENT_READ";
    public static final String CANCEL = "TIANJI_AGENT_CANCEL";
    public static final String CHECKPOINT_RESUME = "TIANJI_AGENT_CHECKPOINT_RESUME";
    public static final String SESSION_DELETE = "TIANJI_SESSION_DELETE";
    public static final String TEMPLATE_PUBLISH = "TIANJI_AGENT_TEMPLATE_PUBLISH";
    public static final String LINKED_SUBMIT = "TIANJI_LINKED_AGENT_SUBMIT";
    public static final String LINKED_RESOLVE = "TIANJI_LINKED_AGENT_RESOLVE";
    public static final String LINKED_CLOSE = "TIANJI_LINKED_AGENT_CLOSE";
    public static final String START_API = "tianji.api.agent.start";
    public static final String SESSION_START_API = "tianji.api.agent.startSession";
    public static final String GET_API = "tianji.api.agent.get";
    public static final String RECOVERY_DISPOSITION_API = "tianji.api.agent.recovery.disposition";
    public static final String CONTEXT_SNAPSHOTS_API = "tianji.api.agent.contextSnapshots";
    public static final String CONTEXT_MANIFEST_SELF_API = "tianji.api.agent.contextManifestSelf";
    public static final String CONTEXT_CONTENT_SELF_API = "tianji.api.agent.contextContentSelf";
    public static final String MEMORY_CENTER_OVERVIEW_API = "tianji.api.agent.memoryCenterOverview";
    public static final String MEMORY_CENTER_LIST_API = "tianji.api.agent.memoryCenterList";
    public static final String MEMORY_CENTER_UPDATE_API = "tianji.api.agent.memoryCenterUpdate";
    public static final String MEMORY_CENTER_FORGET_API = "tianji.api.agent.memoryCenterForget";
    public static final String MEMORY_CENTER_UNDO_API = "tianji.api.agent.memoryCenterUndo";
    public static final String MEMORY_CENTER_PROFILE_PREF_API = "tianji.api.agent.memoryCenterProfilePref";
    public static final String MEMORY_CENTER_ACCESS_LOGS_API = "tianji.api.agent.memoryCenterAccessLogs";
    public static final String MEMORY_CENTER_AUDIT_TRAIL_API = "tianji.api.agent.memoryCenterAuditTrail";
    public static final String OBSERVABILITY_SUMMARY_API = "tianji.api.agent.observabilitySummary";
    public static final String OBSERVABILITY_RUNS_API = "tianji.api.agent.observabilityRuns";
    public static final String OBSERVABILITY_INSPECT_CONTENT_API = "tianji.api.agent.observabilityInspectContent";
    public static final String OBSERVABILITY_INSPECT_MEMORIES_API = "tianji.api.agent.observabilityInspectMemories";
    public static final String LIST_API = "tianji.api.agent.list";
    public static final String SI_CATALOG_API = "tianji.api.agent.siCatalog";
    public static final String KNOWLEDGE_BASES_API = "tianji.api.agent.knowledgeBases";
    public static final String SI_EXECUTE_API = "tianji.api.agent.siExecute";
    public static final String CHAT_CREATE_API = "tianji.api.agent.chatCreate";
    public static final String CHAT_LIST_API = "tianji.api.agent.chatList";
    public static final String CHAT_WORKSPACE_API = "tianji.api.agent.chatWorkspace";
    public static final String CHAT_GET_API = "tianji.api.agent.chatGet";
    public static final String CHAT_UPDATE_API = "tianji.api.agent.chatUpdate";
    public static final String CHAT_DELETE_API = "tianji.api.agent.chatDelete";
    public static final String CHAT_SEND_MESSAGE_API = "tianji.api.agent.chatSendMessage";
    public static final String CHAT_RESUME_STREAM_API = "tianji.api.agent.chatResumeStream";
    public static final String CHAT_CANCEL_RUN_API = "tianji.api.agent.chatCancelRun";
    public static final String CHAT_ATTACHMENT_UPLOAD_API = "tianji.api.agent.chatAttachmentUpload";
    public static final String CHAT_ATTACHMENT_READ_API = "tianji.api.agent.chatAttachmentRead";
    public static final String CHAT_ATTACHMENT_DELETE_API = "tianji.api.agent.chatAttachmentDelete";
    public static final String CHAT_ARTIFACT_READ_API = "tianji.api.agent.chatArtifactRead";
    public static final String EXTENSION_LIST_API = "tianji.api.agent.extensionList";
    public static final String EXTENSION_INSPECT_API = "tianji.api.agent.extensionInspect";
    public static final String EXTENSION_INSTALL_API = "tianji.api.agent.extensionInstall";
    public static final String EXTENSION_LIFECYCLE_API = "tianji.api.agent.extensionLifecycle";
    public static final String EXTENSION_SHARE_REQUEST_API = "tianji.api.agent.extensionShareRequest";
    public static final String RESULT_API = "tianji.api.agent.result";
    public static final String EVENTS_API = "tianji.api.agent.events";
    public static final String CANCEL_API = "tianji.api.agent.cancel";
    public static final String CHECKPOINT_RESUME_API = "tianji.api.agent.checkpointResume";
    public static final String CURRENT_AUTH_API = "tianji.api.authorization.current";
    public static final String SESSION_CREATE_API = "tianji.api.session.create";
    public static final String SESSION_GET_API = "tianji.api.session.get";
    public static final String SESSION_LIST_API = "tianji.api.session.list";
    public static final String SESSION_DELETE_API = "tianji.api.session.delete";
    public static final String TEMPLATE_PUBLISH_API = "tianji.api.agent.template.publish.v2";
    public static final String LINKED_RUNTIME_SUBMIT_API = "tianji.api.agent.linkedSubmit.v2";
    public static final String LINKED_SUBMIT_API = "tianji.api.agent.linkedSubmit";
    public static final String LINKED_RESOLVE_API = "tianji.api.agent.linkedResolve";
    public static final String LINKED_CLOSE_API = "tianji.api.agent.linkedClose";
    public static final String START_SCOPE = "tianji:agent:start";
    public static final String READ_SCOPE = "tianji:agent:read";
    public static final String CANCEL_SCOPE = "tianji:agent:cancel";
    public static final String CHECKPOINT_RESUME_SCOPE = "tianji:agent:checkpoint-resume";
    public static final String SESSION_DELETE_SCOPE = "tianji:session:delete";
    public static final String TEMPLATE_PUBLISH_SCOPE = "tianji:agent:template:publish";
    public static final String LINKED_SUBMIT_SCOPE = LinkedAgentClient.SUBMIT_SCOPE;
    public static final String LINKED_RESOLVE_SCOPE = LinkedAgentClient.RESOLVE_SCOPE;
    public static final String LINKED_CLOSE_SCOPE = LinkedAgentClient.CLOSE_SCOPE;

    private TianjiAgentPermissions() { }
}
