# 服务端配合契约（批次 1 冻结稿）

> 用途：控制台动工前要冻结的**服务端配合契约**。控制台按它写 `access` 层，服务端按它实现，两边并行、互不阻塞。
> 配套：[javagui-architecture-coordination.md](javagui-architecture-coordination.md)（为什么这么分工）、[javagui-platform-plan-v3.md](javagui-platform-plan-v3.md)（总体方案）、[javagui-baseline-0.2.2.md](javagui-baseline-0.2.2.md)（基线复核）。
> 状态：**已实施并通过回归**（见 §11）；冻结后只允许"只增不改"。

---

## 0. 账目：服务端配合到底多少

| 桶 | 内容 | 人日 | 是否已含在控制台预算 |
|---|---|---|---|
| **A（已计）** | 调度器写接口（28）+ `dbserver` 管理面修复（5，**脱敏已裁**）+ WS `fetch` 列类型（4） | **37** | 已含（控制台合计 **293**） |
| **B（新增）** | 契约与夹具(2)、`dbserver` 能力与会话(3)、`plugin-scheduler` 自描述(4)、`dbproxy` 自身状态(3)、`dbcli` 对齐(2)、`common` 契约(3) | **17** | 单列 |
| — | 后续可选 | ≈10 | 单列 |

**服务端侧总计 ≈54 人日**：桶 A 37（已含）+ 桶 B 17（单列）。

**`scheduler` 在配合里吗？在，分两处**：写接口 28 人日 → 桶 A；自描述、三态显式化、`lostSchedules`、优雅降级 4 人日 → 桶 B。

**脱敏：不做**（已裁）。内部工具、无鉴权、本机访问；能打到 `port_x` 的人本来就能直接跑 SQL，脱敏无真实收益。落地方式：

- 服务端**不为 UI 脱敏**（不加工作项）；
- 控制台**不展示**敏感字段（`/status` 里的 `mcpLlmKey` 等）、不写日志 —— 一行纪律，不是工作项；
- **已有行为按需求方裁决放宽**：调度器 `variables` 接口原返回 `******`，现返回**原值**（该接口目前没有实际消费方，可做破坏性更改）。

---

## 1. 契约的组织方式

```
docs/contract/                 ← 冻结的契约夹具（响应样例）
├─ capabilities.dbserver.json  ├─ capabilities.scheduler.json
├─ status.sessions.json        ├─ error.envelope.json
├─ scheduler.task-list.json    ├─ scheduler.lost.json
├─ proxy.status.json           └─ profiles.json
```

| 使用方 | 用法 |
|---|---|
| 服务端 | 每个端点写契约测试**读夹具**，断言"返回结构包含夹具里的所有字段与类型"（允许多字段） |
| 控制台 `access` 层 | 先用 **stub HTTP server 返回夹具 JSON** 写完整解析与错误映射测试；服务端上线后，把 stub 换成真实服务端跑同一批断言 |
| CI | 夹具**字段集合**做 diff：字段消失即构建失败（守住"只增不改"） |

---

## 2. `common` 契约（3 人日）

### C-1 `InstanceDescriptor`（发现、状态、实例树共用）

```java
public record InstanceDescriptor(
    Kind kind, String name, String alias, String host,
    int port, int portX, String database, AccessMode accessMode,
    String state, String version, long seq, long timestamp) {}
```

`portX = -1` 表示管理口关闭；`kind ∈ {SERVER, PROXY}`。

### C-2 发现公告升 `sd=2`（只增字段，兼容 `sd=1`）

| 新字段 | 含义 | `sd=1` 缺省 |
|---|---|---|
| `role` | `"server"` / `"proxy"` | `"server"` |
| `accessMode` | `READ_ONLY` / `READ_WRITE` | `null` |
| `data` | 数据库名 | 取 `name` |

解析同时接受 1/2，未知字段忽略（现有解析已是"缺字段给默认值"）。

### C-3 错误信封 + `apiVersion`

```json
{ "retCode": -1, "retMsg": "human readable",
  "errorClass": "VALIDATION|NOT_FOUND|CONFLICT|SQL|INTERNAL|UNAVAILABLE", "detail": null }
```

`ApiVersion.MANAGEMENT = 1`（`common/.../common/api/ApiVersion.java`）。兼容策略：业务错误继续用 `HTTP 200 + retCode`（老客户端依赖），但**必须**带 `errorClass`；传输层错误用正确的 4xx/5xx + 同一信封。

### C-4 `profiles.json`（`dbcli` 与控制台共用）

```json
{ "version": 1, "defaultProfile": "local",
  "profiles": [ { "name":"local", "kind":"server", "host":"127.0.0.1", "port":4309,
                  "portX":8080, "database":"db1", "user":"", "options":{} } ] }
```

位置：`~/.slackerdb/profiles.json`。服务端无鉴权，口令不落盘。

> **实施状态（2026-10-22）**：已落地在 `common`（`ConnectionProfile` / `ProfileStore`，含原子写、旧 `connections.json` 迁移、坏文件降级），
> 控制台（`ConnectionStore`）与 `dbcli`（`--connect-profile`）共用同一份文件。

### C-5 一致性夹具（test-jar）

`common` 发布 test-jar，含四组用例（TSV）：`type-names`、`null-rendering`、`statement-splitting`、`csv-escaping`。`dbcli` 与 `console` 的测试都读它 —— 不共享生产代码，但行为不许漂移。

> **实施状态**：`common` 已发 test-jar（`consistency/type-names.tsv`、`consistency/statement-splitting.tsv`），
> `dbcli` 与控制台各有一条 `ConsistencyTest` 读同一份夹具；它上线第一次就抓到一处漂移（未登记类型的回退名大小写），已修。

---

## 3. `dbserver` 契约（新增 3 人日；另 6 人日见桶 A）

> 脱敏不做：`/status` 里的 `mcpLlmKey` 等字段照旧返回，由控制台选择不展示。

### S-1 `GET /capabilities`

```json
{
  "apiVersion": 1,
  "server": { "name": "db1", "version": "0.2.2", "pid": 12345 },
  "ports": { "pg": 4309, "management": 8080, "managementEnabled": true },
  "accessMode": "READ_WRITE",
  "features": { "dataService": true, "mcp": true, "plugins": true, "sqlRepl": true,
                "sqlHistory": false, "apiHistory": true, "copyOut": true },
  "plugins": [ { "id": "plugin-scheduler", "state": "STARTED",
                 "contributes": { "routePrefix": "/scheduler", "contractVersion": 1,
                                  "capabilities": { "etl": true, "hopReady": false } } } ],
  "discovery": { "sd": 2, "advertised": true },
  "contracts": { "managementApi": 1, "mcp": "2026-07-28" }
}
```

要求：**便宜**（只读启动期快照与插件注册表；不查库、不扫会话、不算 CPU）；无鉴权、无副作用、任何时候 200；插件装载/卸载后失效缓存。

### S-2 会话可辨识（`/status` 增量）

`sessions[]` 每项新增 `type`（当前恒 `"pgwire"`）、`applicationName`、`database`。
`applicationName` 来源：**优先** `SET application_name`（pgjdbc 系驱动在握手后用这条语句上报；服务端在 Parse/Query/Execute 三处、SQL 替换之前截留），**回退**握手参数 `application_name`（libpq/psql 走这条）。约定值：`slackerdb-console/<ver>`、`slackerdb-dbcli/<ver>`。

### S-3 `GET /health`（轻量存活）

```json
{ "status": "UP", "database": "UP", "management": "UP", "instanceState": "RUNNING", "ts": 1700000000 }
```

供启动器与控制台每 2 秒轮询；**不得**触发 `/status` 那套重逻辑。

### S-4 `POST /sessions/{id}/kill`

成功 `200 {"killed":true,"sessionId":"..."}`；未找到 `404 {retCode:404, retMsg, errorClass:"NOT_FOUND"}`。内部走与 TCP `KILL SESSION` **同一条** `dbInstance.killSession(...)` 路径。

### S-5 插件配置只读（**可选**，不脱敏）

`GET /plugin/{id}/config` → 插件属性原样返回。原用途（判断 HOP 是否配置）已被 `J-1` 的 `hop.ready` 覆盖 → 移到 wave 4，不计入桶 B。

### S-6 备份资源化（**桶 A**，此处只固定形状）

```
GET    /backups            → [ { "name":"b1.db", "size":123, "createdAt":"..." } ]
GET    /backups/{name}     → 二进制下载
DELETE /backups/{name}     → 204
POST   /backup {backupTag} → 既有行为不变
```

`restore` 本期不做（需要停库/重启语义，独立议题）。

---

## 4. `plugin-scheduler` 契约（新增 4 人日；写接口 28 人日见桶 A）

### J-1 `GET /scheduler/capabilities`

```json
{
  "contractVersion": 1,
  "features": { "runCrud": true, "taskCrud": false, "templateRead": true,
                "templates": false, "globalHistory": false, "sqlTask": false, "zipImport": false },
  "quartz": { "started": true, "threads": 10, "jobCount": 7 },
  "home": "D:/slackerdb/data/scheduler",
  "projectHome": "D:/slackerdb/data/scheduler/projects",
  "hop": { "ready": false, "reasons": ["hop.runScript 未配置（HOP 类型任务无法执行）"] },
  "limits": { "logTailMax": 10000 }
}
```

要求：

- `features` 是**降级开关**，**必须如实**（`taskCrud=false` 表示任务写接口还没有；`templateRead` 与 `templates` 分开表示"只读"与"能写"）；
- `hop.ready/reasons` 由插件自己判定（它最懂规则：`runScript` 存在且可执行、`javaHome` 有效、`default/` 父项目存在）—— 这就是"体检向导下沉"，比 GUI 读文件或做向导都便宜，`dbcli` 也能复用；
- 便宜：不扫全量触发器。

### J-2 三态显式化（`task/list` 增量）

```json
"states": { "definition": "ENABLED|DISABLED",
            "trigger": "NORMAL|PAUSED|NONE|BLOCKED",
            "runtime": "IDLE|RUNNING|QUEUED" }
```

旧字段全部保留（只增不改）。三态来源不同、丢失条件也不同（重启只丢后两者），客户端只认 `states`。

### J-3 `GET /scheduler/state/lost`

```json
{ "lostSchedules": [ { "runId": "...", "runStatus": "STOPPED", "taskName": "load_dim",
                       "taskRunPolicy": "CRONTAB", "taskGroup": "dim", "taskStartupOrder": 10 } ] }
```

定义：**DB 里存在且启用、但 Quartz 里未登记**的任务。这是"重启后一键恢复"横幅的**权威源**，不让客户端 diff 两个端点自己推断。

### J-4 管理端口缺失时的优雅降级

`port_x` 关闭时插件拿到的 Javalin 为 null → 显式失败并给可操作提示（"set port_x in dbserver.conf and restart"），**不影响服务端启动**，不再 NPE。

### J-5 桶 A 的写接口（已在 P4，形状在此固定）

| 端点 | 要点 |
|---|---|
| `POST/PUT/DELETE/PATCH /scheduler/run/{runId}/task[/{taskName}]` | 任务增/改/删/启停 |
| `PUT /scheduler/run/{runId}` | 更新 `configJson` / 变量 |
| `GET/POST/DELETE /scheduler/project/{type}` | 模板读取 / 上传（zip）/ 删除 |
| `GET /scheduler/history` | 全局历史，支持 `runId/taskName/from/to/page/size` |
| `GET /scheduler/status` | 返回**真实** Quartz 状态（替换硬编码常量） |
| `POST /scheduler/start` | `threadCount` 真正生效（或文档与响应里删除该参数） |
| `GET …/log` | 按执行批次切分（`execution=<n>`） |

---

## 5. `dbproxy` 契约（新增 3 人日）

### P-1 `GET /capabilities`（与 S-1 同一信封）

```json
{ "apiVersion": 1, "proxy": { "version": "0.2.2", "pid": 23456 },
  "ports": { "pg": 4409, "management": 8081, "managementEnabled": true },
  "managementForwarding": { "enabled": true, "prefixMode": "alias" },
  "discovery": { "sd": 2, "advertised": false },
  "contracts": { "managementApi": 1 } }
```

### P-2 `GET /status`（代理**自身**状态）

```json
{ "role": "proxy", "version": "0.2.2", "uptimeSeconds": 120,
  "managementPort": 8081, "pgPort": 4409,
  "backends": [ { "alias": "db1", "target": "http://10.0.0.5:8080/api", "state": "UNKNOWN" } ],
  "backendCount": 1 }
```

**实现约束**：必须在 `/*` 通配转发**之前**注册，否则被吞掉（有测试锁住）。后端健康目前未采集 → `state` 恒 `UNKNOWN`，UI 不得画假绿灯。

### P-3 多播公告（wave 4，+0.5 人日）

`dbproxy` 也发 `HELLO/BYE`，`role="proxy"`。当前只有 dbserver 发，平台无法自动发现代理。

---

## 6. `dbcli` 契约（新增 2 人日，**不改实现**）

> **实施状态（2026-10-22）**：L-1 已做（连接追加 `ApplicationName=slackerdb-dbcli/<ver>`）；L-3 已做（读 C-5 夹具）。
> **L-2 记为偏差**：`--profile` 在 dbcli 里**已经被"启动前执行的 profile 脚本"占用**（可重复），
> 再拿它做连接配置会破坏既有用法；实现为 `--connect-profile <name>`（读 C-4 的 `profiles.json`，
> 优先级 `--logon` > `--connect-profile` > 环境变量）。

| # | 项 | 说明 |
|---|---|---|
| L-1 | 连接时设 `application_name=slackerdb-dbcli/<ver>` | 配合 S-2，会话列表可辨识来源 |
| L-2 | `--profile <name>` 读写 `profiles.json`（与 C-4 同格式） | 不改变既有连接串语法 |
| L-3 | 消费 C-5 一致性夹具 | 把它已是基准的规则固化成测试，防漂移 |

> **不改** `sql/`、`engine/`、`job/`、`ssh/` 的实现（`dbcli` 有自己的并行工作流）。

---

## 7. 实施波次与依赖

| 波次 | 内容 | 人日 | 解锁 | 依赖 |
|---|---|---|---|---|
| **W0** | 契约评审通过 + `docs/contract/*.json` 夹具 + 两侧契约测试骨架 | 2 | 两边并行开工 | 无 |
| **W1** | `common` C-1/C-3；`dbserver` S-1/S-3；`scheduler` J-1/J-4 | 5 | 能力探测与菜单开关 | W0 |
| **W2** | `dbserver` S-2/S-4；`scheduler` J-2/J-3 | 4 | 会话面板、三态 UI、一键恢复 | W1 |
| **W3** | 桶 A（P4） | 37 | 控制台 M2（ETL 写操作） | W1 |
| **W4** | `dbproxy` P-1/P-2/P-3；`dbcli` L-1..L-3；`common` C-2/C-4/C-5 | 10 | 代理管理、CLI 对齐、发现升级 | W1 |

**W1 + W2 = 9 人日**是控制台 M1 的最小前置 —— **已全部完成**（见 §11）。

---

## 8. 验收标准（都在服务端侧模块里）

| 契约 | 验收 |
|---|---|
| S-1 | 起服务 → 含 `apiVersion/features/plugins`；`port_x` 关闭时该端口不存在但服务正常；装调度器插件后出现 `contributes.etl` |
| S-2 | 客户端 `SET application_name='x'` → `/status.sessions[i].applicationName == "x"`，且 `type=="pgwire"` |
| S-3 | `/health` 在 DB 可用/不可用下分别 `UP`/`DEGRADED`，且毫秒级 |
| S-4 | 杀掉存在的会话返回 200；未知 id 返回 404 信封（含 `errorClass`） |
| J-1 | 未配置 HOP → `hop.ready=false` 且 `reasons` 非空；`taskCrud=false` 如实声明 |
| J-2 | 同一任务在"定义启用 + 触发器暂停 + 正在运行"时 `states = ENABLED/PAUSED/RUNNING` |
| J-3 | 重启后 `lostSchedules` 列出被降级的任务 |
| J-4 | `port_x=-1` 启动 → 服务端正常起、插件记 warn 并停止，无 NPE |
| P-2 | 代理 `/status` 返回自身状态而不被转发（与后端 `/status` 内容不同） |

---

## 9. 变更记录

| 时间 | 变更 | 原因 |
|---|---|---|
| 本轮 | **去掉脱敏**：不新增脱敏工作项，S-5 降级为可选（4→3 人日，桶 B 18→17） | 需求方裁决：内部工具、无鉴权，无真实收益 |
| 本轮 | `variables` 改为**返回原值**（破坏性变更） | 需求方确认该接口无实际客户 |
| 前一轮 | 修正重复计算：`/status` 脱敏、备份下载、错误传输归入桶 A | 与 P4 重叠 |
| 本轮 | **§11.6 追加 0.2.2 复核** | 仓库升级到 0.2.2 / Java 21，刷新锚点 |

---

## 11. 实施状态

### 11.1 已完成

| 契约项 | 状态 | 落地位置 |
|---|---|---|
| C-3（`apiVersion` 常量） | 完成 | `common/.../common/api/ApiVersion.java`（新增） |
| 插件贡献 SPI | 完成 | `plugin/.../PluginContribution.java`（新增）+ `DBPlugin.contributes()`；`PluginService` 列表输出 `contributes` |
| S-1 `/capabilities` | 完成 | `DBInstanceX`：apiVersion/端口/accessMode/features/plugins(contributes)/contracts；不做 IO、不泄漏敏感参数 |
| S-2 会话可辨识 | 部分 | `DBSession.applicationName` + `/status.sessions[]` 的 `type/applicationName/database`（**仅 pgwire**） |
| S-3 `/health` | 完成 | `DBInstanceX`：只读实例状态 |
| S-4 `/sessions/{id}/kill` | 完成 | `DBInstanceX`，走既有 `killSession` |
| J-1 `/scheduler/capabilities` | 完成 | `SchedulerController`：契约版本、features（如实 false）、Quartz 真实状态（新增 `DynamicQuartzScheduler.isStarted()`）、`hop.ready/reasons` |
| J-2 三态显式化 | 完成 | `SchedulerController.handleListTasks` 增加 `states`；旧字段保留 |
| J-3 `/scheduler/state/lost` | 完成 | `SchedulerController`：按 run 对比 DB 定义与 Quartz 登记 |
| J-4 优雅降级 | 完成 | `PluginScheduler.onStart`：`app == null` 时显式失败并给提示 |
| `variables` 返回原值 | 完成 | `handleRunVariables` 用 `asMap()`；`VariableSet.masked()` 仅保留给内部 `toString` |
| P-1 / P-2 代理状态与能力 | 完成 | `ProxyInstanceX.buildStatusJson/buildCapabilitiesJson`，注册在 `/*` 之前 |
| 新增测试 | 完成 | `CapabilitiesApiTest`（dbserver）、`SchedulerContractApiTest`（scheduler）、`ProxyApiTest` 增补 |

### 11.2 施工中发现的三个真问题（都已修）

1. **Javalin 的 404 error handler 覆盖端点显式写的 JSON**：任何 4xx 都会走 `error(404, ...)`，非 `/api/` 路径下直接写 HTML → `POST /sessions/999999/kill` 的 JSON 被换成 HTML。
   **修复**：handler 先判断"响应体已存在则不覆盖"，并把 `/sessions/`、`/capabilities`、`/health`、`/mcp`、`/plugin/`、`/backup(s)` 纳入 JSON 错误前缀。对以后所有新增 JSON 端点都有效。

2. **驱动 `SET application_name` 走 Parse（扩展协议）且会被 `SQLReplacer` 丢弃**：`dbdriver` 在握手后用 `SET application_name='...'` 上报（`ConnectionFactoryImpl:925-932`），而服务端把这条替换成空语句（DuckDB 不支持）→ 只在 `startupOptions` 里找永远为空。
   **修复**：`SQLReplacer.extractApplicationName()` + 在 `ParseRequest`/`QueryRequest`/`ExecuteRequest` 三处**替换之前**截留并写入 `DBSession.applicationName`；`/status` 优先读该字段。

3. **Quartz 实例名写死导致同 JVM 内共享调度器**（真实缺陷）：`createScheduler` 把 `instanceName` 固定为 `SlackerDBScheduler`，而 `StdSchedulerFactory` 按名字缓存单例 → 第二个调度器拿到同一份 RAMJobStore（"别人的触发器出现在我的暂停列表里"）。产品支持同 JVM 多实例，这是真实串台风险。
   **修复**：实例名改为 `SlackerDBScheduler-<pid>-<seq>`（可 `-Dslackerdb.scheduler.instanceName=` 覆盖）。修复后调度器全套（12 引擎 + 2 契约）可在同一 JVM 跑绿。

### 11.2.1 一处语义修正

`features.templates` 初版误写 `true`，实际只有读、没有写 → 已拆成 `templateRead=true` / `templates=false`。**能力声明必须如实**，否则客户端渲染一个点了就失败的按钮。

### 11.3 明确未做（偏差清单）

| 项 | 原因 | 后续 |
|---|---|---|
| `/status.sessions` 纳入 WS/REPL 会话 | `SqlReplServer.sessions` 是私有 map，需新增会话注册表并贯穿 | 控制台需要管理 WS 会话时补（服务端 1–2 人日） |
| 代理后端健康采集 | 代理不跟踪后端状态/错误/会话数 | `state` 恒 `UNKNOWN`；需要时加探测 |
| 代理发公告（P-3）、`sd=2`（C-2） | wave 4，且要同时改 `common` 解析与两个模块 | W4 |
| S-5 插件配置只读 | 已降级为可选 | 可选池 |
| C-4 `profiles.json`、C-5 夹具 | 需 `dbcli` 侧同步 | 与 `dbcli` 对齐时做 |
| `dbcli` L-1..L-3 | `dbcli` 有并行工作流，本轮**零改动** | 下一轮 |
| 桶 A 全部 | 属 P4（37 人日），不在"配合"范围 | M2 |

### 11.4 回归证据

| 模块 | 命令（均 `-o` 离线） | 结果 |
|---|---|---|
| `plugin-scheduler` | `mvn -pl plugin-scheduler -am test` | **14/14 绿**（12 引擎 + 2 契约，同 JVM） |
| `dbserver` 定向 | `mvn -pl dbserver -am test -Dtest=CapabilitiesApiTest,InstanceXApiTest,InstanceXBasicServiceTest,SessionConcurrencyTest,SqlReplacerGoldenTest,SqlReplacerCacheTest,PlSqlSimpleQueryTest` | **35/35 绿** |
| `dbproxy` | `mvn -pl dbproxy -am test -Dtest=ProxyApiTest,ProxyTest` | **4/4 绿** |
| `dbcli`（`common` 回归） | `mvn -pl dbcli -am test` | **600/600 绿**（12 例按属性跳过） |
| 全仓 | `mvn -o -DskipTests compile` | **通过** |

### 11.5 对控制台的影响

- `access` 层**只依赖声明**：启动读 `/capabilities`（`apiVersion` + `features` + `plugins[].contributes`），不再探测 `/scheduler/status`；
- 会话面板用 `applicationName` 区分"本机控制台 / dbcli / 别人"，并安全地走 `POST /sessions/{id}/kill`；
- 调度面板的三态与"一键恢复"横幅有权威数据源（`states` + `/scheduler/state/lost`）；
- 调度器缺席或版本较老时按 `features` 自动降级，不再"点了按钮才知道没有"。

### 11.6 0.2.2 复核（仓库升级到 0.2.2 / Java 21 之后）

升级**没有回退**任何契约项。刷新后的锚点（行号基于 **0.2.2**，漂移时以符号为准）：

| 契约 | 锚点 |
|---|---|
| `/capabilities`、`/health`、`POST /sessions/{id}/kill` | `DBInstanceX.java:627,630,633` |
| 404 信封不被 HTML 覆盖（API 前缀清单） | `DBInstanceX.java:357-358` |
| `/status.sessions[].applicationName` | `DBInstanceX.java:961` |
| `/scheduler/capabilities`、`/scheduler/state/lost` | `SchedulerController.java:114,116` |
| `templateRead=true` / `templates=false` | `SchedulerController.java:196` |
| `dbproxy /status`、`/capabilities` | `ProxyInstanceX.java:143,168`；路由 `:243,244` |
| `MANAGEMENT=1` | `common/.../common/api/ApiVersion.java` |
| 插件贡献 SPI | `plugin/.../PluginContribution.java` + `DBPlugin.contributes()` |

**结论**：控制台 M1 的服务端前置**仍为 0**。

> 0.2.2 把仓库构建基线抬到 **JDK 21**（根 pom 注明是 HOP 2.19 的硬前提），而 `dbdriver` 仍产出 **Java 17 字节码**供 JDK 17 应用加载。对控制台的含义：它是 21 进程，发行需带 **JRE 21**。
