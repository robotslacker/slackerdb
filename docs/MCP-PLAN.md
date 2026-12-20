# MCP 可用性改进计划

在 master 上进行（2026-12-19 开始）。

## 1. 目标

让 MCP 客户端（Claude Desktop / Claude Code、Cursor 等）连上 dbserver 之后，agent 能**真正用上**这个库：
优先调用已注册的数据服务，其次再自己写 SQL；管理员能把自己的工具绑定到真实的查询上。

## 2. 范围与决定

| 项 | 决定 |
|---|---|
| 安全能力 | **完全不考虑**（用户决定，2026-12-19）：不做认证、`Origin` 校验、只读开关、工具注解（`readOnlyHint` 等）。管理端口无认证、`run_sql` 可读写、可读服务器文件，均维持现状 |
| `run_sql` 行数 | 默认上限 1000 行（用户决定，2026-12-19）：配置 `mcp_max_rows`（0 = 不限），调用方 `max_rows` 可改，`0` 取全部 |
| 服务参数类型与说明 | 加（用户决定，2026-12-19）：参数声明可带 `type`、`description` |
| 数据服务怎么调用 | **进程内调用**，与 `/api/<版本>/<名字>` 走同一条执行路径（参数替换、缓存、filter、并发闸门、超时），不经 HTTP 回环 |
| 测试客户端 | 端到端测试用官方 MCP Java SDK 作为 test 依赖；本机没有 Node，Python 是 3.9（官方 Python SDK 要 3.10+） |

## 3. 现状问题

2026-12-19 起一个 dbserver，按客户端的请求顺序逐条验证过的：

1. **agent 调不了数据服务。** `instructions` 让 agent "先 `list_services`、优先用服务"，但没有任何工具能调用服务；
   `list_services` 的提示是"用 HTTP API 调用"，而 MCP 客户端没有 HTTP 工具。服务的 SQL 又刻意不下发，
   agent 只能退回 `run_sql` 自己写。
2. **`list_services` 漏掉必填参数。** 它只列出有默认值的参数（`DBServiceDefinition.parameter`），
   SQL 里没有默认值的 `${x}` 不出现，agent 不知道要传。
3. **自定义工具只会回显。** `/mcp/registerMCPTool` 和 dbDesk 的 MCP 页注册的工具调用时只回显入参；
   只有 `mcp_config` 里的条目能绑定，而且只能绑定到 7 个内置工具。
4. **工具执行出错走协议错误。** SQL 出错时异常一路抛到 `handleMcpPost`，返回 JSON-RPC `-32603 Internal error`，
   服务器按 ERROR 打堆栈。规范要求工具执行错误放在结果里（`isError: true`），模型才能看到原因、改了再试。
5. **`ping` 被拒绝。** 对协商了 2025-06-18 等旧版本的客户端也返回 `-32601`，而这些版本里 `ping` 是必须应答的。
6. **通知有回包。** `notifications/initialized` 得到 HTTP 200 和一个没有 `id` 的 JSON-RPC "响应"；
   规范要求通知回 `202`、无正文。
7. **"MCP 服务"不属于 MCP。** `/mcp/registerMCPService` 等注册的内容只供 `/aichat` WebSocket 使用，
   MCP 客户端看不到；第 09 章却把它们写在 MCP 下。`/aichat` 的部分 LLM 后端仍返回 "not yet implemented"。
8. **资源只能是静态文本**；第 09 章大半篇幅是回显桩工具的管理接口参考，缺少"接上客户端之后 agent 能做什么"。
9. **没有用真实客户端的测试。** 现有 37 个测试都是手写 HTTP 请求，第 5、6 条因此没被发现。

## 4. 第一步：可用

### 4.1 工具错误放进结果

- SQL 错误、服务执行失败、缺参数等**执行期**错误：`tools/call` 正常返回，`isError: true`，`content` 里是错误文本，
  `structuredContent` 里有 `error`。服务器日志降为 WARN、不打堆栈。
- **请求本身**的问题（未知工具、参数类型不对）仍是 JSON-RPC `-32602`。

### 4.2 协议细节

- `ping`：旧代请求（不带 `_meta.protocolVersion`）应答 `{}`；新代仍按 2026-07-28 回"已移除"。
- 通知（没有 `id` 的消息）：回 `202 Accepted`、无正文，不再回 JSON-RPC 对象。

### 4.3 数据服务的进程内调用

- `APIService.handleSqlQuery` 只用到 `Context` 的少数几处（取参数、请求头，设两个属性，写 JSON 或字节）。
  抽一个很小的请求/响应接口，HTTP 路由包一层 Javalin 适配，MCP 用自己的实现；执行逻辑不复制。
- 新增 `APIService.callService(name, version, arguments, options)`：
  - `version` 省略时取该名字下最高的版本（按版本号比较）；同名同版本只有 GET 或 POST 之一，MCP 不区分；
  - `options`：`bypassCache`（相当于请求头 `snapshotLimit: 0`）、`maxExecutionTime`；
  - 返回列名、行、`row_count`、`cached`、`timestamp`；非查询语句返回 `affected_rows`；失败返回错误文本。
- 数据服务历史（`data_service_history`）照常记录 MCP 发起的调用，客户端标记为 `mcp`。

### 4.4 服务作为工具

- **每个已注册的服务自动成为一个工具**：
  - 名字 `svc_<服务名>_<版本>`，不符合 `[A-Za-z0-9_.-]` 的字符换成 `_`，超过 128 个字符截断；与其他工具撞名时跳过并告警；
  - `description` 用服务描述，并说明这是哪个服务、哪个版本、结果可能来自缓存；
  - `inputSchema` 由 SQL 里的全部 `${参数}` 生成：类型 `string`，有默认值的写进 `default`，没有的列入 `required`；
    另有可选的 `bypass_cache`；
  - 服务注册、注销、加载后，`tools/list` 随之变化（列表的 `ttlMs` 保持较短）。
- 新增内置工具 **`call_service`**（`name`、可选 `version`、`parameters` 对象、可选 `bypass_cache`），
  给服务很多、或客户端不重新拉工具列表的情况用。
- 配置项 `mcp_service_tools`：`all`（默认）或 `none`。`none` 时只有 `call_service`，适合服务数量很多的库。
- `list_services` 与资源 `slackerdb://services`：参数列出全部占位符并标出是否必填，每条给出对应的工具名，
  提示改为"调用该工具或 `call_service`"。服务的 SQL 仍不下发。
- `instructions` 相应改写。

### 4.5 自定义工具绑定到服务

- `handler` 新增 `service:<服务名>` 与 `service:<服务名>@<版本>`（不写版本＝调用时取最高版本）。
  不写 `inputSchema` 时由服务生成；写了就用写的（可以给参数加说明），调用时按服务校验必填参数。
- `/mcp/registerMCPTool`、`/mcp/loadMCPTool` 接受 `handler`（`builtin:*`、`service:*`）；
  `saveMCPTool` / `dumpMCPTool` 原样写回。服务不存在时注册失败（`retCode = -1`）；配置加载时跳过并告警，
  服务之后才注册的情况在调用时报错（`isError`）。
- 无 `handler` 的回显桩保留（兼容旧配置），描述里继续自注"只会回显"。

### 4.6 dbDesk 的 MCP 页

- 工具表单增加"实现"：回显（仅用于连通性测试）、内置工具（下拉）、数据服务（下拉，可选版本）。
  选数据服务时 `inputSchema` 可留空。
- 工具列表显示每个工具绑定到什么。
- 页面上给出客户端配置片段（端点 `http://<主机>:<管理端口>/mcp`、传输 Streamable HTTP）。

### 4.7 测试

- dbserver：4.1–4.5 各自的用例（错误进结果、ping/通知、`callService` 的缓存与 filter 与 HTTP 一致、
  服务工具的 schema 与必填参数、撞名、`mcp_service_tools=none`、`service:` 绑定的保存与重载）。
- **端到端**：用官方 MCP Java SDK 的客户端连 `/mcp`，走 `initialize` → `tools/list` → 调服务工具 →
  `call_service` → 一个出错的 `run_sql`（确认 `isError`）→ `ping`。
- dbDesk：MCP 页的浏览器测试补"绑定到数据服务"的流程。

### 4.8 文档

- 第 09 章：工具表加入 `call_service` 与服务工具，说明 `mcp_service_tools`、`service:` handler、错误怎么返回；
  "接入 MCP 客户端"补 Claude Code / Claude Desktop 的配置写法。
- 第 16 章 dbDesk：MCP 页（若没有这一节就补上），配截图。

## 5. 第二步：整理

1. "MCP 服务"与 `/aichat`：移出第 09 章，或并入数据服务（它们描述的其实就是数据服务的调用方式）；
   未实现的 LLM 后端要么实现、要么去掉。
2. 第 09 章按"接上客户端 → agent 能做什么 → 怎么扩展"重排，管理接口参考放到最后。
3. 资源：考虑让资源绑定到服务（读资源＝调用服务），替代静态文本。

决定（2026-12-19）：

- **`/aichat` 改用数据服务。** 交给模型的服务清单就是 `APIService.describeRegisteredServices`（名字、版本、说明、参数的
  类型/说明/默认值/是否必填），选中后进程内 `APIService.callService` 调用，与 `/api` 同一段执行逻辑。代码从 `McpServer`
  移到 `AiChatService`。"MCP 服务"注册表（`registerMCPService`、`unregisterMCPService`、`loadMCPService`、`saveMCPService`、
  `dumpMCPService`）、`mcp_config` 里的 `services` 部分、dbDesk MCP 页的"服务"标签页全部删除。
- **大模型后端只留 OpenAI 兼容接口**：`openai`（https，DeepSeek 等也走它，必须有 `mcp_llm_key`）与 `ollama`（http）。
  `mcp_llm_server` 写错时启动失败。
- **文档**：`/aichat` 移到第 08 章数据服务（`[[data-service-aichat]]`）；第 09 章按"接上客户端 → agent 能做什么 → 扩展 →
  协议细节 → 管理接口参考"重排。
- **资源绑定服务：不做。** 资源保持静态；需要参数的查询就是数据服务，已经是工具。

## 6. 已定（原待定项）

- **`run_sql` 默认上限**：不带 `max_rows` 时最多 `mcp_max_rows` 行（默认 1000，`0` = 不限），超出时 `truncated=true`；
  `max_rows` 为 `0` 或负数取全部。工具描述与 instructions 里写明当前上限。
- **服务参数类型与说明**：参数声明 `{"name","type","description","defaultValue"}`。`type` 为
  `string`/`integer`/`number`/`boolean`/`date`；每次调用（HTTP 与 MCP）都按类型检查传入值，不符返回
  `retCode=-1`（MCP 为 `isError`）；默认值不符或类型不认识时注册拒绝、文件加载告警。没有默认值的参数也写回保存文件。
  MCP `inputSchema` 用声明的类型（`date` → `string` + `format: date`）与说明；`list_services` 带 `type`、`description`。
  dbDesk 数据服务页读写这两个字段。

## 7. 进度

| 项 | 状态 |
|---|---|
| 计划 | 本文档 |
| 4.1 工具错误进结果（`isError`） | 完成：`McpServer.callTool`；参数错误仍是 `-32602` |
| 4.2 旧版本 `ping`、通知 202 | 完成 |
| 4.3 进程内调用服务 | 完成：`ServiceExchange` + `APIService.callService`；`API_HISTORY` 记一行，`ClientIP=mcp` |
| 4.4 服务工具、`call_service`、`mcp_service_tools`、`list_services` 必填参数 | 完成；工具名冲突时只留第一个 |
| 4.5 `handler: service:` | 完成：配置文件宽松（服务可后注册），管理接口严格；save/dump 写回；`tools/list` 的 `_meta` 带 kind/handler |
| 4.6 dbDesk MCP 页 | 完成：来源/实现两列、实现方式选择、客户端配置片段、内置工具不能注销的提示；操作后的状态不再被条数盖掉 |
| 4.7 测试 | 完成：`McpServiceToolsTest`(14)、`McpServiceToolsConfigTest`(3)、`McpSdkClientTest`(2，官方 Java SDK 2.2.1，旧握手与 2026-07-28 各一)、dbDesk `McpViewTest` |
| 4.8 文档 | 完成：ch.09（协议面、`call_service`、数据服务工具、`service:` 绑定、registerMCPTool）、ch.16 MCP 小节与 3 张截图、ch.02 `mcp_service_tools` |
| 6 节两项 | 完成：`mcp_max_rows`；参数 `type`/`description`（APIService、MCP schema、dbDesk、ch.02/08/09） |
| 第二步 1：`/aichat` 改用数据服务 | 完成：`AiChatService`；删除 MCP 服务注册表与 5 个接口、dbDesk"服务"标签页；`AiChatServiceTest`(6，本地假 OpenAI 兼容服务) |
| 第二步 2：第 09 章重排 | 完成：ch.09 重排，`/aichat` 移到 ch.08，ch.02/conf 写明后端与启动校验，ch.16 改写 |
| 第二步 3：资源绑定服务 | 不做 |
