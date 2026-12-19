# Portal 通用助手、只读 MCP 工具与 Agentic Flow 详细设计规格（Spec）

| Field | Value |
| --- | --- |
| Document | `docs/egon/spec/2026-12-19-16-50-portal-general-assistant-agentic-flow-spec.md` |
| Status | `Accepted` (User approved `portal-general-agent-plan.md` v2 on 2026-12-19) |
| Type | `Feature` |
| Complexity | `Complex` |
| Complexity Drivers | Multi-turn SSE streaming chat, Yaoguang hybrid RAG citations, Yuheng read-only MCP tool execution over unified Tianquan auth, recursive Agent-as-Tool delegation (`subAgentKeys`) with depth/cycle/budget/version-pinning guardrails |
| Created | `2026-12-19 16:50 +09:00` |
| Updated | `2026-12-19 16:50 +09:00` |
| Owner | `mario` |
| Repository | `tianji-service` (primary), coordinated with `yuheng-service`, `tianshu-service` (SI assets), `tianquan-service` (RBAC3 grants), `portal`, `platform-deploy`, `ui-e2e-tests` |
| Scope | `stellar-enclosure-tianji-agent-server`, `stellar-enclosure-mcp-access-service`, `portal` |
| Baseline Revision | `tianji-service@7ef8990`, `yuheng-service@9aac6ba`, `tianshu-service@b2a7882`, `portal@54fb8b1`, `platform-deploy@1fd52f3` |

---

## 1. 背景与现状证据

1. **门户 `/agent` 现状**：
   - `portal/src/pages/AgentPage.tsx` 仅渲染 3 张静态子应用跳转卡，`portal/src/router.tsx` 在 `resolved.kind === 'agent'` 时强制通过 Wujie 挂载 `yaoguang` 子应用的 `/xingyuan/yaoguang/assistant/knowledge`。
   - 用户已明确决策：`/agent` **整页替换**为原生星垣通用助手对话页，移除三张跳转卡与强制挂载瑶光逻辑。
2. **天机 Agent Live 运行时现状**（`stellar-enclosure-tianji-agent-server/.../integration/live/`）：
   - `TianjiSiAgentExecutionController` 提供 `GET /api/tianji/v1/agent-runs/catalog/si-agents`、`GET /catalog/knowledge-bases`、`POST /execute-si`。
   - `TianjiSiAgentFlowExecutionService` 仅支持**单轮、同步阻塞、无会话历史、单叶子 Agent**，仅挂载 `YaoguangRagToolCallback`（`yaoguang_knowledge_search`），忽略 `DdcSiAgentSpecBO.mcpServerKeys` 的真实 MCP 调用与 `DdcSiAgentSpecBO.subAgentKeys` 的多 Agent 委派。
   - `tianji_agent` PostgreSQL Schema 已具备 `tianji_agent.agent_session`（含 `session_state jsonb`、租户与主体主键及 V19 DataScope 列）、`tianji_agent.agent_run`（含 `session_id`、`correlation_id`、`idempotency_key` 唯一约束、`execution_snapshot jsonb`、`result jsonb`）与 `AgentLedgerService`。**直接复用现有表即可承载多轮会话、消息历史、幂等去重与父子 Run 追踪，无需新增共享库 DDL。**
3. **天枢 SI 四类资产现状**：
   - `AGENT` / `MCP` / `PROMPT` / `SKILL` 四类资产 REST 与校验策略（`DdcSiAgentContentStrategy`、`DdcSiMcpContentStrategy`、`DdcSiPromptSkillContentStrategy`）均已就绪。
   - `PROMPT` 与 `SKILL` 为独立资产类型：天机在组装系统指令时将 `PROMPT` 作为主体指令段落、将 `SKILL` 作为技能规范段落分区拼装。
   - `MCP` 发布受 `DdcSiMcpPublicationApprovalConfiguration` 不可变审批文件保护（`egon.cola.component.tianshu.admin.mcp-publication.approvals-file` + `approvals-sha256`）。
4. **玉衡 MCP 数据面现状**（`stellar-enclosure-mcp-access-service`）：
   - Phase 0 已修复 `RedisMcpSessionStore` 使用 `RMapCache` 触发 `redisson__*` 键越权 `NOPERM` 的缺陷（改用 `yuheng:mcp:sessions:<sessionId>` `RBucket` 原生 TTL）。
   - 仍有两个缺口阻断端到端 MCP 调用：
     1. `McpGatewayIdentityAuthenticator` 与 `Rbac3McpAuthorizationAdapter` 仅支持已下线的旧版 Shoubing/Jianshen 令牌，尚未像 `model-access-service`（`LlmTianquanJwtBridgeFilter`）那样桥接统一 `tianquan-service` 签发的 M2M/用户 JWT。
     2. `McpPublishedBindingLoader` 校验 SI 权威时调用 gRPC `DdcSiCatalogClient`，后者依赖旧版 Shoubing 服务令牌；需补充统一天权 M2M HTTP `DdcSiCatalogClient` 适配器（读取 `tianshu-admin-http-stable:18080/api/v1/tianshu/si/resources`）。
     3. `platform-deploy` 中 `yuheng-mcp-publication` ConfigMap 为空目录且 `validUntil` 将于 `2026-12-27` 过期，缺少确定性生成脚本。

---

## 2. 需求清单（REQ）与用例

| ID | 需求描述 | 验收标准 |
| --- | --- | --- |
| `REQ-001` | 多轮会话管理（新建、列表、详情、重命名、删除） | 按租户 + 当前登录用户严格隔离；刷新页面后会话与历史消息完整保留；支持分页与空态 |
| `REQ-002` | SSE 流式问答与瑶光混合 RAG 引用 | `POST .../chats/{chatId}/messages` 返回 `text/event-stream`，推送 `run_started`、`delta`、`tool_call_started/finished`、`citation`、`run_finished`、`error`；`clientMessageId` 幂等去重；支持主动取消与断开连接中止 |
| `REQ-003` | 玉衡只读 MCP 工具发布与天机接入 | 发布 `stellar-platform-readonly` SI MCP 服务并渲染 `yuheng-mcp-publication`（延长有效期至 `2027-12-31T00:00:00Z`）；天机复用 `agent-flow-starter` 的 `McpToolAdapter` 调用只读工具（`riskLevel=LOW`、`write=false`），拒绝写类工具 |
| `REQ-004` | Agentic Flow（子 Agent 工具化委派与护栏） | 解析 `subAgentKeys` 注册 `call_agent__<agentKey>` 工具；支持至少 2 层委派（`portal-general-assistant` → `platform-guide` → `kb-researcher`）；强制 `maxDepth=2`、调用栈环路检测、单轮子调用次数上限（默认 6）、Token 预算上限、同轮版本锁定、工具集隔离（子 Agent 不继承父级工具）、父子 Run Ledger 关联 |
| `REQ-005` | Portal `/agent` 整页替换为通用助手对话页 | 移除 3 张跳转卡与强制挂载瑶光逻辑；复用 `web-shared` + `antd` 实现会话栏、流式消息区、RAG/MCP/子 Agent 折叠调用卡、引用列表、停止生成、401/403/失败重试及身份切换清理 |

---

## 3. 架构与详细设计

### 3.1 总体协作架构

```mermaid
flowchart TD
  Portal["portal /agent<br/>GeneralAssistantPage"] -->|"REST + SSE<br/>Bearer Tianquan Token"| ChatCtrl["tianji-agent-api<br/>TianjiSiAgentChatController"]
  ChatCtrl --> ChatSvc["TianjiSiAgentChatService<br/>tianji_agent.agent_session + agent_run"]
  ChatSvc --> FlowSvc["TianjiSiAgentFlowExecutionService<br/>Turn Snapshot + Guardrails"]
  FlowSvc -->|"M2M JWT aud=tianshu"| Tianshu["tianshu-admin-http-stable<br/>SI AGENT / PROMPT / SKILL / MCP"]
  FlowSvc -->|"M2M JWT aud=yuheng"| ModelSvc["yuheng-model-service<br/>/v1/chat/completions (gemini-3-8-flash)"]
  FlowSvc -->|"Tool: yaoguang_knowledge_search"| Yaoguang["yaoguang-public<br/>/api/v1/yuheng/admin/workspace/retrieve"]
  FlowSvc -->|"Tool: mcp__server__tool<br/>(McpToolAdapter)"| McpSvc["yuheng-mcp-service<br/>/mcp/stellar-platform-readonly"]
  FlowSvc -->|"Tool: call_agent__key<br/>(depth+1, isolated tools)"| SubRun["Child SI Agent Run<br/>AgentLedger correlationId=parentRunId"]
```

### 3.2 REST 与 SSE 接口契约（`TianjiSiAgentChatController`）

路径前缀：`/api/tianji/v1/agent-runs/chats`（外部网关经已有 `control-tianji` HTTPRoute `/tianji/api/tianji/v1/agent-runs` 直达 `tianji-agent-api:8080`）。
DataScope 与应用准入：
- `@TianquanDataScope(menu = "tianji.page.runs", fallbackMenus = {"tianji.page.dashboard", "portal.page.agent"})`。
- `TianjiAgentTianquanSessionBridgeFilter` 对 `/api/tianji/v1/agent-runs/chats/**` 与 `/api/tianji/v1/agent-runs/catalog/**` 允许已订阅 `tianji` **或** `portal` 的天权用户访问（优先加载 `tianji` DataScope，若未订阅 `tianji` 则回退加载 `portal` DataScope）。

| 接口 ID | Method & Path | Permission Key / Code | 说明 |
| --- | --- | --- | --- |
| `API-CHAT-01` | `POST /api/tianji/v1/agent-runs/chats` | `tianji.api.agent.chatCreate` (`TIANJI_AGENT_START`) | 创建会话：`{ agentKey?, title?, kbIds? }` → 返回 `ChatSessionSummaryVO` |
| `API-CHAT-02` | `GET /api/tianji/v1/agent-runs/chats` | `tianji.api.agent.chatList` (`TIANJI_AGENT_READ`) | 分页查询当前用户未删除会话：`?pageNo=1&pageSize=20` |
| `API-CHAT-03` | `GET /api/tianji/v1/agent-runs/chats/{chatId}` | `tianji.api.agent.chatGet` (`TIANJI_AGENT_READ`) | 查询会话详情与消息列表（含每轮 `toolCalls`、`citations`、`usage`） |
| `API-CHAT-04` | `PUT /api/tianji/v1/agent-runs/chats/{chatId}` | `tianji.api.agent.chatUpdate` (`TIANJI_AGENT_START`) | 更新会话标题或绑定知识库：`{ title, kbIds? }` |
| `API-CHAT-05` | `DELETE /api/tianji/v1/agent-runs/chats/{chatId}` | `tianji.api.agent.chatDelete` (`TIANJI_SESSION_DELETE` / `TIANJI_AGENT_START`) | 删除当前用户拥有的会话 |
| `API-CHAT-06` | `POST /api/tianji/v1/agent-runs/chats/{chatId}/messages` | `tianji.api.agent.chatSendMessage` (`TIANJI_AGENT_START`) | 发送用户消息并以 `text/event-stream` 流式返回推理过程 |
| `API-CHAT-07` | `POST /api/tianji/v1/agent-runs/chats/{chatId}/runs/{runId}/cancel` | `tianji.api.agent.chatCancelRun` (`TIANJI_AGENT_CANCEL` / `TIANJI_AGENT_START`) | 取消正在执行的流式回答 |

#### SSE 事件契约（`API-CHAT-06`）
每个事件使用标准 SSE `event: <type>\ndata: <json>\n\n`，全部时间戳为 ISO-8601 UTC（`Instant.toString()`）：
1. `run_started`: `{"runId":"...","chatId":"...","clientMessageId":"...","agentKey":"portal-general-assistant","agentVersion":1,"modelName":"gemini-3-8-flash","startedAt":"2026-12-19T08:00:00Z"}`
2. `tool_call_started`: `{"runId":"...","callId":"...","kind":"RAG|MCP|SUB_AGENT","toolName":"...","targetKey":"...","depth":0,"parentRunId":"...","argumentsSummary":"...","startedAt":"..."}`
3. `tool_call_finished`: `{"runId":"...","callId":"...","kind":"RAG|MCP|SUB_AGENT","toolName":"...","targetKey":"...","depth":0,"parentRunId":"...","childRunId":"...","status":"OK|REJECTED|ERROR","latencyMs":120,"hitCount":3,"resultSummary":"...","nestedCalls":[...]}`
4. `citation`: `{"runId":"...","kbId":"...","kbName":"...","documentId":"...","chunkId":"...","title":"...","fileName":"...","headingPath":"...","score":0.87,"excerpt":"...","sourceAgentKey":"..."}`
5. `delta`: `{"runId":"...","delta":"文本片段"}`
6. `run_finished`: `{"runId":"...","chatId":"...","userMessageId":"...","assistantMessageId":"...","status":"COMPLETED|CANCELLED","answer":"完整回答","toolCalls":[...],"citations":[...],"usage":{"inputTokens":100,"outputTokens":80,"totalTokens":180},"durationMs":1540,"finishedAt":"..."}`
7. `error`: `{"runId":"...","code":"TIANJI_AGENT_CHAT_FAILED","message":"安全错误提示"}`

### 3.3 会话存储与上下文组装（`TianjiSiAgentChatRepository` + `TianjiSiAgentChatService`）

- 底层表：复用 `tianji_agent.agent_session`（`app_name = 'tianji-si-chat'`），所有读写按 `(tenant_id, subject_type, subject_issuer, subject_id, app_name, session_id)` 精确过滤，绝不跨用户或跨租户读取。
- **事务边界**：数据库读写仅在短事务内执行（创建会话、写入用户消息快照、落盘最终助手消息）；LLM、天枢、瑶光、玉衡 MCP 网络调用**严禁**处于数据库事务内。
- **幂等去重**：`clientMessageId`（`[A-Za-z0-9._:-]{1,64}`）在会话 `messages` 中检查；若同一 `clientMessageId` 已有已完成助手回复，直接通过 SSE 重放 `run_started` → `delta` → `run_finished` 而不再重复扣减模型配额。
- **多轮历史注入**：每轮取当前会话最近 `maxHistoryTurns`（默认 10 轮 = 20 条消息，单条截断至 2,000 字符、总历史上限 12,000 字符）拼装为对话上下文传入根 Agent，子 Agent 仅接收父 Agent 显式传入的 `task` 与可选 `context`（保证上下文最小化与职责隔离）。

### 3.4 MCP 端到端打通设计

1. **玉衡 `mcp-access-service` 统一天权鉴权与天枢 HTTP 权威回退**：
   - 在 `stellar-enclosure-mcp-access-service` 引入 `tianquan-auth-starter`。
   - `McpGatewayIdentityAuthenticator` 支持 `TianquanJwtVerifier`：
     - `SERVICE_ACCESS`（`aud` 含 `yuheng` / `yuheng-mcp` / `stellar-internal`）：构造 `ServiceIdentityPrincipal`（`ServiceTokenContext.TENANT`，授予当前 `server` 所需 `requiredScopes` 并映射至 `serviceScopeBindings`）与免外部审计投递的本地 `VerifiedIdentityVO`。
     - `USER_ACCESS`：构造 `IdentityPrincipal` 并注册本地桥接 `SystemAuthorizationSnapshot`，使 `Rbac3McpAuthorizationAdapter` 在本地完成权限校验，不再访问已下线的 `tianquan-jianshen`。
   - `HttpFallbackDdcSiCatalogClient`：当原 gRPC `DdcSiCatalogClient` 因旧版 Shoubing 不可用抛错或配置启用 HTTP SI 目录时，使用 `TianquanClientCredentialsClient`（`aud=tianshu`）查询 `tianshu-admin-http-stable:18080/api/v1/tianshu/si/resources` 与 `/versions/{no}`，构造 `DdcSiResourceDescriptor`（含确定性 `DdcSiDependencyManifestVO`）供 `McpPublishedBindingLoader.verifyAuthority` 校验。
2. **只读 MCP Server `stellar-platform-readonly` 与确定性发布工具**：
   - 在 `platform-deploy/tools/render_mcp_publication.py` 提供确定性渲染器（附 `tools/tests/test_render_mcp_publication.py`），生成：
     - 天枢 `mcp-publication-approvals.json`（供 `tianshu-admin-stable` 审批并发布 `stellar-platform-readonly` SI MCP 资源）；
     - 玉衡 `mcp-active-catalog.json` 与 `mcp-execution-bindings.json`（映射玉衡 API 目录与天枢 SI 目录、瑶光知识库目录等只读 HTTP GET 操作，`riskLevel=LOW`、`idempotent=true`，`validUntil=2027-12-31T00:00:00Z`）。
3. **天机侧 `TianjiSiMcpToolCallback`（复用 `McpToolAdapter`）**：
   - `TianshuSiCatalogHttpClient` 新增 `resolveMcpServer(tenantId, mcpServerKey)`，读取 `PUBLISHED` 的 `MCP` 资源 `specJson`（`endpoint`、`tools[]`）。
   - 仅注册 `enabled=true`、`riskLevel="LOW"` 的只读工具（`write=false`）；任何非 `LOW` 风险或写操作工具直接跳过并记录审计日志。
   - 底层通过 `agent-flow-starter` 的 `McpToolAdapter` 执行标准 `2025-11-25` MCP JSON-RPC 握手（`initialize` → `notifications/initialized` → `tools/call` → `DELETE` 会话），使用 `HttpClient.Redirect.NEVER`、绝对截止时间（默认 15s 且不超过父运行剩余预算）及 `ScopeAuthority` 租户/主体二次校验。

### 3.5 Agentic Flow（`TianjiSubAgentToolCallback`）与护栏

1. **工具暴露**：
   - `TianshuSiCatalogHttpClient` 解析 `DdcSiAgentSpecBO.subAgentKeys`。
   - 对每个已发布的 `subAgentKey`（在同轮开始时锁定版本号快照 `Map<String, ResolvedSiAgentVO>`），为当前 Agent 注册工具 `call_agent__<sanitizedKey>`，入参 Schema 为 `{"type":"object","properties":{"task":{"type":"string"},"context":{"type":"string"}},"required":["task"]}`。
2. **五大运行时护栏（`DelegationExecutionContext`）**：
   - **深度护栏**：根 Agent `depth = 0`，子 Agent `depth = parent.depth + 1`。当 `nextDepth > properties.getMaxDelegationDepth()`（默认 `2`）时，不抛未捕获异常中断整轮对话，而是记录 `REJECTED` trace 并向父模型返回 `{"status":"REJECTED","code":"DELEGATION_MAX_DEPTH_EXCEEDED","message":"Maximum delegation depth reached; answer with available information."}`，由父 Agent 降级汇总。
   - **环路护栏**：维护不可变调用链集合 `ancestors`（如 `[portal-general-assistant, platform-guide]`）。若 `ancestors.contains(targetAgentKey)`，立即返回 `DELEGATION_CYCLE_DETECTED`。
   - **调用次数与 Token 预算护栏**：整棵调用树共享 `AtomicInteger remainingCalls`（默认 `6`）与 `AtomicLong totalTokensUsed`（默认上限 `32768`）及 `Instant rootDeadline`。耗尽时返回 `DELEGATION_BUDGET_EXCEEDED` 或 `DELEGATION_DEADLINE_EXCEEDED`。
   - **工具集与权限隔离**：子 Agent 仅挂载其自身 SI `specJson` 声明的 `capabilities(RAG)`、`mcpServerKeys` 与 `subAgentKeys`，绝不继承父 Agent 的工具；执行身份沿用同一 `TrustedAgentActor`（不提权）。
   - **版本锁定与可观测**：同轮对话开始时一次性拉取并缓存 `PUBLISHED` Agent 目录快照，确保同一轮内多次委派版本一致；每次子 Agent 执行都在 `AgentLedgerService` 写入独立 `agent_run`（`sessionId = chatId`、`correlationId = parentRunId`），并通过回调实时向根 SSE 流推送 `tool_call_started` / `tool_call_finished` 与 `citation`。

### 3.6 天枢 SI 资产清单（`bizCode=ziwei, namespaceCode=default, envCode=test`）

| Kind | `resourceKey` | 关键配置 |
| --- | --- | --- |
| `PROMPT` | `portal-assistant-system` | 星垣门户通用助手角色指令、结构化回答规范、引用标注规范、边界约束 |
| `SKILL` | `knowledge-citation` | 瑶光知识库检索策略与 `[文档标题]` 引用规范 |
| `SKILL` | `agent-delegation` | 子 Agent 委派决策准则：平台接口/治理问题委派 `platform-guide`，深度运维/架构知识库检索委派 `kb-researcher` |
| `MCP` | `stellar-platform-readonly` | `mcp-server-v2`，`STREAMABLE_HTTP`，暴露平台 OpenAPI 接口目录查询、知识库目录查询、天枢 SI 资源目录查询等只读工具 |
| `AGENT` | `kb-researcher` | `modelKey=gemini-3-8-flash`、`skillKeys=[knowledge-citation]`、`capabilities=[RAG]`、`subAgentKeys=[]` |
| `AGENT` | `platform-guide` | `modelKey=gemini-3-8-flash`、`skillKeys=[agent-delegation]`、`mcpServerKeys=[stellar-platform-readonly]`、`subAgentKeys=[kb-researcher]`（支撑第 2 层委派） |
| `AGENT` | `portal-general-assistant` | `modelKey=gemini-3-8-flash`、`promptKeys=[portal-assistant-system]`、`skillKeys=[knowledge-citation, agent-delegation]`、`mcpServerKeys=[stellar-platform-readonly]`、`subAgentKeys=[platform-guide, kb-researcher]`、`capabilities=[RAG]`、`runtime.maxSteps=12` |

### 3.7 Portal `/agent` 页面改造设计（`portal`）

- **移除旧逻辑**：
  - `portal/src/router.tsx`：删除 `isAgentView` 强制将 `yaoguang` 加入 `effectiveMountedApps` 及 `isAgentYaoguang` 渲染 `/xingyuan/yaoguang/assistant/knowledge` 的逻辑；保留 `canViewAgent`（`portal.page.agent`）权限门控，并为 `<AgentPage key={session.sessionKey} hasSession={hasSession} />` 绑定 `session.sessionKey`，切换身份/租户时自动销毁旧实例与流。
  - `portal/src/pages/AgentPage.tsx`：移除 `AGENT_DEEP_LINKS` 三张跳转卡，遵守“业务页面禁止添加介绍和副标题”规范，直接呈现双栏通用助手工作区。
- **组件与交互（基于 `antd` + `web-shared`）**：
  - 左侧会话栏：新建对话按钮、会话列表（选中切换、内联重命名、气泡确认删除、空态与加载态）。
  - 右侧对话区：
    - 消息列表：用户消息、助手流式消息（支持段落/代码块/列表清晰排版）、可折叠工具与子 Agent 调用轨迹卡片（区分 `RAG` / `MCP` / `SUB_AGENT` 标签、层级深度 `Depth 1/2`、耗时与状态）、知识库引用标签列表（点击可打开瑶光知识库/Wiki 对应路由）。
    - 底部输入栏：`Input.TextArea`（处理中文输入法 `isComposing` 防误触提交，`Enter` 发送、`Shift+Enter` 换行）、发送按钮 / 流式生成期间切换为“停止生成”按钮（触发 `AbortController.abort()` + 调用后端 `/cancel`）。
  - 错误与边界状态：`401` 触发会话刷新/重新登录提示，`403` 显示无权限状态，网络或模型异常显示可重试提示且保留用户输入草稿。
