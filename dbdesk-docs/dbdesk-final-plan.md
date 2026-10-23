# DbDesk（SlackerDB 控制台）最终方案

> **本文是唯一权威计划文档**，取代此前全部 `javagui-*` 计划稿（历史稿索引见 §10）。
> 接口契约的形状与验收见 **[javagui-server-contract.md](javagui-server-contract.md)**；基线变更事实见 **[javagui-baseline-0.2.2.md](javagui-baseline-0.2.2.md)**。

---

## 0. 一页结论

**DbDesk 是什么**：SlackerDB 的**本机 Web 控制台**——用 Java 写 UI（Vaadin）、浏览器只作显示层、作为**独立进程**通过 HTTP/WS/JDBC 管理一个或多个 SlackerDB 实例。

**不是什么**：不是桌面应用（JavaFX 已否决）、不是独立客户端 SDK（访问层放在应用内）、不是服务端的一个页面（不嵌入 dbserver）。

| 项 | 定稿 |
|---|---|
| 技术栈 | **Vaadin 25.3.x + Spring Boot 4.1.x（仅本模块）+ Java 21**；编辑器 CodeMirror 6、图表 ECharts 5（两处 JS 包装件） |
| 仓库基线 | **slackerdb 0.2.2 / Java 21**（整仓）；服务端仍是 Spring Boot 3.5.14 —— 两代 Spring 仅在本模块内分叉 |
| 形态 | **T1 独立进程** + 启动器（起控制台 → 起本机 dbserver → 开浏览器）；独立发行（jar，可选 app-image 带 JRE 21） |
| 控制台工作量 | **293 人日 ≈ 14.0 人月**（区间 10–15）；**M1 = 5.3 – 6.8 人月** |
| 服务端配合 | 桶 B（17 人日）**已完成 ≈12**，剩余 ≈4 **已完成**（契约夹具 ✅、`dbcli` L-1/L-2/L-3 ✅、`dbproxy` P-1/P-2 复核 ✅；P-3 多播公告按 wave 4 可选，未做）；桶 A（37 人日）留 M2 |
| **M1 的服务端前置** | **0** —— 能力声明、会话辨识与终止、调度三态与丢失列表、代理状态均已上线并有回归 |
| 当前进度 | **M0 四项 ✅ + M1 两块 ✅**（实例面板 `/m1-ops`；工作台 `/sql`：多标签、懒加载翻页、CSV/JSON 导出、错误定位、元数据树、连接配置、本地历史），全量 **78 个用例**（74 绿 + 4 条件跳过）。M1 已收尾；M2 进行中（插件可启动、任务写接口、`/scheduler` 页面）。 |

---

## 1. 基线（0.2.2，实测）

| 项 | 现状 | 对 DbDesk 的含义 |
|---|---|---|
| 项目版本 | **0.2.2** | `dbdesk` 父子版本随仓库 |
| Java | 整仓 **`maven.compiler.release=21`**（HOP 2.19 的硬前提） | Vaadin 25 的 JDK 前提**自动满足**，无额外工作 |
| Spring Boot | 仓库 **3.5.14**；dbdesk **4.1.1**（自包含 BOM） | **唯一的分叉点**；两代 Spring 只在各自进程内，互不共享上下文 |
| Spring Framework / Jakarta | 4.x 侧为 Framework 7 / Jakarta EE 11 / Servlet 6.1 | 与 Vaadin 25 一致 |
| 容器 | dbdesk：**Tomcat 11.0.24**（内嵌）；dbserver：Javalin on **Jetty 12.1.8** | 两个进程、两套容器，互不影响 |
| JDBC 驱动 | `dbdriver` 仍产出 **Java 17 字节码** | JDK 17 应用可直接加载驱动；DbDesk 是 21 进程 |
| 前端构建 | Node **v24.19.0**（本机）；Vaadin 官方兼容表写 26+ | **实测 25.3.2 用 24.19 完成生产构建**（未下载 Node）；内网仍建议锁版本 |
| 发行内容 | 服务端/代理/**dbcli**（21+） | DbDesk **不进**服务端 dist（独立产物） |
| 构建门控 | 根 pom 用 **`-Pdbdesk`** 把模块加入 reactor | 其它模块的 `mvn package` 不会被 Node/前端构建拖慢 |

> **为什么允许两代 Spring 共存**：DbDesk 只通过 HTTP/WS/JDBC 与服务端通信，**不依赖任何服务端 Java 类**；它是独立 JVM 进程、独立产物。因此 Spring 版本分叉不会传导到服务端，反之亦然。

---

## 2. 服务端已经给了什么（这是 M1 可以直接开工的原因）

| 能力 | 端点 | 控制台怎么用 |
|---|---|---|
| 能力声明 | dbserver `GET /capabilities`、dbproxy `GET /capabilities`、`GET /scheduler/capabilities` | 启动时**一次**调用决定菜单/按钮/降级，**禁止**再探测端点猜 |
| 存活检查 | `GET /health` | 状态栏 2s 轮询；`DEGRADED` 红点 |
| 会话可见与终止 | `GET /status`（`sessions[]` 含 `type`/`applicationName`/`database`）、`POST /sessions/{id}/kill` | 会话面板；按 `applicationName` 标注来源；终止前二次确认 |
| 调度器自描述 | `GET /scheduler/capabilities`（`features`、`quartz`、`hop.ready/reasons`） | ETL 菜单显隐；不支持的功能不渲染 |
| 调度三态 | `GET …/task/list` → `states{definition,trigger,runtime}` | 三列状态点，不再猜字段 |
| 调度丢失 | `GET /scheduler/state/lost` | "重启后调度已丢失"横幅 + 一键恢复（权威源） |
| 代理自身状态 | `dbproxy GET /status` | 实例树显示"代理 → 后端别名"；**不画假绿灯**（`state` 恒 `UNKNOWN`） |
| 插件贡献 | `/capabilities.plugins[].contributes`、`/plugin/list` | 判断"有没有 ETL 插件"用 `contributes.etl`，不看插件 id 字符串 |

**施工中顺带修掉的三个真缺陷**（都已回归）：

1. Javalin 的 404 error handler 会覆盖端点显式写的 JSON 信封 → 改为"已有响应体不覆盖 + API 前缀走 JSON"。
2. 驱动的 `SET application_name` 走 Parse（扩展协议）且被 `SQLReplacer` 丢弃 → 在三处替换前截留写入 `DBSession.applicationName`；否则会话来源永远不可辨。
3. Quartz 实例名写死导致**同 JVM 多实例共享调度器** → 实例名改为 `<pid>-<seq>`（可 `-Dslackerdb.scheduler.instanceName=` 覆盖）。

---

## 3. 架构

```
浏览器 ──HTTP/WS──► DbDesk（独立进程：Vaadin 25 + Spring Boot 4.1 + Tomcat 11，:8090）
                      ├─ view 层（Vaadin 视图；仅 jsbridge 包允许 JS）
                      ├─ jsbridge（CodeMirror / ECharts 两个最小包装件 + 剪贴板片段）
                      └─ access 层（普通 Java，禁止 import vaadin/javalin；自带集成测试）
                                  │ HTTP / WS / JDBC
                                  ▼
                    dbserver（pgwire + 管理口 + 插件）｜ dbproxy ｜ 本机或远端多实例
```

**"不紧耦合"的四条可验收含义**

1. UI 不依赖服务端 Java 类，只走协议 → 同一控制台可管**多台/远端**实例；
2. 两者独立发版，升级 UI 不碰数据库进程；
3. 服务端改造的动机与 UI 无关（是为解锁缺失能力），**不改服务端，UI 也能拿到全部既有能力**；
4. 唯一需要的服务端配合（CORS）本来就是 `anyHost`，**零改动**；也不给服务端加"托管 UI 资源"的路由或插件 SPI。

**分层纪律（用 ArchUnit 守）**：`access` 不得 import `com.vaadin.*`/`io.javalin.*`；`view` 不得直接用 `HttpClient`/`DriverManager`；除 `jsbridge` 外视图不得出现 `@JsModule`/`@CssImport`。

**测试策略**：`access` 层用 `-Ddbdesk.it.url=...` 属性开关式集成测试（对称 dbcli 的 `-Ddbcli.it.url`，默认跳过）+ 可选 `-Pembedded-it`；UI 用 Playwright 冒烟；业务逻辑不写在视图里。

---

## 4. 四项需求的范围与边界

| 需求 | 一期 | 二期 | **明确不做** |
|---|---|---|---|
| **1. SQL 工作台** | 多连接/多标签、编辑器（高亮/行号/多语句/选中执行）、结果网格（虚拟化/类型化/NULL/排序/复制）、错误定位、取消、元数据树、CSV/JSON 导出、本地历史 | 会话管理、Excel 导出、EXPLAIN 树、COPY IN | **数据写回 / 单元格编辑 / DML 生成**（DuckDB 无主键，整行匹配会静默改错行）；ER 图、DDL 生成、跨库同步 |
| **2. 服务 / MCP** | 数据服务 CRUD + 联调、导入导出、MCP 工具/资源/服务面板 + 调试台、插件面板 | MCP `inputSchema` 表单化编辑增强 | **宿主式纳管本机多个 MCP Server**（只管理 SlackerDB 自身） |
| **3. 报表** | JSON 模板（`$schema`）+ 参数/数据集 + 表格块 + 声明式格式化/条件高亮/条件显示 + 屏幕预览 + CSV/JSON 导出 | 图表块、PDF（PDFBox+CJK）、Excel、富文本段、多数据集 | **表达式语言**（条件逻辑下沉 SQL）、**屏幕所见即所得分页**、交叉表/并排多栏/条码、可视化设计器（M4 可选） |
| **4. ETL 调度** | Run 列表/详情/生命周期、任务表格（三态）、编排视图、cron 构建器（复用 `describeCrontabExpr`）、日志查看、历史、变量面板、**一键恢复** | 任务 CRUD/模板 CRUD（等桶 A）、模板整包导入导出 | Quartz 持久化（重启丢调度态，用 UI 三态 + 一键恢复补偿）、HOP 体检向导（改为 `hop.ready/reasons` 声明） |

**跨需求的硬边界**：不做管理端口鉴权（本期）、不做脱敏、报表以屏幕查看为主（PDF 后置）。

---

## 5. 能力降级矩阵（实现清单，直接照此写分支）

| 服务端信号 | 控制台行为 |
|---|---|
| `apiVersion == 1` | 正常启用 |
| `apiVersion` 缺失或高于支持范围 | 只启用基础功能 + 提示"服务端版本更新"；**不崩** |
| `features.plugins == false` | 隐藏"插件"菜单 |
| `plugins[]` 无 `contributes.etl` | 隐藏"ETL 调度"菜单 |
| ETL 插件在但 `/scheduler/capabilities` 不可达 | ETL 菜单置灰，提示"管理端口未启用（port_x）" |
| `scheduler.features.taskCrud == false` | 隐藏"新增/编辑/删除任务"，保留启停/中止 |
| `scheduler.features.templates == false` | 隐藏"上传/删除模板"，保留只读浏览（`templateRead`） |
| `scheduler.features.globalHistory == false` | 历史页只提供"按实例查询" |
| `scheduler.features.sqlTask == false` | 新建任务时 SQL 类型置灰并说明 |
| `scheduler.hop.ready == false` | HOP 任务按钮置灰；展示 `hop.reasons` 原文 |
| `scheduler.quartz.started == false` | 顶部横幅"调度器未启动"+ 启动按钮 |
| `lostSchedules` 非空 | 横幅"检测到 N 个任务因重启丢失调度"+ 一键恢复（提示 RUN_ONCE 会重跑） |
| `/health` = `DEGRADED` | 状态栏红点 + 最近错误摘要 |
| `sessions[].applicationName` 以 `slackerdb-console/` 开头 | 标注"本机控制台（勿误杀）" |
| `proxy.backends[].state == "UNKNOWN"` | 不画健康色，只显示别名→目标 + 文案说明 |

> 原则：**服务端声明为 false 的能力，客户端连按钮都不渲染**。

---

## 6. 工作量

| 工作包 | 人日 | 说明 |
|---|---|---|
| P0 `access` 层（含集成测试 + ArchUnit 边界） | 33 | 能力探测是一次调用；会话/终止走现成端点 |
| P1 SQL 工作台 | 51 | 网格用 Vaadin Grid 懒加载；编辑器 CodeMirror 包装件 |
| 与 `dbcli` 同源测试 + 来源标注 | 1 | 复制 `SqlColumnTypes`、`StatementSplitter` 并做行为对比 |
| P2 服务 / MCP 管理 | 34 | Grid + Binder |
| P3 ETL 调度 GUI | 30 | 三态与丢失列表由服务端给；按钮由 `features` 驱动 |
| P4 服务端改造（桶 A，M2） | 37 | 调度器写接口 28 + dbserver 管理面 5 + WS 列类型 4 |
| P5 报表 | 58 | ECharts 包装件；PDFBox/POI |
| P6 平台化（壳/导航/i18n/主题） | 13 | 启动与健康走 `/health` + `/capabilities` |
| P7 打包分发 | 10 | 无平台原生件；jar + 启动器（可选 app-image 带 JRE 21） |
| P8 测试与 CI | 20 | 服务端契约测试已存在 |
| P9 前端工程化 | 6 | Node/Vite、lockfile、CI npm 缓存、离线预案、ECharts 按需构建 |
| **控制台合计** | **293** | **≈14.0 人月**（区间 10–15） |

**阶段**：M0（11–15 人日）→ M1（5.3–6.8 人月）→ M2（+4–5）→ M3（+2.5–3.5）→ M4 可选。
**服务端侧另计**：桶 A 37（已含在 293 内，M2 执行）、桶 B 17（**已完成 ≈12**，剩余 4 不阻塞 M1）。

---

## 7. M0 状态

| # | 验证项 | 状态 | 数据/结论 |
|---|---|---|---|
| 1 | **Vaadin 25 + Spring Boot 4.1 生产构建** | **✅ 完成** | 模块构建 **1 分 56 秒**（热缓存；冷构建 2 分 59 秒）；产物 **34.6 MB** 可执行 jar；内嵌 **Tomcat 11.0.24**、Java **21.0.10**；生产 bundle 已生成（`META-INF/VAADIN/config+webapp`）；**复用系统 Node v24.19**、未下载 Node、未生成 `node_modules`；`GET /` → **HTTP 200 / 1764 B / 含 VAADIN 引导页**。（`DbDesk` 文本是客户端渲染的，断言留给 §7 第 4 项 Playwright。）另实测：**删掉 `frontend/generated` 后 `mvn -o` 离线重建 11.9 s、470 个文件全部自动重建**。<br>**2026-10-21 新环境复验**：在线构建 **1 分 32 秒**、jar **34.6 MB**（与旧数字一致）；浏览器断言由 `MainViewSmokeTest`（Playwright + 系统 Edge 138）完成：**导航→h1 可见 415–636 ms**、`h1=DbDesk`、点按钮后 "交互正常" 出现、**0 个控制台错误 / 0 个未捕获异常**（唯一 404 是无 favicon）。截图 `dbdesk/target/ui-smoke.png`。 |
| 2 | Grid 懒加载 + JDBC 取数（100 万行/50 列/1MB 截断） | **✅ 完成** | 见 §7.1 与本行：`DataProvider.fromCallbacks` + `LIMIT/OFFSET`（500 行/页，11–14 ms）。**1M 行首屏 377 ms、滚动 53.1 fps（4 px/帧，10 s）、滚动期间 JS 堆 −7.9%（15→14 MB）、1M/100k 堆比 0.97x、跳到末尾可见 id=999,999、2 MB 单值截断到 1,048,596 字符**。代码 `access/{JdbcPageSource,QueryPage,SqlColumnTypes}` + `ui/M0GridView`；测试 `JdbcPageSourceTest` 5/5、`M0GridMeasurementTest` 2/2 |
| 3 | CodeMirror 6 + ECharts 5 包装件 | **✅ 完成** | CodeMirror 6.0.2 + lang-sql 6.10.0、ECharts 5.6.0（按需：bar/line/pie + grid/legend/title/toolbox/tooltip + canvas）。**首次 Vite 构建 168 s（含 npm install）、清缓存后冷构建 35 s、增量 28–35 s**；两个包装件同处一个 chunk：**988.7 KB raw / 324.6 KB gzip**（≤700 KB 达标），整个 webapp 的 JS 合计 **596.3 KB gzip**，jar **34.5 MB**。验收：行号 8 行、Ctrl+Enter 回服务端、canvas 1248×360、0 控制台错误。坑：`basicSetup` 抢占 `Mod-Enter`，需 `Prec.highest`；`src/main/bundles` 缓存会累积旧 chunk（已 gitignore，发布前删） |
| 4 | 启动器 + Playwright 端到端 | **✅ 完成** | 可执行 jar 主类改为 `launcher/Launcher`：探测 pgwire 端口→**已在跑就复用**（实测不重启），没跑就起一个并等就绪；`--no-browser` 给 CI。实测控制台均 **1 s 内 200**，对启动器起的实例跑浏览器冒烟 **413 ms / 0 error**。Playwright 4 个测试类共 **9 个用例全绿**。已知边界：硬杀不会触发 shutdown hook，会留 dbserver 孤儿进程 |

> **V1 结论**："Vaadin 25 + Spring Boot 4.1 + Java 21"这条链路在本仓库成立，且**当前阶段离线构建不需要 Node/npm**。

### 7.1 V2 取数结论（已测，2026-10-21）

环境：本机 `dbserver 0.2.2`（pgwire 4409），JVM 21 / maxHeap 8120MB，客户端用标准 pgjdbc 42.7.2。
数据：`m0_probe` = **1,000,000 行 × 50 列**（建表 5.1 s，落盘 `dbdesk/target/m0db`）。

| 方案 | 首行 | 全量 | 吞吐 | 客户端内存 | 备注 |
|---|---|---|---|---|---|
| **A 游标**（`autoCommit=false` + `fetchSize=500`） | **532 ms** | **24.5 s** | 2.04 M 单元格/秒 | +199 MB（峰值 218 MB） | 流式生效：读完 1M×50 后堆回落到 20 MB，**未在客户端累积** |
| **A 游标**（`fetchSize=5000`） | 574 ms | **22.8 s** | 2.19 M 单元格/秒 | 峰值 218 MB → 20 MB | 更大 fetchSize 略快（往返更少），但首行不变 |
| **B `LIMIT/OFFSET`**（pageSize=500） | — | 每页 **18 ms**（offset=0）/ **24 ms**（offset=999k） | — | 恒定 | **深分页几乎不放大：1.3x**（PG 上通常是数量级劣化） |
| C WS `/sql/ws` 分页 | 未测 | — | — | — | M1 不用异步面板，本轮不测 |

**结论（直接决定网格架构）**

1. **两条路都可用，按场景分工**，不需要给服务端补 portal 支持：
   - **首屏与滚动**用 `LIMIT/OFFSET` 窗口化：500 行/页 ≈ **20 ms**，深分页 1.3x → 翻到 100 万行也不炸；
   - **导出/全量消费**用游标流式：1M×50 约 **23 s**，客户端内存恒定（这条比 OFFSET 更适合"一次读完"）。
2. **首行 532 ms 是查询本身的开销**（1M 行扫描启动），不是分页开销 → 首屏要有 loading 态，别以为卡了。
3. **`fetchSize` 从 500 → 5000 只提升约 7%**，说明瓶颈在服务端扫描/编码而非往返次数；网格默认 500–1000 即可。
4. 单值 2 MB 的 `m0_big` 表已建好，**1 MB 截断策略待接到 Grid 时验证**。

---

## 8. 风险

| # | 风险 | 等级 | 对策 |
|---|---|---|---|
| R1 | **能力声明失真**（如本次 `templates` 误写 true）→ 客户端渲染坏按钮 | 中 | 声明必须如实；每个 flag 一条服务端断言 |
| R2 | 契约演进：`apiVersion` 只在破坏性变更时递增，新增字段不算 → 客户端必须**容忍未知字段** | 中 | `access` 层"取字段+默认值"；契约夹具做"字段只增不减"diff |
| R3 | **WS/REPL 会话仍未进 `/status`** | 中 | UI 标注"仅显示 pgwire 会话"；需要全覆盖时补会话注册表（服务端 1–2 人日） |
| R4 | 代理后端健康 `UNKNOWN` | 低 | UI 不画健康色 |
| R5 | **两代 Spring 共存**（dbdesk 4.1 vs 仓库 3.5.14） | 中 | 仅在本模块分叉；禁止共享 Spring 上下文；已在 0.2.2 实测可构建可启动 |
| R6 | **Node 版本**：官方表写 26+，实测 24.19 可构建 | 中 | 构建机锁 Node 版本并记录实测；内网预置 Node + 私有 npm 镜像 |
| R7 | 前端构建进入 CI | 中 | `-Pdbdesk` 门控；lockfile 入库；npm 缓存；离线预案 |
| R8 | 借鉴 `dbcli` 造成漂移 | 低 | 同源测试 + 来源标注（只复制两个纯函数类） |
| R9 | 报表自研（无 HTML 排版路线） | 中 | 一期只做屏幕预览 + CSV/JSON；PDF 独立排期 |

---

## 9. 决策记录

| # | 决策 | 结论 |
|---|---|---|
| 1 | 服务端是否可改 | 可自由改造；桶 B 已完成 |
| 2 | MCP 管理范围 | 仅管理 SlackerDB 自身 |
| 3 | 客户端形态 | 本机 Web 控制台（Vaadin 25.3.x） |
| 4 | 部署拓扑 | T1 独立进程，不紧耦合 |
| 5 | 访问层形态 | 应用内 `access` 包，无独立 jar；ArchUnit 守边界 |
| 6 | 两处 JS | CodeMirror 6 + ECharts 5（+ 剪贴板片段） |
| 7 | 前端构建链 | 接受 Node/npm/Vite；`-Pdbdesk` 门控 |
| 8 | 数据写回 | 不做 |
| 9 | 调度器 SQL 型任务 | 修成可执行（桶 A） |
| 10 | Quartz 持久化 | 不做；UI 三态 + 一键恢复 |
| 11 | 报表模板格式 | JSON + `$schema` |
| 12 | 报表能力边界 | 无表达式语言（声明式格式化/条件）；无屏幕分页；7 块 + 富文本 |
| 13 | PDF 时序 | 屏幕查看为主 → PDF 后置 |
| 14 | 报表编辑器 | 表单化编辑；设计器留 M4 |
| 15 | 取数通道 | 两通道；M1 只用 JDBC，异步面板不排期 |
| 16 | 服务端推进方式 | 批次 1/2/3；契约先冻结 |
| 17 | 管理端口鉴权 | 本期不做 |
| 18 | 调度 UI | 三态 + 一键恢复（数据源由服务端提供） |
| 19 | HOP 体检向导 | 不做；由 `hop.ready/reasons` 声明 |
| 20 | 发行形态 | 独立发行；不塞服务端 dist |
| 21 | M0 范围 | 本文 §7 四项 |
| 22 | 与 `dbcli` 对齐 | 属性开关式测试 + 不抽公共模块 |
| 23 | 数据规模上界 | 100 万行 / 50 列 / 1MB 截断 |
| 24 | 集成测试方式 | `-Ddbdesk.it.url` 为主 + `-Pembedded-it` 可选 |
| 25 | SQL 底层复用 | R3：复制小规则 + 借鉴契约，不依赖模块 |
| 26 | 控制台定位 | 不追 DBeaver 平权：管理面 + 报表 + 调度 + 好网格 |
| 27 | WS 异步面板 | 不排期 |
| 28 | 与 `dbcli` 分工 | 只做文档/文案分工 |
| 29 | 脱敏 | 不做 |
| 30 | `variables` 接口 | 已改为返回原值（破坏性变更） |
| 31 | Vaadin 主版本 | 25.3.x（24 免费维护已于 2026-06-16 结束） |
| 32 | Java 基线 | 全仓 21（0.2.2 起）；dbdesk 唯一分叉只剩 Spring Boot 4.1.x |
| 33 | UI 自动化 | **Playwright Java**（不进 npm 链）；浏览器用**系统 Edge**，禁止自动下载 Chromium（`PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1` + `executablePath`）；测试默认跳过，`-Ddbdesk.ui.url=...` 才跑 |
| 34 | 构建镜像 | 本机 `~/.m2/settings.xml` 把 central 镜像到 **aliyun**（实测快 8–9 倍），**不改仓库 pom**；内网 CI 另用 Nexus/Verdaccio |
| 35 | 启动器形态 | 可执行 jar 的**主类就是启动器**（不是另一个脚本/另一个 jar）：一份产物，双击=起控制台+复用/起 dbserver+开浏览器 |
| 36 | Jackson 版本 | 本模块跟随 Spring Boot 4 → **Jackson 3**（`tools.jackson.*`）；写 JSON 用它的 `ObjectMapper`，别再引 2.x |

---

## 10. 文档索引

| 文档 | 地位 |
|---|---|
| **[dbdesk-handoff.md](dbdesk-handoff.md)** | **入口**：当前状态、进度、可复跑命令、环境坑、未决事项（新环境从这里开始） |
| **本文（dbdesk-final-plan.md）** | **唯一权威计划** |
| [javagui-server-contract.md](javagui-server-contract.md) | **权威**：服务端契约形状、实施状态、回归证据、0.2.2 锚点 |
| [javagui-baseline-0.2.2.md](javagui-baseline-0.2.2.md) | **权威**：基线变更事实与影响面 |
| [javagui-architecture-coordination.md](javagui-architecture-coordination.md) | 参考：模块分工原则（契约住 `common`、实现留各模块） |
| [javagui-client-api-inventory.md](javagui-client-api-inventory.md) | 参考：端点级能力清单（哪些能实现/受限/待改造） |
| [javagui-reuse-from-dbcli.md](javagui-reuse-from-dbcli.md) | 参考：复用决策（R3 的依据） |
| [javagui-vaadin-evaluation.md](javagui-vaadin-evaluation.md) | 历史：Vaadin 选型的论证与对比 |
| [javagui-platform-plan-v3.md](javagui-platform-plan-v3.md) | **已被本文取代** |
| javagui-platform-plan-v2.md / javagui-platform-design.md / javagui-platform-assessment.md | 历史稿（v1/v2，已被取代） |
| javagui-m0-checklist.md | 历史（M0 步骤，已被本文 §7 取代） |

---

## 11. 下一步（M0 已完成；M1 进行中）

> M0 四项全绿（数字见 §7），**服务端前置仍为 0**。M1 已交付两块：`/m1-ops`（能力/健康/会话）与 `/sql`（执行层 + 工作台）。

1. **`access` 层（P0）—— 已基本成型**
   - ✅ `access.http`：`/capabilities`、`/health`、`/status.sessions`、`kill`，`Capabilities`/`Health`/`SessionInfo`；
   - ✅ `access.sql`：`StatementSplitter`（复制自 `dbcli`，同源用例）、`JdbcSqlExecutor`（多语句/出错即停/取消/超时/1 MB 截断）、
     `ConsoleIdentity`（`application_name` 打标）、`JdbcDrivers`（fat jar 显式注册驱动）；
   - ✅ ArchUnit 4 条边界规则；
   - ✅ **连接级错误态**：`StatementResult.errorState` 区分 08xxx；工作台显示「连接已断开 + 重连」，有端到端用例。
2. **SQL 工作台（P1）—— 壳已成立，功能待长**
   - ✅ `/sql`：CodeMirror 编辑器（Ctrl+Enter，执行前 `readValue` 取真值）、执行/取消、状态行、结果网格（类型 tooltip、1 MB 截断标记、
     **超过 1000 行自动切懒加载**）、**多标签（每标签独立连接）**、**导出 CSV / JSON（全量行、不截断、流式写盘 + 真实下载）**、
     **错误定位到行列**（解析服务端文案里的 `LINE n: … ^`，光标跳到出错处）、**左侧元数据树**（schema→表、列类型、插入到编辑器）；
   - ✅ **连接配置**：`~/.dbdesk/connections.json`（原子写）+ `/connections` 管理页 + 工作台下拉框（选中即重连）；
   - ✅ **本地历史**（`~/.dbdesk/sql-history.jsonl`，新→旧、连续去重、上限 200）+ **标签重命名/关闭**；
   - ✅ **应用壳**：`MainLayout`（AppLayout + SideNav），菜单由 `/capabilities` 驱动、顶栏 `/health` 5 s 轮询；
   - ✅ **实例页整合**：默认管理口来自连接配置、自动刷新（5 s 轮询）、控制台会话标注、终止（二次确认 + 端到端用例）；
   - **M1 到此收尾**：余下是"一页验证报告"；之后进入 M2（桶 A：调度器写接口等 37 人日）。
3. **前端构建固化（0.5 人日）**
   - `src/main/bundles/prod.bundle` 是构建缓存，跨构建会累积旧 chunk；已 gitignore，
     **发布前删缓存强制冷构建**（约 25–35 s）。CI 要么每次冷构建，要么把该目录纳入缓存键。
4. **里程碑验收总表 —— 已完成**：[dbdesk-acceptance-matrix.md](dbdesk-acceptance-matrix.md)（M0/M1/M2A/桶 B 的验收项与证据，开新里程碑前先看它）
5. **M0/M1 验证报告 —— 已完成**：一页报告见 [dbdesk-verification-report.md](dbdesk-verification-report.md)（结论、实测、验收线、风险、复现命令）。
6. **M2 桶 A（调度器）—— 已完成**（验证报告：[m2-verification-report.md](m2-verification-report.md)）
   - ✅ 插件能在默认服务端起来（参数大小写 / `sysaux` / `quartz` 三处修复，见 [m2-kickoff.md](m2-kickoff.md)）
   - ✅ 任务写接口 `create/update/delete`（`taskCrud=true`，局部更新 + 与内联任务同一套校验）
   - ✅ 控制台 `/scheduler`：run 列表（建/启停/丢弃）、任务表、建改删任务、登记调度、日志尾巴；菜单随 etl 能力显隐
   - ✅ 模板写接口（`templates=true`）+ 控制台项目下拉框/模板对话框
   - ✅ 跨 run 执行流水（`globalHistory=true`）+ 控制台历史区（时间范围/汇总/耗时/结果）
   - ✅ 模板整包导入（`zipImport=true`，控制台上传 zip，路径越界/zip 炸弹有防护）
   - ✅ HOP 就绪：`dbdesk/m2/Start-SchedulerInstance.ps1` 一条命令配好 `hop.runScript`+`projects/default`，`hop.ready=true`（桩模式只验链路）
   - ✅ 调度页增强：任务字段（启用/分组/顺序/描述）、run 详情行、日志按任务+行数筛选
---

## 12. M3 范围（2026-10-22 重新评审）

评审结论（需求方）：

| 候选 | 结论 | 理由 |
|---|---|---|
| 数据浏览 | 已有 | 元数据树 + SQL 结果网格 + 懒加载翻页已覆盖 |
| 数据编辑 | **不做** | AP 库以批量写入为主，逐格编辑价值低 |
| 监控图表 | **不做** | 内部系统，有 `/health` 与实例面板足够 |
| 导入 / 导出 | **做** | AP 场景的主要工作流 |

### M3-1 导入（CSV → 表）—— 已完成

- `access.sql.CsvImporter`：RFC 4180 子集解析、**COPY FROM STDIN 分块导入（默认）+ 失败块回落逐行**、两种错误策略、取消、预览；
  - 实测（1M 行、4 列）：**1.81 s（约 55 万行/秒）**；改造前逐行 INSERT 约 776 行/秒（1M 行 ≈ 21 分钟）；
  - 坏行仍能定位：某块 COPY 失败只回滚该块，再对这块逐行重放，报"第几行、错在哪"；
- `ui.ImportView`（`/import`）：上传或**服务器路径**（大文件免上传）、目标表/DDL 新建、分隔符/表头/NULL/编码/提交间隔/错误策略、预览、列映射、后台执行 + 取消 + 结果（成功/失败/耗时/前 20 条错误）；
- 测试：`CsvImporterTest`（6，真库）、`ImportViewTest`（1，浏览器全链路 + 库里行数核对）。

### M3-2 导出增强 —— 已完成

- 表级导出入口：元数据树选中表 → **"导出该表"**（`select * from schema.table`），复用同一套导出流程；
- 导出**取消 + 进度**：`ResultExporter` 每 1024 行检查取消、每 5 万行回报进度；界面有"取消导出"按钮，
  取消后明确显示"导出已取消（已写 N 行）"并删掉半截文件；
- 测试：`TableExportTest`（元数据树导出 + 真实下载 2 MB）、`ExportCancelTest`（百万行导出中点取消）、
  `ResultExporterTest#reportsProgressAndSupportsCancel`；控制台全量 **92** 全绿。

> **导出暂不接 COPY**：实测 100 万行 JDBC 14.1 s vs COPY 9.2 s（1.53x），收益不足以换来
> "只能导出单条 SELECT"的限制；等要做 Parquet 时再上 —— 那是唯一不往服务端落文件就能拿到 Parquet 的路径。

### M3-3 可选（未做）

> 验证报告：[m3-verification-report.md](m3-verification-report.md)（实测数据、取舍、验收证据、已知边界、复现）。

- 导出 INSERT SQL；Parquet（依赖 `COPY … TO STDOUT`）。

> **服务端缺陷（已修复，2026-10-22）**：长跑实例上，一批里出现坏值时客户端会收到 EOF 而不是
> `Conversion Error`。根因是"失败批处理在池连接上留下未关闭语句 → 池反复退役连接 → 累积到某条
> 脏连接上 Describe 失败 → 异常被静默吞掉并关连接"。修复：池改为"关语句 + `SELECT 1` 探活后复用"
> （探活失败才退役），连接级异常在关闭前先回 `XX000`。
> 详见 [pgwire-batch-eof-analysis.md](pgwire-batch-eof-analysis.md)。
> `CsvImporter` 仍逐行 `executeUpdate`，理由与缺陷无关：批量拿不到"第几行错"，且 autocommit 下批量非原子。

---

## 13. M5（定义上服务端）—— 待开工

范围与契约见 [m5-kickoff.md](m5-kickoff.md)：四类定义（数据集/图表/仪表板/门户）从本地文件搬到服务端，`/capabilities` 新增 `definitions` 能力，控制台按能力自动切换后端。