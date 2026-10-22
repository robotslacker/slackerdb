# M2 桶 A 起步：调度器写接口（2026-10-22）

> 目标：把 `/scheduler/*` 从"插件里有代码"变成"控制台能真的用"。
> 本文只记录**已经验证过的事实**和**已经改掉的阻塞点**；未做的部分列在 §5。

---

## 1. 本次验证到的结论

**能力驱动的菜单两条分支都成立了**（M1 里只验证过"没有插件"那条）：

| 服务端 | 控制台顶栏 | 左侧菜单 |
|---|---|---|
| 默认（无插件） | `ETL:隐藏 · 插件:无` | 只有 SQL 工作台 / 实例与能力 / 连接配置 |
| 带 `plugin-scheduler`（`state=STARTED`） | `ETL:显示 · 插件:1` | 多出 **ETL 调度**（灰的，页面属 M2） |

截图：`dbdesk/target/m2-shell-etl.png`。

`/scheduler/capabilities`（实测返回）：

```json
{"contractVersion":1,
 "features":{"runCrud":true,"taskCrud":false,"templateRead":true,"templates":false,
             "globalHistory":false,"sqlTask":false,"zipImport":false},
 "quartz":{"started":true,"threads":10,"jobCount":0},
 "hop":{"ready":false,"reasons":["hop.runScript 未配置…","项目模板缺少 default/ 父项目…"]},
 "limits":{"logTailMax":10000}}
```

`/scheduler/status` → `{"threadCount":10,"status":"running"}`。

---

## 2. 三个阻塞点（都已修，都值得记住）

### 2.1 命令行参数统一小写 → 插件的 camelCase 参数永远取不到

`Main.java` 把 `--<pluginId>.<param>` 也 `toLowerCase()` 了，而插件按
`getPluginProperty("projectHome")` 原样查 key，于是 `--plugin-scheduler.projectHome` 变成
`…projecthome`，查不到 → 插件启动失败（"scheduler.projectHome is required"）。

修：含 `.` 的参数**保留原样大小写**，其余照旧小写（`dbserver/.../Main.java`）。
`home` 之所以没暴露问题，只是因为它本来就全小写。

### 2.2 插件没建 `sysaux` schema

服务端只在**开启 SQL 历史**时才 `CREATE SCHEMA IF NOT EXISTS sysaux`；
`features.sqlHistory` 默认 `false`，于是 `CREATE TABLE IF NOT EXISTS sysaux.v$scheduler_run`
直接报 `Catalog Error: Schema with name sysaux does not exist`。

修：`SchedulerMeta.initializeTables()` 自己先建 schema（插件应当自给自足，
不能依赖宿主某个可选特性恰好打开）。

### 2.3 宿主没提供 quartz → 插件静默"启动失败"

插件把 `quartz` 声明成 `provided`（由宿主提供），但 `dbserver` 没有这个依赖；
standalone jar 里 `BOOT-INF/lib/quartz-*.jar` 为空。表现**不是**异常栈，而是
`state=RESOLVED`、`/scheduler/*` 全部 404、日志停在 "metadata tables initialized"。

修：`dbserver/pom.xml` 加 `org.quartz-scheduler:quartz:2.5.0`（`runtime`）。
修完日志立刻出现 `[SCHEDULER] REST routes registered.` / `Plugin started successfully.`

> 这类"缺依赖但没报错"的坑，排查手法：先看 `/capabilities` 里 `plugins[].state`，
> 再拿 `jar tf` 确认宿主有没有那个包，别在插件代码里找。

---

## 3. 一条命令起"带插件"的实例（本机已验证）

```powershell
# 插件 jar（含本次修复）
mvn -B -pl plugin-scheduler -am -DskipTests package
New-Item -ItemType Directory -Force dbdesk/target/scheduler-plugin | Out-Null
Copy-Item plugin-scheduler/target/slackerdb-plugin-scheduler-0.2.2.jar dbdesk/target/scheduler-plugin -Force

# 注意：--plugins_dir 不要指向 dbdesk/target/plugins（那是 Vaadin 前端构建的目录，会被当插件扫描）
java -jar dbserver/target/slackerdb-dbserver-0.2.2-standalone.jar start `
  --port 4410 --portX 8410 --data m2 --data_dir dbdesk/target/m2db `
  --plugins_dir dbdesk/target/scheduler-plugin `
  --plugin-scheduler.home dbdesk/target/sched-home `
  --plugin-scheduler.projectHome dbdesk/target/sched-projects
```

控制台指向它：

```powershell
# -D 必须在 -jar 之前，否则会被当成程序参数（踩过）
java -Ddbdesk.connections.file=dbdesk/target/m2-connections.json `
     -jar dbdesk/target/slackerdb-dbdesk-0.2.2.jar --no-browser --port 8091 --no-server
```

---

## 4. 契约现状（与 `javagui-server-contract.md` 对齐）

- `runCrud=true`：`/scheduler/run/create|list|{id}|{id}/start|stop|abort|drop` 已在路由表里；
- `taskCrud=true`（本次已实现）：`/task/create|update|delete`，见 §6；
- `templates=false` / `templateRead=true`：能读模板，但没有模板管理接口；
- `globalHistory=false`、`zipImport=false`、`sqlTask=false`：都还没有；
- `hop.ready=false`：需要 `--plugin-scheduler.hop.runScript` + `projects/default/` 父项目模板。

---

## 5. 下一步（桶 A 的落地顺序）

1. ✅ **任务写接口**（`taskCrud`）：`POST /scheduler/run/{runId}/task/create|update|delete`，**已完成**（§6），
   字段沿用模板（scriptType/runPolicy/failPolicy/retry/crontab/order…），写库走 `SchedulerMeta`；
2. **模板管理**（`templates`）：列/读/校验 `projects/<type>/` 下的模板，供控制台建 run 时选；
3. **全局历史 + 日志尾巴**（`globalHistory`）：跨 run 的历史查询（已有 `logTailMax=10000`）；
4. **HOP 就绪**：补 `hop.runScript` 与 `default/` 父项目，`hopReady` 变 true 后控制台再放开 HOP 任务；
5. **控制台 `/scheduler` 页面**：run 列表（状态/起停/丢弃）、任务表（cron/下次触发）、日志尾巴、历史；
   菜单项已在壳里（能力为真才出现），页面本身接这批接口。

> 顺序理由：控制台页面要"能点得动"，先得把 task 写接口补齐；HOP 依赖外部命令，放到 4 不挡前面。

---

## 6. 任务写接口（已完成，`taskCrud=true`）

三个端点，都在 run 作用域下：

| 端点 | 语义 | 状态码 |
|---|---|---|
| `POST /scheduler/run/{runId}/task/create` | 建任务；字段与 `/run/create` 的内联任务**同一套校验**（`validateInlineTasks`） | 201 / 400（problems）/ 404（run 不存在）/ 409（同名） |
| `POST /scheduler/run/{runId}/task/update` | **局部更新**：只改请求里出现的字段；任务名不可改（改名=删了重建） | 200 / 400 / 404 |
| `POST /scheduler/run/{runId}/task/delete` | 删任务（body `{taskName}` 或 `?taskName=`） | 200 / 404 |

实现要点：

- 元数据：`SchedulerMeta.updateTask / deleteTask / getTask`（`INSERT` 已有的 `insertTask` 复用）；
- 校验与内联任务**共用**一份规则（脚本类型 `HOP|SHELL|COMMAND`、`RUN_ONCE|CRONTAB|INTERVAL`、
  `STOP|CONTINUE|RETRY`；CRONTAB 必须带表达式、INTERVAL 必须带正数间隔）；
- **写接口只管元数据**：建完不会自动登记 Quartz，要真跑还得调 `/task/schedule`（或随 run 启动）。
  这样"改配置"和"改调度"是两件事，不会因为改个 cron 就把正在跑的任务重启。

实测（本机，带插件的实例）：

```
POST /scheduler/run/create   {"runId":"20261022090001","projectType":"demo"}
  → {"runId":"…","status":"CREATED","taskCount":0}
POST …/task/create           {"taskName":"load_fact","taskScriptType":"HOP","taskRunPolicy":"CRONTAB",…}
  → {"retCode":0,"created":1}
GET  …/task/list
  → tasks[{…,"scheduled":false,"states":{"definition":"ENABLED","trigger":"NONE","runtime":"IDLE"}}]
POST …/task/update           {"taskName":"load_fact","taskCrontabExpr":"0 30 3 * * ?","taskEnabled":false}
  → {"updated":true}
POST …/task/delete           {"taskName":"load_fact"}  → {"deleted":true}
POST …/task/delete 再来一次  → 404 {"error":"Task not found: load_fact"}
```

单测：`SchedulerContractApiTest` 11/11（新增 2 条：全链路、校验矩阵）。

**还没做的**：`templates`（模板写/上传）、`globalHistory`（跨实例历史）、`zipImport`；
以及控制台 `/scheduler` 页面（菜单项已在，页面接这批接口）。
---

## 7. 控制台 `/scheduler` 页面（已完成）

`dbdesk` 新增 `SchedulerView`（`/scheduler`，挂在 `MainLayout` 下）+ `access.scheduler.SchedulerClient`：

| 区块 | 内容 |
|---|---|
| 顶栏 | 管理口（默认取连接配置第一条的 `managementUrl`）、刷新、能力行（`contract/ quartz/ run:可写 任务:可写 / HOP:未就绪`） |
| Run | 列表（runId/项目/状态/创建时间）+ 新建（项目类型、可选 runId）+ 启动/停止/丢弃 |
| 任务 | 列表（任务/类型/策略/cron/开关/调度/运行态）+ 建任务/更新/删除/登记调度 |
| 日志 | 选中任务后拉 `/log?taskName=…&tail=200`，等宽字体显示 |

菜单「ETL 调度」只在 `/capabilities` 里 `contributes.etl=true` 时出现（`MainLayout` 决定），
但路由始终存在：没有插件的实例直接访问 `/scheduler` 会显示"调度器不可用：HTTP 404 …"，而不是白屏。

真机验证（1600×1000）：

```
cap = contract 1 · quartz 启动(10) · run:可写 任务:可写 · HOP:未就绪
新建 run 20261022100000 (demo) → 列表出现
建任务 load_fact (HOP/CRONTAB/0 0 3 * * ?) → 列表出现：启用 / 未登记 / IDLE
登记调度 → 调度列变"已登记"
删任务 → 重载页面后消失；丢弃 run → 列表消失
```

截图：`C:\work\slackerdb\target\m2-scheduler.png`。

**测试**：`SchedulerViewTest`（自动化上面这条链路），需要带插件的实例：

```
# 实例（见 §3）+ 控制台
java -Ddbdesk.connections.file=dbdesk/target/m2-connections.json \
     -jar dbdesk/target/slackerdb-dbdesk-0.2.2.jar --no-browser --port 8091 --no-server

mvn -Pdbdesk -pl dbdesk test "-Ddbdesk.scheduler.ui.url=http://127.0.0.1:8091/" "-Dtest=SchedulerViewTest"
```

> 踩坑记录：Vaadin Grid 的行在 shadow root 里、单元格内容是 slot 投到 light DOM 的，
> `page.evaluate` 里的 `querySelector('#grid tr')` **拿不到**行；断言"某行消失"也别信 `textContent`
> （被回收的单元格还在 DOM 里）。可靠写法：按 **light DOM 的 `vaadin-grid-cell-content`** 定位，
> 必要时重载页面再断言。
---

## 8. 模板写接口（已完成，`templates=true`）

| 端点 | 语义 | 状态码 |
|---|---|---|
| `GET /scheduler/project/{type}/file?path=…` | 读模板文件（默认 `conf/defaultSchedulerTask.json`） | 200 / 400 / 404 |
| `POST /scheduler/project/{type}/upload` | 写模板；**先校验 JSON 再落盘**，落盘后立即用 `TaskTemplateLoader` 读一遍并返回 `warnings` | 200 / 400 |
| `POST /scheduler/project/{type}/delete` | 删模板文件 | 200 / 400 / 404 |

安全：项目类型只允许 `[A-Za-z0-9_.-]{1,64}`；相对路径**先拒绝绝对路径**，再校验规范化后仍以
`<projectHome>/<type>/` 开头 —— `../../evil.json` 直接 400。

控制台：`/scheduler` 里项目类型从"手填"变成**下拉框（数据来自 `/project/list`，仍允许自定义值）**，
新增「模板…」按钮展开**内联面板**（路径 + JSON 内容 + 读取/上传/删除 + 结果行），预填一份最小可用样例。

### 踩到的坑：`/scheduler/project/list` 被 `{projectType}` 吃掉

路由注册顺序原来是 `{projectType}` 在前、`list` 在后，于是 `GET /scheduler/project/list` 落到
`handleGetProject`，返回 `404 Project not found: list`。控制台一调项目列表就整页显示"不可用"。

修：静态路由先注册（并补了一条回归用例 `projectListRouteIsNotShadowed`）。
**这个坑在控制台之前一直没暴露**，因为没有客户端调用过 `/project/list`。

顺带把控制台的 `projects()` 放进独立 try：项目列表挂了只让下拉框退化成手填，不该把整页标成"不可用"。

### 测试

- 契约测试 **14/14**（新增：模板上传→读回→删除；越界/绝对路径/坏 JSON 拒绝；`templates:true`；路由不被遮蔽）
- 控制台：`SchedulerViewTest` **2/2**（模板上传+删除；run/任务全链路），真机跑
### 又踩一个：Dialog 在 Vaadin 24 + Aura 下不生成 overlay

第一版用的是 `Dialog.open()`，结果 `document.querySelector('vaadin-dialog-overlay')` 为空，
内容被**内联渲染到页面最底部**（body 高 1348 px），点「模板…」看起来什么都没发生。
`add(dialog)` 之后再 open 也没用。最后改成**内联面板**（用按钮展开/收起，展开时 `scrollIntoView`），
既躲开 overlay 问题，也更适合编辑一段 JSON。
---

## 9. 跨 run 执行流水（已完成，`globalHistory=true`）

| 端点 | 语义 |
|---|---|
| `GET /scheduler/history?hours=24&runId=&taskName=&limit=200` | 时间窗内的执行流水，按 `coalesce(start_time,end_time)` 倒序；`hours=0` 表示不限 |

返回里带 `summary: {success, failed, running}`，控制台不用自己数。时间窗过滤用
`coalesce(start_time, end_time)`：跑着的任务只有 start_time，老数据可能只有 end_time，两者都算"发生在窗口内"。

控制台：右栏在任务区下面加了**历史流水**区（时间范围 1 小时/24 小时/7 天/全部 + 刷新 + 汇总 + 表格：
runId/任务/开始/耗时/结果/信息），工具栏的「历史流水」按钮滚过去并刷新。

### 真机验证（SHELL 任务，不需要 HOP）

```
POST /run/create {"runId":"20261022210000","projectType":"demo"} → CREATED
POST /task/create {"taskName":"shell_hello","taskScript":"echo hello","taskScriptType":"SHELL","taskRunPolicy":"RUN_ONCE"}
POST /run/20261022210000/start → {"status":"STARTING","tasksEnabled":1}
GET  /history?hours=1 → count=1, summary={success:1,failed:0,running:0}, retCode=0, logFile=...\logs\shell_hello.log
```

> 顺带确认：**SHELL/COMMAND 任务不依赖 HOP**，`hop.ready=false` 也能真跑 —— 控制台的历史用例
> 就是用 SHELL 任务造的真实流水。

### 又一次踩坑：TabSheet 只把"选中 tab"的内容放进 DOM

历史原本放在第二个 tab 里，结果点「历史」按钮后 `#history-refresh` **在 DOM 里根本不存在**
（切换瞬间内容还没渲染，测试/用户都可能扑空）。改成上下堆叠 + 右栏滚动，问题消失。

### 测试

- 契约测试 **15/15**（新增：跨 run 倒序/过滤/limit/汇总；`globalHistory:true`）
- 控制台 `SchedulerViewTest` **3/3**（模板上传删除；**SHELL 任务真跑 → 历史出现"成功"**；run/任务全链路）
- dbdesk 全量 **77 个用例：74 绿 + 3 条件跳过**
---

## 10. 模板整包导入（已完成，`zipImport=true`）

`POST /scheduler/project/{type}/import`，Body `{"contentBase64":"<zip 的 base64>"}`。

- 为什么用 base64 而不是 multipart：Javalin 的 multipart 要改全局配置（maxRequestSize 等），
  而这里只需要传一个文件；base64 塞进 JSON 就够，不用为一次导入动服务端配置。
- 安全：**每个条目都做路径越界检查**（绝对路径、`..` 一律 400）；条目数 ≤500、解压总量 ≤50 MB（防 zip 炸弹）。
- 导入后立刻用 `TaskTemplateLoader` 解析一遍，返回 `count/taskCount/warnings`。

控制台：模板面板里加了「上传 zip」控件（Vaadin 24 的 `Upload` 走 `UploadHandler`，事件里直接拿 `InputStream`），
选完文件自动上传，结果行显示"已导入 N 个文件，模板任务 M 个"。

实测（UI）：`zip import project=demo | result='已导入 2 个文件，模板任务 1 个'`。

测试：契约 **17/17**（新增：整包导入可用、越界条目/坏 base64 拒绝）；`SchedulerViewTest` **4/4**。
---

## 11. HOP 就绪（`hop.ready=true`，一条命令）

`hopReadiness()` 只认两件事：**`hop.runScript` 指向一个存在的可执行文件** + **`projects/default/` 父项目存在**。
`dbdesk/m2/Start-SchedulerInstance.ps1` 把这两件事和前面所有参数一次配好：

```powershell
# 桩模式（只验证链路，不真跑 HOP）
pwsh -File dbdesk/m2/Start-SchedulerInstance.ps1

# 真 HOP
pwsh -File dbdesk/m2/Start-SchedulerInstance.ps1 -HopRunScript "C:\hop\hop-run.bat"
```

脚本做的事：构建/拷贝插件 jar（用干净的 `dbdesk/target/scheduler-plugin`，**不要**指向 Vaadin 的 `target/plugins`）→
建 `scheduler.home` / `projects/{default,demo}` → 写 demo 模板与占位 `load_fact.hwf` →
没有真 HOP 时生成桩脚本（ASCII，用 `ping` 代替 `timeout`，无控制台也不会报错）→ 用正确的
`--plugin-scheduler.*` 参数起 dbserver。

实测（桩模式）：

```
/scheduler/capabilities → "hop":{"ready":true,"reasons":[],"runScript":"…\\hop-run.cmd"}
建 run(demo) → taskCount=1（模板任务 load_fact 被带进来）
建 hop_once(HOP/RUN_ONCE) → task/start → history retCode=0
日志首行： [hop-run-stub] --project demo --file …\flow\demo\load_fact.hwf --environment 20261022220300-hop_once --runconfig local
```

> 注意：**工作流文件必须真实存在**（`projects/<type>/xxx.hwf` 会被拷进 run 的 `flow/<type>/`）。
> 少了它调度器会在调用 hop-run 之前就失败并写进历史（`HOP 工作流文件不存在: …`）—— 这是对的，
> 比让 hop-run 报一个看不懂的错要好。
>
> 桩脚本只证明"调度器 → HOP"的参数与链路正确；真实 ETL 仍需要装 HOP 并传 `-HopRunScript`。
---

## 12. 调度页增强（任务字段 / 运行详情 / 日志筛选）

| 区域 | 增强 |
|---|---|
| 任务表单 | 新增 启用 / 分组 / 启动顺序 / 描述；建任务与更新都会带上，选中任务时回填 |
| Run | 选中后显示一行详情：`runId · projectType · status · workDir`（workDir 是排查"文件没拷过去"的第一现场） |
| 日志 | 新增「日志任务」下拉（来自当前 run 的任务列表，可自定义）+「行数」（默认 200）+「刷新日志」，与「看日志」共用同一条 `/log?taskName=&tail=` |

实测：页面能力行显示 `HOP:就绪`；历史表里同时能看到成功（SHELL/HOP）与失败（HOP 工作流文件缺失）两类流水及错误文案。

测试：`SchedulerViewTest` **4/4**；dbdesk 全量 **78 个用例：74 绿 + 4 条件跳过**。