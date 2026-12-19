# Portal 通用助手、只读 MCP 工具与 Agentic Flow 实施计划（Plan）

| Field | Value |
| --- | --- |
| Document | `docs/egon/plan/2026-12-19-16-55-portal-general-assistant-agentic-flow-plan.md` |
| Implements Spec | [2026-12-19-16-50-portal-general-assistant-agentic-flow-spec.md](../spec/2026-12-19-16-50-portal-general-assistant-agentic-flow-spec.md) |
| Status | `Ready` |
| Created | `2026-12-19 16:55 +09:00` |
| Updated | `2026-12-19 17:41 +09:00` |

---

## 1. 实施顺序与跨仓依赖图

1. **Step 1（已完成并推送 GitOps）**：Phase 0 修复（`yaoguang-web` 503 兜底文案修正、`yuheng-service` MCP Redis `RBucket` 原生 TTL 修复消除 `NOPERM`、`tianshu-observer` 对齐 `tianquan-service` 工作负载绑定）及四类 SI + API Hub + RAG 全链路体检。
2. **Step 2（`yuheng-service` + `platform-deploy`）**：为 `stellar-enclosure-mcp-access-service` 补齐统一天权 JWT（M2M + 用户）鉴权桥接与天枢 HTTP SI 目录回退客户端；在 `platform-deploy/tools/` 新增确定性 MCP 发布产物渲染脚本与单测。
3. **Step 3（`tianji-service` — 会话 + SSE + RAG + MCP + Agentic Flow）**：
   - 扩展 `TianshuSiCatalogHttpClient` 解析 `subAgentKeys` 与 `MCP` 资源规格，分区拼装 `PROMPT` 与 `SKILL`；
   - 实现 `TianjiSiMcpToolCallback`（基于 `agent-flow-starter` `McpToolAdapter`，强制只读 `LOW` 风险过滤）；
   - 实现 `DelegationExecutionContext` 与 `TianjiSubAgentToolCallback`（`call_agent__<key>`，含 `maxDepth=2`、环路检测、调用次数/Token/总时长预算、同轮版本锁定、子工具集隔离、父子 Ledger Run 链）；
   - 实现 `TianjiSiAgentChatRepository`（复用 `tianji_agent.agent_session` `app_name='tianji-si-chat'`）、`TianjiSiAgentChatService`（多轮历史、`clientMessageId` 幂等、SSE 实时流式推送与取消）及 `TianjiSiAgentChatController`（`/api/tianji/v1/agent-runs/chats/**`）；
   - 扩展 `TianjiAgentTianquanSessionBridgeFilter` 支持已订阅 `portal`（`portal.page.agent`）的用户访问对话与目录接口；
   - 完成单元测试、Mock 模型 + WireMock 集成测试（覆盖 RAG、MCP、2 层子 Agent 委派、深度超限、环路拒绝、预算耗尽）及 `./mvnw -B -ntp clean verify`。
4. **Step 4（天枢 SI 资产发布 + 玉衡 MCP 映射发布 + 天权 RBAC3 权限同步）**：
   - 在天枢 `ziwei/default/test` 创建并发布 `portal-assistant-system`（PROMPT）、`knowledge-citation` & `agent-delegation`（SKILL）、`stellar-platform-readonly`（MCP）、`kb-researcher`、`platform-guide`、`portal-general-assistant`（AGENT）；
   - 通过 `render_mcp_publication.py` 生成天枢 MCP 审批清单与玉衡 `yuheng-mcp-publication`（有效期延至 `2027-12-31T00:00:00Z`）；
   - 核对并同步天权中门户角色的 `portal.page.agent` 及天机对话接口授权。
5. **Step 5（`portal`）**：
   - 移除 `router.tsx` 中 `/agent` 强制挂载 `yaoguang` 的逻辑；
   - 新增 `src/api/agentChat.ts`（会话 CRUD + `fetch` ReadableStream SSE 解析器 + 取消控制）；
   - 重写 `src/pages/AgentPage.tsx`（会话侧栏、流式问答、RAG/MCP/子 Agent 嵌套调用折叠卡、知识库引用跳转、停止生成、无介绍副标题）及 Vitest 完整单测（覆盖流式渲染、工具卡、引用、401/403、空态、重试、会话切换竞态与卸载清理）。
6. **Step 6（`platform-deploy` + `ziwei-test` 端到端验收 + `ui-e2e-tests`）**：
   - 推送并滚动更新 `yuheng-mcp-service`、`tianji-agent-api`、`portal-web` 与 MCP ConfigMap；
   - 在 `ziwei-test` 实测问答、RAG 引用、MCP 工具调用、2 层 Agentic Flow 委派、深度限制降级及 Ledger 父子 Run 链；
   - 在 `ui-e2e-tests` 新增独立 Playwright 用例（不触碰工作区已有未提交文件）并验证。

---

## 2. 分步文件清单与验证门禁

### Step 2: `yuheng-service` 统一天权 MCP 鉴权与 SI HTTP 回退 + `platform-deploy` MCP 渲染工具
- **Files (`yuheng-service`)**:
  1. `MODIFY` `stellar-enclosure-mcp-access-service/pom.xml` — 引入 `tianquan-auth-starter`。
  2. `CREATE` `stellar-enclosure-mcp-access-service/src/test/java/top/egon/cola/component/yuheng/mcp/engine/mcp/service/McpTianquanUnifiedAuthTest.java` — RED 单测：验证统一天权 M2M JWT（`SERVICE_ACCESS`）与用户 JWT（`USER_ACCESS`）通过 `McpGatewayIdentityAuthenticator` + `Rbac3McpAuthorizationAdapter`，以及 `HttpFallbackDdcSiCatalogClient` 解析天枢 REST MCP 资源。
  3. `CREATE` `stellar-enclosure-mcp-access-service/src/main/java/top/egon/cola/component/yuheng/mcp/engine/mcp/service/HttpFallbackDdcSiCatalogClient.java` — 基于 `TianquanClientCredentialsClient` 的天枢 SI REST 回退解析器。
  4. `MODIFY` `stellar-enclosure-mcp-access-service/src/main/java/top/egon/cola/component/yuheng/mcp/engine/mcp/service/McpGatewayIdentityAuthenticator.java` — 支持 `TianquanJwtVerifier` 本地验签与桥接快照。
  5. `MODIFY` `stellar-enclosure-mcp-access-service/src/main/java/top/egon/cola/component/yuheng/mcp/engine/mcp/adapter/security/Rbac3McpAuthorizationAdapter.java` — 优先读取统一天权桥接授权快照。
  6. `MODIFY` `stellar-enclosure-mcp-access-service/src/main/java/top/egon/cola/component/yuheng/mcp/engine/mcp/service/McpBoundOperationInvoker.java` — 支持统一天权 M2M `TianquanClientCredentialsClient` 出站 HTTP 工具调用凭证签发与租户头透传。
  7. `MODIFY` `stellar-enclosure-mcp-access-service/src/main/java/top/egon/cola/component/yuheng/mcp/engine/bootstrap/config/McpGatewayEngineConfiguration.java` — 装配可选 `TianquanJwtVerifier`、`TianquanClientCredentialsClient` 与 `HttpFallbackDdcSiCatalogClient`。
- **Validation**: `cd yuheng-service && ./mvnw -B -ntp verify -pl stellar-enclosure-mcp-access-service -am`
- **Files (`platform-deploy`)**:
  1. `CREATE` `tools/tests/test_render_mcp_publication.py` — RED 单测：验证天枢 MCP 审批 JSON、玉衡 active catalog 与 execution bindings 的规范化哈希及 `validUntil` 校验。
  2. `CREATE` `tools/render_mcp_publication.py` — 确定性 MCP 发布配置生成器。
- **Validation**: `python3 -m unittest discover -s platform-deploy/tools/tests -p 'test_render_mcp_publication.py' -v && make -C platform-deploy check-kustomize lint check-links`

### Step 3: `tianji-service` 多轮流式对话、RAG、只读 MCP 与 Agentic Flow 子 Agent 协作
- **Files (`tianji-service`)**:
  1. `CREATE` `stellar-enclosure-tianji-agent-server/src/test/java/top/egon/cola/platform/tianji/agent/server/integration/live/TianjiAgenticFlowAndChatServiceTest.java` — RED 单测与集成测试：覆盖多轮历史注入、`clientMessageId` 幂等、SSE 事件序列、MCP 只读过滤与调用、2 层子 Agent 委派（`portal-general-assistant` → `platform-guide` → `kb-researcher`）、`maxDepth=2` 拒绝降级、A↔B 环路拒绝、子调用预算耗尽、子工具集不继承、父子 Ledger Run 关联。
  2. `MODIFY` `stellar-enclosure-tianji-agent-server/src/main/java/top/egon/cola/platform/tianji/agent/server/integration/live/TianjiIntegratedRuntimeProperties.java` — 增加 `mcpBaseUrl`、`mcpTimeout`、`maxDelegationDepth`（默认 2）、`maxDelegationsPerTurn`（默认 6）、`maxTotalTokensPerTurn`（默认 32768）、`maxHistoryTurns`（默认 10）、`defaultChatAgentKey`（`portal-general-assistant`）。
  3. `MODIFY` `stellar-enclosure-tianji-agent-server/src/main/java/top/egon/cola/platform/tianji/agent/server/integration/live/TianshuSiCatalogHttpClient.java` — 解析 `subAgentKeys`、分区拼装 Prompt/Skill、新增 `resolveMcpServer` 解析已发布 SI MCP 工具列表。
  4. `CREATE` `stellar-enclosure-tianji-agent-server/src/main/java/top/egon/cola/platform/tianji/agent/server/integration/live/TianjiAgentToolTraceVO.java` — 统一工具调用轨迹与 SSE 事件观察回调接口（区分 `RAG` / `MCP` / `SUB_AGENT`、父子 `runId`、`depth`、嵌套子调用）。
  5. `CREATE` `stellar-enclosure-tianji-agent-server/src/main/java/top/egon/cola/platform/tianji/agent/server/integration/live/TianjiSiMcpToolCallback.java` — 封装 `agent-flow-starter` `McpToolAdapter`，执行只读校验、HTTP Streamable MCP JSON-RPC 交换与轨迹上报。
  6. `CREATE` `stellar-enclosure-tianji-agent-server/src/main/java/top/egon/cola/platform/tianji/agent/server/integration/live/TianjiDelegationExecutionContext.java` — 同轮版本快照锁定、深度/环路/次数/Token/截止时间五大护栏状态机。
  7. `CREATE` `stellar-enclosure-tianji-agent-server/src/main/java/top/egon/cola/platform/tianji/agent/server/integration/live/TianjiSubAgentToolCallback.java` — `call_agent__<agentKey>` 工具回调，在独立工具集与同一 `TrustedAgentActor` 下递归调用子 Agent 并汇总回答与引用。
  8. `MODIFY` `stellar-enclosure-tianji-agent-server/src/main/java/top/egon/cola/platform/tianji/agent/server/integration/live/YaoguangRagToolCallback.java` — 新增 9 参数构造器实时发射 RAG 工具轨迹与引用事件，保留原 5 参数构造器兼容。
  9. `MODIFY` `stellar-enclosure-tianji-agent-server/src/main/java/top/egon/cola/platform/tianji/agent/server/integration/live/TianjiSiAgentFlowExecutionService.java` — 接入 `TianjiSiMcpToolCallback`、`TianjiSubAgentToolCallback`、流式/增量事件回调、多轮历史消息与父子 Ledger `correlationId` 关联，同时保持原 `execute(...)` 同步契约 100% 向后兼容（Flowable 桥接零破坏）。
  10. `CREATE` `stellar-enclosure-tianji-agent-server/src/main/java/top/egon/cola/platform/tianji/agent/server/integration/live/TianjiSiAgentChatRepository.java` — 基于 `JdbcTemplate` 复用 `tianji_agent.agent_session`（`app_name='tianji-si-chat'`）持久化会话元数据与消息历史。
  11. `CREATE` `stellar-enclosure-tianji-agent-server/src/main/java/top/egon/cola/platform/tianji/agent/server/integration/live/TianjiSiAgentChatService.java` — 会话 CRUD、`clientMessageId` 幂等、活跃流取消注册表、请求线程同步 UTF-8 SSE 流写出（对齐 `AgentRunSseController` 保持 `TianjiAgentTianquanSessionBridgeFilter` 安全与 DataScope 上下文有效）。
  12. `MODIFY` `stellar-enclosure-tianji-agent-server/src/main/java/top/egon/cola/platform/tianji/agent/server/security/TianjiAgentPermissions.java` — 新增 `tianji.api.agent.chatCreate|chatList|chatGet|chatUpdate|chatDelete|chatSendMessage|chatCancelRun` 资源键与中英文 `@PermissionMessage`。
  13. `MODIFY` `stellar-enclosure-tianji-agent-server/src/main/java/top/egon/cola/platform/tianji/agent/server/api/AgentApiErrors.java` — 将 Jakarta Validation `MethodArgumentNotValidException` / `ConstraintViolationException` 统一映射为 `400 TIANJI_INVALID_COMMAND`。
  14. `CREATE` `stellar-enclosure-tianji-agent-server/src/main/java/top/egon/cola/platform/tianji/agent/server/api/TianjiSiAgentChatController.java` — 暴露 7 个 REST/SSE 端点，配置 `@TianquanDataScope(menu="portal.page.agent", fallbackMenus={"tianji.page.runs","tianji.page.dashboard"})`。
  15. `MODIFY` `stellar-enclosure-tianji-agent-server/src/main/java/top/egon/cola/platform/tianji/agent/server/api/TianjiSiAgentExecutionController.java` — 为 `/catalog/si-agents` 与 `/catalog/knowledge-bases` 补充 `"portal.page.agent"` DataScope 回退菜单。
  16. `MODIFY` `stellar-enclosure-tianji-agent-server/src/main/java/top/egon/cola/platform/tianji/agent/server/security/tianquan/TianjiAgentTianquanSessionBridgeFilter.java` + `TianjiAgentTianquanSessionBridgeFilterTest.java` — 允许订阅 `portal` 的门户用户访问 `/api/tianji/v1/agent-runs/chats/**` 与 `/catalog/**`。
  17. `MODIFY` `stellar-enclosure-tianji-agent-server/src/main/java/top/egon/cola/platform/tianji/agent/server/integration/live/TianjiIntegratedRuntimeConfiguration.java` — 注册 MCP/Chat 相关 Bean。
- **Validation**: `cd tianji-service && ./mvnw -B -ntp clean verify -pl :stellar-enclosure-tianji-agent-server -am -Ppermission-producer -Dpermission.commit=0000000000000000000000000000000000000000 -Dpermission.buildId=local && ./mvnw -B -ntp verify`

### Step 4: Portal `/agent` 通用助手页面替换
- **Files (`portal`)**:
  1. `MODIFY` `src/pages/AgentPage.test.tsx` & `MODIFY` `src/app/router.test.tsx`（如有） — RED 单测：断言不再渲染三张跳转卡、不再强制挂载 `yaoguang` 子应用；覆盖会话列表、SSE 流式回答、RAG/MCP/子 Agent 嵌套调用卡片、知识库引用、停止生成、401/403/错误重试及身份切换清理。
  2. `CREATE` `src/api/agentChat.ts` — 封装 `/tianji/api/tianji/v1/agent-runs/chats` REST 与 `fetch` ReadableStream SSE 客户端（复用 `portalAuth.ensureFreshAccessToken`）。
  3. `MODIFY` `src/pages/AgentPage.tsx` + `MODIFY` `src/app/portal.css`（按需补充紧凑对话布局样式，不仿制 antd 控件） — 实现无副标题/无介绍横幅的星垣通用助手对话工作区。
  4. `MODIFY` `src/app/router.tsx` — 移除 `isAgentYaoguang` 与强制挂载 `yaoguang` 逻辑，为 `<AgentPage key={session.sessionKey} ... />` 绑定身份生命周期。
- **Validation**: `cd portal && npm run lint && npm run typecheck && npm test && npm run build`

### Step 5: `ziwei-test` 发布、SI/MCP/权限配置与端到端 / Playwright 验收
- 部署新镜像至 `ziwei-test`，发布 7 个天枢 SI 资产与玉衡 MCP 映射绑定，执行线上全场景实测（普通问答、RAG 引用、MCP 工具调用、2 层 Agentic Flow 委派、Ledger 父子链核验）并在 `ui-e2e-tests` 补充 Playwright 回归测试。
