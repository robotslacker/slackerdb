# DbDesk 里程碑验收总表（M0 / M1 / M2A / 桶 B）

> **用途**：每次开新里程碑前先看这一张表，不必再靠回忆判断"哪些已经证明过了"。
> 每行 = 一个**可复跑的验收项** + 证据（测试类 / 报告 / 截图）+ 状态。
>
> 状态口径：`✅` 有自动化证据；`✅(手)` 只有真机手工证据（截图/命令输出）；`⏸` 明确延后；`—` 不涉及。

---

## 0. 总览

| 里程碑 | 范围 | 状态 | 权威报告 |
|---|---|---|---|
| **M0** | 可行性四问（构建渲染 / 100 万行取数与网格 / JS 包装件 / 启动器） | ✅ | [dbdesk-verification-report.md](dbdesk-verification-report.md) §2 |
| **M1** | 控制台可用：访问层、执行层、SQL 工作台、元数据、连接配置、应用壳、实例面板 | ✅ | 同上 §2 + [dbdesk-handoff.md](dbdesk-handoff.md) §3.7 |
| **M2 桶 A** | 调度器（ETL）：能力矩阵、插件启动、任务写接口、历史、模板、zip、HOP、控制台页面 | ✅ | [m2-verification-report.md](m2-verification-report.md) |
| **桶 B** | 契约夹具、`dbcli` 对齐、`dbproxy` 复核 | ✅（P-3 延后） | [javagui-server-contract.md](javagui-server-contract.md) 各节「实施状态」 |

---

## 1. M0（可行性）

| # | 验收项 | 证据 | 状态 |
|---|---|---|---|
| M0-V1 | 生产构建成功、浏览器可渲染、控制台无 error | 报告 §2-V1：jar 34.5 MB、构建 1:32 / 冷 35 s、首屏 242–636 ms | ✅ |
| M0-V2 | 100 万行取数 + 网格：首屏 ≤2 s、滚动 ≥50 fps、内存不随规模增长、1 MB 截断 | `M0GridMeasurementTest`（2）；报告 §2-V2：377–617 ms、53–56 fps、堆 0.97–1.03x、1,048,596 字符 | ✅ |
| M0-V3 | CodeMirror 6 / ECharts 5 可用、按需构建、JS ≤700 KB gzip | `M0JsComponentsTest`（1）；gzip 324.6 KB / 全站 596.3 KB | ✅ |
| M0-V4 | 一条命令启动、能复用已在跑的 dbserver | 启动器冒烟（报告 §2-V4）：复用分支 + 自起分支、413 ms | ✅(手) |

## 2. M1（控制台可用）

| # | 验收项 | 证据 | 状态 |
|---|---|---|---|
| M1-1 | `access.http`：能力/健康/会话/kill，非 2xx 抛带 `error` 的异常 | `ManagementClientTest`（5） | ✅ |
| M1-2 | `access.sql`：多语句切分、出错即停、取消、超时、1 MB 截断 | `StatementSplitterTest`（8）、`JdbcSqlExecutorTest`（7） | ✅ |
| M1-3 | 分页取数（LIMIT/OFFSET、深分页） | `JdbcPageSourceTest`（5） | ✅ |
| M1-4 | 结果导出 CSV/JSON：全量、不截断、真实下载 | `ResultExporterTest`（7）、`SqlWorkbenchTest#exportsCurrentQueryAsCsv`（真点下载） | ✅ |
| M1-5 | SQL 错误定位到行列（解析服务端文案） | `SqlErrorTest`（4）、`SqlWorkbenchTest#localizesErrorToLineAndColumn` | ✅ |
| M1-6 | 工作台：执行/取消/懒加载翻页/多标签/重命名关闭/历史回填 | `SqlWorkbenchTest`（8，含 5000 行翻页 `max id=4999`） | ✅ |
| M1-7 | 元数据树：schema→表→列、插入到编辑器 | `MetadataReaderTest`（3）、`MetadataPanelTest`（1） | ✅ |
| M1-8 | 连接配置：落盘、原子写、坏文件降级 | `ConnectionStoreTest`（8）、`ConnectionsViewTest`（1） | ✅ |
| M1-9 | 本地历史：顺序、去重、上限、坏行容忍 | `SqlHistoryStoreTest`（5） | ✅ |
| M1-10 | 连接级错误态：SQLState 08xxx → 横幅 + 重连 | `SqlWorkbenchTest#showsReconnectBannerWhenSessionIsKilled`（杀会话→横幅→重连恢复） | ✅ |
| M1-11 | 应用壳：能力驱动菜单、健康轮询、壳内导航 | `MainLayoutTest`（2） | ✅ |
| M1-12 | 实例面板：能力/健康/会话来自服务端、界面上真的 kill | `InstancesViewTest`（2） | ✅ |
| M1-13 | 访问层边界：不得依赖 Vaadin/Javalin/Spring | `ArchitectureTest`（4） | ✅ |

## 3. M2 桶 A（调度器）

| # | 验收项 | 证据 | 状态 |
|---|---|---|---|
| M2-1 | 能力矩阵：`runCrud/taskCrud/templateRead/templates/globalHistory/zipImport` 均 true，`sqlTask` 恒 false | `SchedulerContractApiTest`（18）；报告 §1 | ✅ |
| M2-2 | 插件能在默认服务端启动（参数大小写 / `sysaux` / `quartz`） | 报告 §4；`hop.ready`/`quartz.started` 实测 | ✅(手) |
| M2-3 | 任务写接口 create/update/delete（局部更新、共用校验） | `SchedulerContractApiTest#taskCrudRoundTrip/#taskCrudValidation`（201/409/404/400） | ✅ |
| M2-4 | 跨 run 执行流水（时间窗/过滤/limit/汇总） | `SchedulerContractApiTest#globalHistoryAcrossRuns` | ✅ |
| M2-5 | 模板写：读/上传/删除，先校验 JSON 后落盘，路径越界 400 | `SchedulerContractApiTest#templateUploadReadDelete/#templateRejectsTraversalAndBadJson` | ✅ |
| M2-6 | 模板 zip 整包导入（逐条目路径校验、条目/大小上限） | `SchedulerContractApiTest#zipImportProject/#zipImportRejectsTraversal` | ✅ |
| M2-7 | `hop.ready=true`（`hop.runScript` + `projects/default/`） | `dbdesk/m2/Start-SchedulerInstance.ps1` + 报告 §11 | ✅(手) |
| M2-8 | 控制台调度页：run/任务/日志/历史/模板/zip，菜单随能力显隐 | `SchedulerViewTest`（4） | ✅ |
| M2-9 | 静态路由不被 `{projectType}` 遮蔽 | `SchedulerContractApiTest#projectListRouteIsNotShadowed` | ✅ |

## 4. 桶 B（服务端配合）

| # | 验收项 | 证据 | 状态 |
|---|---|---|---|
| B-1 | 冻结契约夹具（`/capabilities`、`/health`、`/status`、`/scheduler/capabilities`）+「字段只增不减」diff | `CapabilitiesApiTest#endpointsMatchFixtures`、`SchedulerContractApiTest#capabilitiesMatchFixture` | ✅ |
| B-2 | C-4 `profiles.json`：共用模型/读写、原子写、旧格式迁移、坏文件降级 | `common`：`ProfileStoreTest`（7） | ✅ |
| B-3 | 控制台与 `dbcli` 用同一份 `profiles.json` | 控制台 `ConnectionStoreTest`（8，含旧格式）；`dbcli` `ConnectProfileTest`（2） | ✅ |
| B-4 | C-5 一致性夹具（type-names / statement-splitting）两侧同源 | `common` test-jar；`dbcli`/`dbdesk` 各 `ConsistencyTest`（2/2） | ✅ |
| B-5 | L-1 连接上报 `application_name=slackerdb-dbcli/<ver>` | `JdbcSqlExecutorApplicationNameTest`（4） | ✅ |
| B-6 | L-2 连接配置：`--connect-profile`（`--profile` 已被占用，记为偏差） | `ConnectProfileTest`（2）+ 契约 §6 | ✅ |
| B-7 | P-1/P-2 代理自身 `/capabilities`、`/status`（注册在 `/*` 之前） | `ProxyApiTest`（4） | ✅ |
| B-8 | P-3 代理多播公告（`role=proxy`） | — | ⏸ wave 4 可选，未做 |

---

## 4b. M3（导入/导出，2026-10-22 重新评审后的范围）

> 权威报告：[m3-verification-report.md](m3-verification-report.md)。

| # | 验收项 | 证据 | 状态 |
|---|---|---|---|
| M3-1 | CSV 导入：转义/换行/中文/NULL、列映射、错误策略、取消、预览；COPY 分块导入（1M 行 1.8 s）+ 失败块回落逐行 | `CsvImporterTest`（8，真库） | ✅ |
| M3-2 | 导入页全链路：服务器路径 → 选表 → 导入 → 库里行数对得上 | `ImportViewTest`（1，浏览器） | ✅ |
| M3-3 | 导出增强：元数据树"导出该表"、取消/进度（取消后删半截文件） | `TableExportTest`、`ExportCancelTest`、`ResultExporterTest#reportsProgressAndSupportsCancel` | ✅ |
| M3-4 | 导出 INSERT SQL / Parquet | — | ⏳ 可选（未做） |
| — | 数据编辑 / 监控图表 | — | 评审决定不做（AP 库场景价值低） |

> 导入**不用 JDBC batch**：批量拿不到"第几行错"，且 autocommit 下批量非原子。
> 另有一条已修复的服务端缺陷（批处理坏值 → EOF）：见 [pgwire-batch-eof-analysis.md](pgwire-batch-eof-analysis.md)。

## 4c. M4（图表 / 数据集 / 仪表板 / 门户）

| # | 验收项 | 证据 | 状态 |
|---|---|---|---|
| M4-1 | 数据集定义：命名查询 + `:name` 参数 + 列语义；存储原子写、坏定义跳过、同名保护 | `DatasetStoreTest`（7） | ✅ |
| M4-2 | 参数编译：`:name`→`?`（字符串/注释/`::` 不误伤）、只读校验、注入防护 | `DatasetCompileTest`（5） | ✅ |
| M4-3 | 执行：参数绑定与默认值、5000 行上限、截断标记、写语句拒绝 | `DatasetRunnerTest`（5，真库） | ✅ |
| M4-4 | 数据集页 `/datasets`：新建 → 试跑（出预览与推断列）→ 保存 → 刷新仍在 → 删除 | `DatasetsViewTest`（1，浏览器） | ✅ |
| M4-5 | 图表数据变换：分类顺序、分组拆分、聚合兜底、缺列报错 | `ChartDataTest`（5） | ✅ |
| M4-6 | ECharts option 生成（折线有坐标轴 / 饼图无坐标轴 / 失败给标题） | `ChartOptionsTest`（3） | ✅ |
| M4-7 | 图表编辑器 `/charts`：选数据集 → 类型/X/Y/分组 → 预览出 canvas → 保存 → 刷新仍在 | `ChartsViewTest`（1，浏览器） | ✅ |
| M4-8 | 仪表板定义：栅格坐标钳位、追加卡片、同名拒绝、坏文件降级 | `DashboardStoreTest`（5） | ✅ |
| M4-9 | 看板渲染：默认筛选、覆盖筛选、坏卡片不影响好卡片 | `DashboardDataTest`（3，真库） | ✅ |
| M4-10 | 看板页 `/dashboards`：加卡片 → 刷新出 canvas → 保存 → 刷新仍在 | `DashboardsViewTest`（1，浏览器） | ✅ |
| M4-11 | 门户：发布 → 只读页出图（无编辑器/无导航）→ 删除后链接失效 | `PortalStoreTest`（7）+ `PortalViewTest`（1，浏览器） | ✅ |
| M4-9 | 门户（只读路由 + token + 自动刷新） | — | ⏳ M4-4 |
| M4-6 | 仪表板（栅格布局 + 全局筛选 + 刷新） | — | ⏳ M4-3 |
| M4-7 | 门户（只读路由 + token + 自动刷新） | — | ⏳ M4-4 |

> 范围与设计决策见 [m4-kickoff.md](m4-kickoff.md)。

## 4d. M5（定义上服务端）

| # | 验收项 | 证据 | 状态 |
|---|---|---|---|
| M5-1 | `/definitions/{kind}` 五端点：CRUD 往返、未知 kind 400、非法 id 400、缺名 400、重名 409、过期 `If-Match` 409、超大 payload 413 | `DefinitionsContractApiTest`（3，dbserver） | ✅ |
| M5-2 | `/capabilities.features.definitions=true` 且契约夹具仍通过（只增不减） | `CapabilitiesApiTest`（5）+ `DefinitionsContractApiTest#capabilitiesAdvertiseDefinitions` | ✅ |
| M5-3 | 控制台 `DefinitionBackend`（file/server/auto，能力探测失败退回文件）+ 四类 Store 委托 | `ServerDefinitionBackendTest`（6，真服务端：CRUD/冲突/重名/四 Store/迁移） | ✅ |
| M5-4 | 本地定义导入服务端（幂等，冲突跳过并报告）+ `/definitions` 页面一键迁移 | `DefinitionMigration` + `ServerDefinitionBackendTest#migratesLocalFilesToServer` + 端到端实测（迁移 4 条→删本地文件→门户仍可开） | ✅ |

> 契约见 [m5-kickoff.md](m5-kickoff.md)。

## 4e. M6（门户对外：生命周期 / 访问日志）

| # | 验收项 | 证据 | 状态 |
|---|---|---|---|
| M6-1 | 门户过期/撤销：`usableAt/statusAt`、解析失败按过期、撤销保留记录 | `PortalLifecycleTest`（5） | ✅ |
| M6-2 | 门户页失效原因可区分（过期 vs 撤销），且不渲染图表 | `PortalLifecycleViewTest`（1，浏览器，canvas=0） | ✅ |
| M6-3 | 访问日志服务端接口：写入 204、按 portalId 过滤、limit 钳位、缺 portalId 400 | `PortalAccessApiTest`（2） | ✅ |
| M6-4 | 访问日志控制台双后端（服务端/文件），坏行跳过、写失败不影响渲染 | `PortalLifecycleTest#accessLogFileBackend`（+ 端到端手测） | ✅ |
| M6-5 | 独立日志查看页 `/portal-access`（按门户过滤、条数档位） | `PortalAccessViewTest`（1，浏览器：打开门户→日志页出现该条） | ✅ |

> 范围与接口见 [m6-kickoff.md](m6-kickoff.md)。

## 5. 回归口径（跑哪一条命令）

```powershell
# 控制台（80 个用例；不含调度页时 4 条自动跳过）
mvn -B -Pdbdesk -pl dbdesk -am test `
  "-Ddbdesk.ui.url=http://127.0.0.1:8090/" `
  "-Ddbdesk.it.url=jdbc:postgresql://127.0.0.1:4409/m0" `
  "-Ddbdesk.management.url=http://127.0.0.1:8409"

# 调度器契约（18）
mvn -B -pl plugin-scheduler -am test "-Dtest=SchedulerContractApiTest" "-Dsurefire.failIfNoSpecifiedTests=false"

# 调度页（要带插件的实例 + 控制台 8091）
mvn -B -Pdbdesk -pl dbdesk -am test "-Ddbdesk.scheduler.ui.url=http://127.0.0.1:8091/" "-Dtest=SchedulerViewTest"

# 契约夹具 / 代理 / CLI
mvn -B -pl dbserver -am test "-Dtest=CapabilitiesApiTest" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn -B -pl dbproxy  -am test "-Dtest=ProxyApiTest" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn -B -pl dbcli   -am test "-Dtest=ConsistencyTest,ConnectProfileTest,JdbcSqlExecutorApplicationNameTest" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn -B -pl common  test "-Dtest=ProfileStoreTest"
```

> `dbdesk` 依赖 `common`：单独 `-pl dbdesk` 会因为拿不到 `slackerdb-common` 报依赖错误，**必须带 `-am`**（或在本地 `install` 过 common）。

---

## 6. 已知未覆盖 / 风险（与三份报告一致）

| # | 项 | 影响 | 处置 |
|---|---|---|---|
| 1 | 帧率与首屏数字来自本机软件渲染 | 换机器会有偏差 | 结论按"数量级"引用，不按绝对值承诺 |
| 2 | UI 测试借系统 Edge | CI 上版本漂移 | 需要时固定浏览器镜像 |
| 3 | 调度器无鉴权、Quartz 非持久化 | 公网部署需前置网关；重启靠 `/state/lost` 恢复 | 契约 §P/§J 已记录 |
| 4 | HOP 桩只验链路 | 真实 ETL 需真 HOP | 报告 §11 已注明 |
| 5 | P-3 代理公告未做 | 平台无法自动发现代理 | wave 4 可选，明确延后 |
| 6 | 工作区文件损坏（已修复 7 个） | `git status` 会骗人 | handoff §7 坑表：先删再 `git checkout` |
