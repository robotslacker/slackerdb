# DbDesk 交接文档（会话存档 / 新环境重启入口）

> **最后更新**：2026-10-21（新环境复验：M0-V1 闭环 + Playwright 骨架落地）
> **适用仓库状态**：slackerdb **0.2.2**，HEAD = `dc872cd prepare for dbdesk.`（`dbdesk` 骨架与 `.gitignore`、根 pom profile **已入库**）；`dbdesk-docs/` 与新增的 UI 冒烟测试**未提交**。
> **本文定位**：给人看的"从哪继续"；不是接口契约（那是 [javagui-server-contract.md](javagui-server-contract.md)），也不是计划（那是 [dbdesk-final-plan.md](dbdesk-final-plan.md)）。
> 会话原文无法逐字保存，这里按**轮次记录结论与产出**，并保证每条结论都能在仓库里找到证据。

---

## 0. 三分钟上手（新环境）

**前置**：JDK **21**（实测 21.0.10）、Maven **3.9+**（实测 3.9.16）、Node **24.x**（实测 v24.22.1；**M0-V3 之前不需要**）、能访问 Maven 镜像（本机已在 `~/.m2/settings.xml` 把 central 镜像到 aliyun）。

```powershell
# 1) 构建控制台（首次要下 Vaadin 25 依赖，约 5 分钟；之后热构建 1.5 分钟）
mvn -B -Pdbdesk -pl dbdesk -am -DskipTests package

# 2) 跑控制台
java -jar dbdesk/target/slackerdb-dbdesk-0.2.2.jar --server.port=8090
#    → GET http://127.0.0.1:8090/ 应为 200（Vaadin 引导页）

# 3) 浏览器冒烟（另开终端；用系统 Edge，不下载 Chromium）
mvn -B -Pdbdesk -pl dbdesk test "-Ddbdesk.ui.url=http://127.0.0.1:8090/"
#    → 断言 h1=DbDesk、按钮往返、0 控制台错误；截图 dbdesk/target/ui-smoke.png

# 4) 起一个 dbserver（V2 取数实验用）
java -jar dbserver/target/slackerdb-dbserver-0.2.2-standalone.jar start `
     --port 4409 --portX 8409 --data m0 --data_dir dbdesk/target/m0db

# 5) 重跑取数探针（1M 行 × 50 列）
java -cp "$env:USERPROFILE\.m2\repository\org\postgresql\postgresql\42.7.2\postgresql-42.7.2.jar" `
     dbdesk\m0\FetchProbe.java 127.0.0.1 4409 m0
```

> 沙箱收紧（只读/只许写工作区）时，才需要 `-Dmaven.repo.local=<工作区内目录>` 与 `-Duser.home=<工作区内目录>`；
> 本机现在是完全访问，直接用默认 `~/.m2` 与 `~/.vaadin`，**不需要**旧文档里的 `.m2dbdesk` / `.home`。

---

## 1. 当前状态一览

| 组件 | 状态 | 位置 / 证据 |
|---|---|---|
| **服务端配合（桶 B）** | **已完成 ≈12 / 17 人日**，已提交 | `CapabilitiesApiTest`、`SchedulerContractApiTest`、`ProxyApiTest` 增补；契约见 [javagui-server-contract.md](javagui-server-contract.md) §11 |
| 服务端契约文档 | 已冻结并实测 | 同上（含 0.2.2 行号锚点） |
| 桶 B 剩余 | **已完成**：契约夹具（C-4/C-5）+ `dbcli` L-1/L-2/L-3；`dbproxy` P-1/P-2 复核通过；P-3 多播公告按 wave 4 可选、未做 | 见 §8 未决 |
| 桶 A（调度器写接口等 37 人日） | 未动，排 M2 | [dbdesk-final-plan.md](dbdesk-final-plan.md) §6 |
| **dbdesk 骨架** | **已提交**（`dc872cd`） | `dbdesk/pom.xml`、`DbDeskApplication`、`MainView`、`application.properties`；根 pom 的 `<profile id="dbdesk">` |
| **M0-V1**（Vaadin 25 + SB4 构建） | **✅ 完成（含浏览器断言）** | 见 §3.2 |
| **M0-V2**（Grid 取数） | **✅ 完成**（首屏 377 ms / 53.1 fps / 堆持平 / 1MB 截断 / 深分页到 999,999） | 见 §3.3 |
| M0-V3（CodeMirror + ECharts 包装件） | **✅ 完成**（Vite/npm 构建已打通） | `jsbridge/SqlEditor`、`jsbridge/ChartView`、`frontend/src/{sql-editor,chart-view}.ts`、`M0JsComponentsTest` |
| M0-V4（启动器 + Playwright） | **✅ 完成** | `launcher/Launcher`（可执行 jar 的主类）+ `MainViewSmokeTest` / `M0JsComponentsTest` |
| **M1 第一块**（能力/健康/会话/终止 + ArchUnit） | **✅ 完成** | `access/http/ManagementClient` + `ui/InstancesView`（`/m1-ops`）+ `ArchitectureTest` |
| **M1 第二块**（执行层 + SQL 工作台） | **✅ 完成** | `access/sql/*` + `ui/{AppShell,QueryPanel,SqlWorkbenchView}`（`/sql`），见 §3.7 |
| **M2 桶 A**（调度器） | **✅ 完成** | [m2-verification-report.md](m2-verification-report.md) |
| **桶 B**（契约夹具 / CLI 对齐 / 代理复核） | **✅ 完成**（P-3 多播公告延后） | [javagui-server-contract.md](javagui-server-contract.md) 各节「实施状态」 |
| **M3**（导入 / 导出；编辑与监控不做） | **✅ 完成**（1M 行导入 1.9 s；表级导出 + 取消/进度） | [m3-verification-report.md](m3-verification-report.md) |
| **M4-1**（数据集层 + 数据集页） | **✅ 完成**（列表/新建/试跑/推断列/保存/删除；17 个后端用例 + 1 个浏览器用例） | [m4-kickoff.md](m4-kickoff.md) |
| **M4-2**（图表编辑器 + ECharts 渲染） | **✅ 完成**（8 个纯逻辑用例 + 1 个浏览器用例；预览真出 canvas） | [m4-kickoff.md](m4-kickoff.md) |
| **M4-3**（仪表板 + 全局筛选） | **✅ 完成**（栅格布局、逐卡渲染、筛选下发；3+5 用例 + 1 浏览器用例） | [m4-kickoff.md](m4-kickoff.md) |
| **M5**（定义上服务端） | **✅ 服务端+控制台两端完成**（`/definitions/{kind}` 五端点 + `DefinitionBackend` 四 Store 委托 + 幂等迁移） | [m5-kickoff.md](m5-kickoff.md) |
| **M6**（门户对外） | **✅ M6-1/M6-2 完成**（过期/撤销 + 访问日志；服务端接口与页面行为都有用例） | [m6-kickoff.md](m6-kickoff.md) |
| **M4-4**（数据门户） | **✅ 完成**（只读 `/portal/{token}`、自动刷新、删除即失效；7+1 用例） | [m4-kickoff.md](m4-kickoff.md) |
| 文档 | 17 份（1 交接 + 1 最终计划 + 1 验收总表 + 3 验证报告 + 1 缺陷分析 + 1 契约 + 1 基线 + 8 参考/历史） | §9 文档地图 |

---

## 2. 关键结论（含数字，可直接引用）

### 2.1 技术栈与基线

- **Vaadin 25.3.2 + Spring Boot 4.1.1（仅 dbdesk） + Java 21**；仓库其余模块仍是 Spring Boot 3.5.14。
- 仓库 0.2.2 已把**整仓**抬到 Java 21（`maven.compiler.release=21`，HOP 2.19 的硬前提）；`dbdriver` 仍产出 Java 17 字节码。
- Vaadin 24 的免费维护**已于 2026-06-16 结束**，所以走 25 线。
- 依赖可达性已实测：`vaadin-bom:25.3.2` / `vaadin-spring-boot-starter:25.3.2` / `spring-boot-dependencies:4.1.1` 均可从 aliyun 解析。

### 2.2 构建与离线

- **当前阶段离线构建不需要 Node/npm**：Vaadin 25 对"无自定义前端代码"的项目使用**预编译平台 bundle**（构建日志 "A production mode bundle build is not needed"）。
- 删掉 `frontend/generated`（470 个文件）后，`mvn -o` **11.9 s 全量重建**，文件数与产物完全一致 → 生成物可以放心 gitignore。
- **转折点**：一旦加入 CodeMirror/ECharts（M0-V3），Vaadin 会真的跑 Vite/npm → **离线构建就需要 Node + npm 源**（内网建议 Verdaccio/Nexus 代理 + 镜像预装 Node）。运行时永远不需要 Node。
- **转折点已经发生**（M0-V3 落地后）：首次前端构建 **168 s**（npm install + Vite），增量 **28–35 s**；jar 从 **34.6 MB → 40.1 MB**；构建日志改成 `A production mode bundle build is needed` + `Using globally installed Node.js version 24.22.1`。**运行时仍然不需要 Node**。

### 2.3 取数策略（M0-V2 实测，1,000,000 行 × 50 列）

| 方案 | 首行 | 全量 | 吞吐 | 客户端内存 |
|---|---|---|---|---|
| 游标 `autoCommit=false` + fetchSize=500 | 532 ms | 24.5 s | 2.04 M 单元格/秒 | 峰值 218 MB → 读完后 20 MB（真流式） |
| 游标 fetchSize=5000 | 574 ms | 22.8 s | 2.19 M 单元格/秒 | 同上 |
| `LIMIT/OFFSET` 500 行/页 | — | 每页 18 ms（offset=0）→ 24 ms（offset=999k） | — | 恒定 |
| WS `/sql/ws` 分页 | 未测（M1 不用异步面板） | — | — | — |

**结论**：首屏与滚动用 `LIMIT/OFFSET`（深分页只放大 **1.3x**，与 PG 的经验相反）；导出/全量用游标；**不需要服务端补 portal 支持**。首行 532 ms 是查询本身开销，UI 必须有 loading 态。

> **2026-10-21 本机复测（同一探针、同一数据形状，机器更快）**：游标 fetchSize=500 首行 **343 ms** / 全量 **11.8 s**
> （4.25 M 单元格/秒）；fetchSize=5000 首行 359 ms / 全量 **11.1 s**；`LIMIT/OFFSET` 500 行/页
> **11–14 ms**（offset 0 / 100k / 500k / 999k），深分页放大 **1.0x**；`count(*)` 2–65 ms。
> **结论不变，绝对数字随机器变一倍** —— 报告里引用时写明机器。

### 2.4 服务端在施工中顺带修掉的三个真缺陷

1. **Javalin 404 error handler 覆盖端点显式写的 JSON**（`/sessions/{id}/kill` 返回 HTML）→ 改为"已有响应体不覆盖 + API 前缀走 JSON"。
2. **`SET application_name` 走 Parse（扩展协议）且被 `SQLReplacer` 丢弃** → 在三处替换前截留，`/status` 才有会话来源。
3. **Quartz 实例名写死导致同 JVM 多实例共享调度器** → 实例名改 `<pid>-<seq>`（可 `-Dslackerdb.scheduler.instanceName=` 覆盖）。

### 2.5 本机环境事实（2026-10-21 复验，可直接照抄进报告）

| 项 | 实测值 |
|---|---|
| JDK | **21.0.10**（Oracle，`C:\Softwares\jdk-21.0.10`） |
| Maven | **3.9.16**（`C:\Softwares\apache-maven-3.9.16`） |
| Node / npm | **v24.22.1 / 11.19.1**（`C:\Program Files\nodejs`，**不在默认 PATH 里**，命令行需显式加） |
| Git | 2.47.1.windows.2，分支 `master`，HEAD `dc872cd` |
| 浏览器 | **Edge 138.0.3351.121**（Playwright 直接驱动它，不下载 Chromium） |
| Maven 镜像 | `~/.m2/settings.xml`：central → **aliyun public**。实测同一构件 155 KB/s（central）vs 1.3–2.3 MB/s（aliyun），**慢 8–9 倍** |
| 本地仓库 | `~/.m2/repository`（默认，未隔离） |

### 2.6 本轮踩到的两个真问题（都已修，都能复现）

1. **JUnit 平台版本被 Spring Boot 4 的 BOM 顶到 6.0.3，与父 pom 的 jupiter 5.12.2 混搭 → surefire 直接 NPE**
   现象：`Tests run: 0` + `There was an error in the forked process` + dump 里 `LauncherAdapter.executeWithCancellationToken` 的 NPE。
   根因：`dbdesk` 的 `dependencyManagement` 导入了 `spring-boot-dependencies:4.1.1`，它把 `junit-platform-*` 管到 6.0.3；父 pom 又把 `junit-jupiter` 钉在 5.12.2 → 解析出 `jupiter 5.12.2 + platform-engine 6.0.3 + launcher 1.12.2` 的混合组合。
   修复：在 `dbdesk/pom.xml` 的 `dependencyManagement` 里显式钉住 `junit-platform-{engine,commons,launcher}=1.12.2`（`<junit-platform.version>`）。**这是本模块独有的坑**（只有它导 SB4 BOM）。

2. **Playwright Java 首次 `Playwright.create()` 就去下载 ~180 MB Chromium，内网必卡**
   现象：日志停在 `Downloading Chrome for Testing 147.0.7727.15 … 0% of 179.4 MiB`，实测 ~170 KB/s，等于 17 分钟；**即使 `executablePath` 已指向系统 Edge，仍然会下载**（下载发生在 `create()`，不在 `launch()`）。
   修复：`Playwright.create(new CreateOptions().setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD","1")))` + `LaunchOptions.setExecutablePath(系统 Edge)`。之后：`create()` 1 s 内完成、Edge 启动 **169–239 ms**。

### 2.7 明确不做（已决策，别再翻案）

数据写回/单元格编辑、报表表达式语言、报表屏幕分页、可视化报表设计器（M4 可选）、Quartz 持久化、HOP 体检向导、管理端口鉴权、**脱敏**、MCP 宿主式纳管、独立 client jar。

---

## 3. 进度明细（M0）

### 3.1 M0 四项与状态

| # | 项 | 状态 |
|---|---|---|
| 1 | Vaadin 25 + Spring Boot 4.1 生产构建 + 启动 + **浏览器渲染断言** | **✅ 完成** |
| 2 | Grid 懒加载 + JDBC 取数（100 万行/50 列/1MB 截断） | **✅ 完成** |
| 3 | CodeMirror 6 + ECharts 5 包装件 | **✅ 完成**（首次 Vite 168 s / 增量 28–35 s；gzip 324.5 KB） |
| 4 | 启动器 + Playwright 端到端 | **✅ 完成**（启动器即 jar 主类；Playwright 4 个测试类全绿） |

### 3.2 V1 已取得的数字

- 模块构建 **1 分 56 秒**（热缓存）/ 冷构建 2 分 59 秒。
- 产物 **34.6 MB** 可执行 jar；内嵌 **Tomcat 11.0.24**；运行时 Java **21.0.10**。
- 生产 bundle：`target/classes/META-INF/VAADIN/{config,webapp}`（`config/stats.json` 存在）。
- **Node 使用情况**：复用系统 **v24.19**，未下载、未生成 `node_modules`/`package.json`。
- **`GET /` → HTTP 200，1764 字节，含 VAADIN 引导页**；`DbDesk` 文本是客户端渲染，断言留给 V4 的 Playwright。

**2026-10-21 新环境复验（V1 到此才算真的闭环）**

- 构建：在线 **1 分 32 秒**，jar **34.6 MB**（与旧数字完全一致）；构建日志 `A production mode bundle build is not needed`（仍不依赖 Node）。
- 启动：`java -jar` → **1 秒内 HTTP 200**；日志提示未声明 `AppShellConfigurator`，Vaadin 自动套用 **Aura** 主题（无害，M1 做壳时再显式声明）。
- 浏览器断言：`MainViewSmokeTest`（Playwright + 系统 Edge **138.0.3351.121**，headless）→ **导航→h1 可见 406–636 ms**、`h1=DbDesk`、点"验证交互"后 "交互正常（…）" 出现、**控制台 error 0 / 未捕获异常 0**（唯一 404 是 favicon）。
- 证据：`dbdesk/target/ui-smoke.png`（1280×800；页面上能直接看到 `Java 21.0.10 · Vaadin Flow 25.3.3`）。
- 备注：运行时 Flow 是 **25.3.3**（BOM 25.3.2 的补丁版），不是 25.3.2 —— 报告里别写成 25.3.2。

### 3.3 V2 已完成（2026-10-21，本机实测）

**取数（探针重跑，本机比上一台机器快一倍）**

| 方案 | 首行 | 全量 | 吞吐 | 备注 |
|---|---|---|---|---|
| 游标 fetchSize=500 | **343 ms** | **11.8 s** | 4.25 M 单元格/秒 | 堆 +196 MB 后回落 |
| 游标 fetchSize=5000 | 359 ms | 11.1 s | 4.52 M 单元格/秒 | 与 500 差 6% |
| `LIMIT/OFFSET` 500 行/页 | — | **11–14 ms/页**（offset 0/100k/500k/999k） | — | 深分页放大 **1.0x** |
| `count(*)`（1M 行） | — | 2–65 ms | — | 够快，可以放在"加载"里 |

**网格（`DataProvider.fromCallbacks` + LIMIT/OFFSET，100 万行 × 50 列）**

| 指标 | 实测 | 验收线 |
|---|---|---|
| 首屏（点"加载"→首行可见） | **377 ms** | ≤ 2000 ms |
| 滚动帧率（4 px/帧 ≈ 240 px/s，连续 10 s） | **53.1 fps**（531 帧） | ≥ 50 |
| 滚动 10 s 的 JS 堆增量 | **−7.9%**（15 → 14 MB） | < +30% |
| 1M vs 100k 滚动后的堆比 | **0.97x**（各 14 MB） | < 1.30x |
| 深分页正确性 | 跳到末尾可见 id = **999,999** | 不许静默错行 |
| 单值 2 MB 截断 | 2,000,000 → **1,048,596** 字符 + `…[已截断，原长 2000000 字符]` | 1 MB 截断 |

**帧率随滚动速度的变化**（同一页，5 s 采样，软件渲染）：

| 每帧像素 | 近似速度 | 1M 行 fps | 100k 行 fps | 每秒翻过行数（1M / 100k） |
|---|---|---|---|---|
| 4 px | 240 px/s | **54.5** | **54.6** | 66 / 7 |
| 10 px | 600 px/s | 48.3 | 47.8 | 145 / 15 |
| 20 px | 1200 px/s | 38.2 | 39.5 | 240 / 23 |

> **结论**：帧率由"**每帧新渲染多少行**"决定，与总行数无关 —— 1M 与 100k 在同一像素速度下几乎一模一样，
> 差别只在每秒翻过的行数（10 倍）。这正好证明**懒加载成立**：客户端不会因为总量大而变慢。

**三个口径提醒（写报告时别踩）**

1. **不要写死"40 px/帧"**：Vaadin 把 1M 行的滚动空间压缩到 ~3.3 px/行，40 px/帧 等于每帧跳 12 行，
   测出来只有 27 fps —— 那不是产品慢，是压力测试。
2. **headless + `--disable-gpu` 的 rAF 被钉在 ~60 Hz**，所以 53–55 fps 就是"基本不掉帧"；
   开 GPU 的 headless 会跑出 148 fps（无 vsync），**不能**当验收数字。
3. 真实滚动条位置与行号是**压缩映射**的（3.3 px/行），别用 scrollTop 直接推行号。

**验证夹具**：`m0_probe`（100 万行 × 50 列）+ `m0_big`（200 万字符），由 `dbdesk/m0/FetchProbe.java` 建；
数据落在 `dbdesk/target/m0db`，`mvn clean` 后会消失，重测前先重跑探针。

**落地代码**：`access/{JdbcPageSource,QueryPage,SqlColumnTypes}` + `ui/M0GridView`；
测试 `JdbcPageSourceTest`（5/5，187 ms）、`M0GridMeasurementTest`（2/2，~41 s）、`MainViewSmokeTest`（1/1）。

### 3.4 V3 两个 JS 包装件（2026-10-21 完成）

| 项 | 实测 |
|---|---|
| 依赖 | CodeMirror **6.0.2** + `@codemirror/lang-sql` **6.10.0**；ECharts **5.6.0**（按需：bar/line/pie + grid/legend/title/toolbox/tooltip + canvas 渲染器） |
| 构建 | **首次（要下载 npm 包）：168 s**；清掉 bundle 缓存后的冷构建 **35 s**（其中 Vite 28.5 s，npm 缓存已热）；日常增量 **28–35 s** |
| 构建机要求 | Node **v24.22.1**（在 `C:\Program Files\nodejs`，**不在 PATH**，命令前需 `$env:PATH = "C:\Program Files\nodejs;" + $env:PATH`）；npm 源可达（npmjs 1.3 s、npmmirror 0.3 s 都通） |
| 产物 | 两个包装件打在同一 vendor chunk：**988.7 KB raw / 324.6 KB gzip**（验收线 700 KB，**达标**）；**整个 webapp 的 JS 只有 11 个文件、合计 596.3 KB gzip**；jar **34.5 MB** |
| 验收 | `M0JsComponentsTest`：行号 8 行、**Ctrl+Enter 回到服务端**（"运行：select id, c1, c2, c3, c4"）、ECharts canvas **1248×360**、控制台 error **0** |

**一个必须知道的缓存坑**：Vaadin 把生产 bundle 缓存成 `dbdesk/src/main/bundles/prod.bundle`（zip）。
命中缓存时构建只要 8 s，但**它会跨多次构建累积旧的 chunk** —— 实测攒了 4 份一模一样的 988 KB chunk，
jar 从 34.5 MB 涨到 40 MB、JS gzip 从 596 KB 涨到 3.4 MB。现在已把该目录加进 `.gitignore`，
**发布前删掉它强制冷构建**（35 s，可接受）。

**两个必记的坑**

1. **Ctrl+Enter 会被 CodeMirror 默认键位抢走**：`basicSetup` 里 `Mod-Enter` 绑的是 `insertBlankLine`，
   自己的 keymap 必须 `Prec.highest(keymap.of([...]))`，否则永远收不到回调（现象：按了没反应，光标多一空行）。
2. **Jackson 是 3.x**：Spring Boot 4 起包名是 `tools.jackson.databind.ObjectMapper`，
   `com.fasterxml.jackson.*` 在这个模块**编译不过**（`vaadin-dev` 只带 yaml 那个 dataformat）。

### 3.5 V4 启动器（2026-10-21 完成）

可执行 jar 的主类改成 `org.slackerdb.dbdesk.launcher.Launcher`：探测 pgwire 端口 → **已在跑就复用**；
没跑就按 `--server-*` 起一个并等就绪；`--no-browser` 给 CI；其余参数原样转交 Spring Boot。

| 场景 | 实测 |
|---|---|
| dbserver 已在 4409 | 打印"复用（不重复启动）"，控制台 8092 **1 s 内 200**，dbserver 未被重启 |
| 没有 dbserver | 自动起 `dbserver … start --port 4409 --portX 8409 --data m0 --data_dir …`，就绪后控制台 **1 s 内 200** |
| 浏览器冒烟（对启动器起的 8092） | **413 ms** 首屏、`h1=DbDesk`、0 控制台错误 —— 绿 |

**已知边界**：硬杀（`Stop-Process` / TerminateProcess）不会触发 shutdown hook，会留下一个 dbserver 孤儿进程；
只有正常 Ctrl+C / SIGTERM 才收尸。M1 若要做"关窗即退出"，得配 pid 文件 + 下次启动清理。

---

### 3.6 M1 第一块：access.http + 实例面板 + ArchUnit（2026-10-22 完成）

**落地**

| 层 | 内容 |
|---|---|
| `access/http` | `ManagementClient`（`/capabilities`、`/health`、`/status.sessions`、`POST /sessions/{id}/kill`）、`Capabilities`/`Health`/`SessionInfo` record、`ManagementException`（带 httpStatus/retCode/retMsg，`transportFailure()` 区分"连不上"与"服务端说没有"）。5 s 超时，JDK `HttpClient`，无新增运行时依赖 |
| `ui/InstancesView`（`/m1-ops`） | 能力摘要、健康红/绿、**菜单显隐由 `plugins[].contributes.etl` 驱动**、会话表、终止按钮（`ConfirmDialog` 二次确认，控制台自己的会话会提示） |
| `ArchitectureTest` | 4 条规则：`access` 不 import Vaadin/Spring/Javalin；`ui` 不出现 `HttpClient`/`DriverManager`；`@JsModule`/`@CssImport` 只能在 `jsbridge`；`launcher` 不碰 Vaadin 组件 |

**验证**：`ManagementClientTest` **5/5**（含"杀不存在的会话 → 404"与"连不上 → transportFailure"两条负路径）、
`InstancesViewTest` **1/1**（测试自己开一条 `ApplicationName=dbdesk-ui-test` 的 JDBC 连接，断言它出现在会话表里 ——
证明表格不是假数据）、`ArchitectureTest` **4/4**。截图 `dbdesk/target/m1-instances.png`。

**新增的坑**

1. **Node 不在 PATH 时 Vaadin 会去 nodejs.org 下自己的 Node**：实测卡在
   `Downloading https://nodejs.org/dist/v24.21.0/…`。构建前必须
   `$env:PATH = "C:\Program Files\nodejs;" + $env:PATH`（日志里出现 `Using globally installed Node.js version 24.22.1` 才对）。
2. **`ConfirmDialog` 会引入新的前端 import**（`@vaadin/confirm-dialog`），触发一次真 Vite 构建（约 28 s）——
   加一个 Vaadin 组件不等于"零成本"，前端产物会变。

### 3.7 M1 第二块：执行层 + SQL 工作台（2026-10-22 完成）

**落地**

| 层 | 内容 |
|---|---|
| `access/sql` | `StatementSplitter` + `LexicalScanner`（复制自 `dbcli`，同源用例钉住）、`JdbcSqlExecutor`（多语句、出错即停、取消、超时、1 MB 截断、`ApplicationName` 打标）、`StatementResult` |
| `access` | `ConsoleIdentity`（`slackerdb-console/<ver>` 打标，会话面板据此认自己）、`JdbcDrivers`（fat jar 里显式注册驱动） |
| `ui` | `AppShell`（`@Push` + Aura）、`QueryPanel`（编辑器/执行/取消/**导出 CSV·JSON**/结果网格）、`SqlWorkbenchView`（`/sql`，连接栏 + **多标签**；每个标签是独立连接） |

**验证**：`StatementSplitterTest` **8**、`JdbcSqlExecutorTest` **7**、`ResultExporterTest` **7**、`SqlErrorTest` **4**、`MetadataReaderTest` **3**、`ConnectionStoreTest` **8**、`SqlHistoryStoreTest` **5**、
`SqlWorkbenchTest` **8**（执行、翻页、错误定位、历史回填、多标签、重命名/关闭、导出真下载、断线重连）、`MetadataPanelTest` **1**、`ConnectionsViewTest` **1**、`MainLayoutTest` **2**（能力驱动的菜单/健康点、壳内导航）、`InstancesViewTest` **2**（能力/健康/会话来自服务端、**界面上真的杀掉一个会话**）；
全量 **74/74**（18 个测试类）。截图 `dbdesk/target/m1-metadata.png`、`m1-connections.png`。

**结果集分页**：一次执行先取前 1000 行渲染；如果命中上限，后台再查一次 `count(*)`，然后把网格换成
`DataProvider.fromCallbacks` + `JdbcPageSource`（LIMIT/OFFSET）—— 滚动到底会自动取后续页，
状态行显示"共 N 行（可滚动加载）"。统计失败时降级为"仅显示前 1000 行，可导出全部"。

**错误定位**：服务端**只在错误文案里**给行列（pgwire 的 `Position` 恒为 0，实测），
格式是 DuckDB 的 `LINE n: <片段>` + 下一行插入符 `^`。`SqlError.parse` 解析出 line/column，
状态行显示"第 k 条失败（第 L 行第 C 列）"，并把编辑器光标移到该位置（`SqlEditor.setCursor`）。
解析不出位置时只显示消息，**不猜**。

**元数据**：走标准 `information_schema`（`tables` / `columns`），过滤
`information_schema`、`pg_catalog`、`duck_catalog`、`system`。左侧 `TreeGrid`（schema → 表，默认展开）+
选中表的列（`Grid`：列名/类型/可空）+「插入到编辑器」（追加 `select * from <schema>.<table> limit 100;`）。
列是选中后再查，避免启动时 N+1。

**连接配置**：`ConnectionProfile`（name / jdbcUrl / managementUrl）+ `ConnectionStore`
（`~/.dbdesk/connections.json`，**原子写**：写 `.tmp` 再 ATOMIC_MOVE；坏文件退回默认值而不是抛异常）。
`/connections` 页做增删改查；SQL 工作台顶部有「已保存的连接」下拉框，选中即重连。可用
`-Ddbdesk.connections.file=…` 覆盖存储路径（CI/测试用）。

**本地历史 + 标签管理**：执行成功的脚本追加到 `~/.dbdesk/sql-history.jsonl`（一行一条，
连续重复不记，上限 200 条，超出整体重写一次；`-Ddbdesk.history.file=…` 可覆盖）。
工作台「历史」按钮弹出最近 50 条，选中回填编辑器；标签支持重命名（对话框）与关闭（关完最后一个自动补一个）。

**应用壳（M1 后半段）**：`MainLayout`（`AppLayout` + `SideNav`）挂住 `/sql`、`/m1-ops`、`/connections`。
左侧菜单**由 `/capabilities` 驱动**：服务端没声明 `plugins[].contributes.etl` 就不渲染「ETL 调度」；
顶栏状态点来自 `/health`（5 s 轮询，`setPollInterval` + `PollEvent`），旁边一行显示
`apiVersion · accessMode · ETL:显示/隐藏 · 插件数`。

**实例页整合**：默认管理口取连接配置第一条；勾「自动刷新（5 s）」走 `setPollInterval` + `PollEvent`；
会话表的「来源」列把 `application_name` 以 `slackerdb-console/` 开头的标成「（本机控制台）」，避免误杀；
终止走二次确认对话框，**杀完要轮询到会话真的消失再刷表** —— 服务端把会话从 `/status` 摘掉有延迟（实测 0.5~2 s），立刻刷新还会看到它。

**连接级错误态**：`StatementResult` 带上 `SQLState`；08xxx（连接断了/被杀）不再算"执行失败"，而是红色横幅
「连接已断开（SQLState 08006）」+「重连」按钮（丢掉执行器与翻页源，下次执行重建连接）。
端到端用例：用管理口把控制台自己的 JDBC 会话杀掉 → 再执行 → 横幅出现 → 重连后继续跑通。

**导出与界面预览的差别（写清楚，别混）**：界面为了不撑爆浏览器会**截断 1 MB 单值**、最多取 **1000 行**；
导出是**重跑最后一条查询 + 流式写盘**，不截断、不限行（1M×50 约 12 s）。CSV 带 UTF-8 BOM（Excel 中文不乱码），
JSON 是"一行一条记录"的数组。导出在后台线程跑，完成后给一个 `Anchor + DownloadHandler` 下载链接（由用户点，避免被拦）。

**五个坑（都在本轮实测踩到）**
1. **没有 `@Push`，`ui.access(…)` 的结果回不到浏览器**：查询在后台线程跑完、结果提交给 UI 线程，
   但客户端没有任何请求，回填只会停在"待发送"。现象：点了执行，状态永远停在「执行中…」。
   而且 **`@Push` 必须放在 `AppShellConfigurator` 实现类上**，放到 `@Route` 视图上会直接启动失败
   （`InvalidApplicationConfigurationException`）。
2. **Aura 主题与 CodeMirror 抢 `document.adoptedStyleSheets`**：`@StyleSheet(Aura.STYLESHEET)`
   会把 Aura 塞进这个数组，而 CodeMirror 用同一机制注入基础样式，实测互相覆盖 ——
   编辑器**完全失去布局**（gutters 撑满整行、正文被裁到可视区外，画面只剩行号）。
   修复：把编辑器装进自己的 **shadow root**，并把 `root: this.shadowRoot` 交给 `EditorView`，
   样式只落在 shadow root 里。Playwright 的选择器会自动穿透 open shadow root，测试不受影响。
3. **fat jar 里 `DriverManager` 找不到驱动**：同一个 JDBC URL 在 Maven 测试 classpath 下正常，
   打包运行时报 `No suitable driver found`。修复：`JdbcDrivers.ensureLoaded()` 在访问层里
   `Class.forName("org.postgresql.Driver")`，让驱动在**本类加载器**下初始化并注册。
4. **编辑器高度不能用 `height:100%`**：宿主在 flex 里被压缩时，百分比按声明值解析，
   实测编辑器 298 px、宿主 150 px，正文被 `overflow:hidden` 裁掉。改成 JS 同步 `clientHeight` + `ResizeObserver`。
5. **执行前必须向浏览器"要一次"SQL**：`SqlEditor.getValue()` 读到的是**服务端属性**（客户端改动只通过
   300 ms 防抖的 change 事件回传）。改完立刻点执行，跑的还是上一版语句 —— 实测踩到（改了 SQL 点执行，
   结果还是 50 行那版）。修复：`SqlEditor.readValue(consumer)` 用
   `element.executeJs("return this.sql").then(String.class, …)` 一次往返拿真值，`QueryPanel.execute()` 先调它。

**同一轮的工作区事故（重要，已修复）**

`git pull`（`9d23bcd Merge … pull dbcli.`）之后，工作区里有 **14 个 dbcli 源文件 + 38 个其它模块源文件**
变成了随机字节（`StatementBoundary.java` 12 871 B 全是乱码），另有 `~/.m2/…/javalin-bundle-7.2.2.jar`
被截断成 6 KB（`zip END header not found`），导致 `mvn compile` 在 plugin 模块报一串
"cannot access org…"。**最坑的是 `git status` 显示干净** —— 索引的 stat 缓存（大小+时间）
把损坏文件当成"未修改"，git 根本不去读内容。

处理：删掉损坏文件 → `git checkout -- .` 从 HEAD 恢复；删掉截断的 jar 让 Maven 重下。
现在 `mvn -B -DskipTests compile` 全仓 **BUILD SUCCESS**（10.6 s）。
**以后怀疑文件损坏时，别信 `git status`**：用 `git hash-object --path=<rel> -- <rel>` 跟
`git rev-parse HEAD:<rel>` 比，或直接扫 NUL 字节（真源码里不会有裸 NUL）。

### 3.8 M2 起步：调度中心（ETL）

**服务端**（`plugin-scheduler`）先修通了三处阻塞，细节见 [m2-kickoff.md](m2-kickoff.md)：
命令行参数保留大小写（camelCase 插件参数）、插件自建 `sysaux`、宿主补 `quartz`；
任务写接口 `/task/create|update|delete` 落地，`/scheduler/capabilities` 的 `taskCrud` 转为 `true`。

**控制台**：`SchedulerView`（`/scheduler`，挂在 `MainLayout` 下）——run 列表（新建/启动/停止/丢弃）、
任务表（类型/策略/cron/开关/调度态/运行态）、建/改/删任务、登记调度、任务日志尾巴（最后 200 行）。
左侧「ETL 调度」菜单**只在 `/capabilities` 声明了 `contributes.etl` 时出现**，路由本身始终存在
（能力为假时页面显示"调度器不可用"而不是白屏）。

**模板**：项目模板可写（上传/读/删，路径越界拒绝），控制台项目类型改为下拉框 + 「模板…」对话框。

**历史流水**：`/scheduler/history`（跨 run、时间窗、汇总）+ 控制台历史区（时间范围/刷新/成功失败计数/耗时）；SHELL 任务可真跑，是历史用例的数据来源。
**验证**：`SchedulerViewTest`（模板上传/删除；**跑一个 SHELL 任务并在历史里看到"成功"**；建 run → 建任务 → 登记调度 → 删任务 → 丢弃 run，真机跑）
需要带插件的实例，缺省跳过：
`-Ddbdesk.scheduler.ui.url=http://127.0.0.1:8091/`。全量 **78 个用例**（74 绿 + 4 条件跳过）。

---

## 4. 工作区状态与提交边界
现状（2026-10-21 复验后）：

```
dc872cd prepare for dbdesk.   ← 已入库：.gitignore、根 pom 的 <profile id="dbdesk">、dbdesk/ 骨架、m0/FetchProbe.java
?? dbdesk-docs/               ← 13 份文档，未提交
 M dbdesk/pom.xml             ← 新增 Playwright(test) 依赖 + 钉住 junit-platform 1.12.2
?? dbdesk/src/test/           ← MainViewSmokeTest（V1 的最后一条断言 / V4 骨架）
```

> **为什么文档目录叫 `dbdesk-docs/` 而不是 `docs/`**：`.gitignore` 第 11 行有一条 `docs`，放在 `docs/` 会被**整目录静默忽略**（以前"`?? docs/`"其实根本进不了 `git add`）。改名后才会出现在 `git status` 里。

**被忽略（不进版本库）**：`**/frontend/generated/`（470 个文件）、`**/target/`（dbdesk 约 44 MB）、`**/node_modules/`、`**/.vite/`、`**/.vaadin/`、`**/tsconfig.tsbuildinfo`。

**提交建议**（拆两条，代码与文档分开）：

```powershell
git add dbdesk/pom.xml dbdesk/src/test
git commit -m "dbdesk: M0-V1 浏览器冒烟（Playwright + 系统 Edge）与 JUnit 平台版本钉住"

git add dbdesk-docs
git commit -m "docs: M0-V1 闭环、环境事实与下一步顺序"
```

---

## 5. 会话历史（按轮次）

| 轮次 | 你的输入（要点） | 结论 / 产出 |
|---|---|---|
| 1 | 评估用 Java GUI 开发 4 项需求（SQL/服务+MCP/报表/ETL）的难度与方案 | 产出评估稿：4 项需求后端就绪度差异极大；需求 2 最易、需求 1 最费工、需求 3 从零、需求 4 缺写接口 |
| 2 | 服务端可随便改；MCP 只管自己；客户端纯桌面、不用 HTML/CSS | 收敛为 JavaFX 方案；新增"服务端改造清单"；排除 MCP 宿主 |
| 3 | 逐条过决策（报表格式/能力边界/PDF 时序/编辑器） | 报表：JSON+`$schema`、7 块+富文本、无表达式语言（改声明式格式化）、PDF 后置、表单化编辑 |
| 4 | 继续逐条（取数/排期/鉴权/三态） | 两通道但 M1 只 JDBC；批次 1/2/3 + 契约先冻结；鉴权不做；三态+一键恢复做 |
| 5 | 继续逐条（HOP 体检/enforcer/打包/M0） | HOP 体检不做；enforcer+ArchUnit；独立安装包；M0 三项验证 |
| 6 | 询问 client SDK 能实现哪些 API | 产出接口清单（≈58 能实现 / ≈20 受限 / 8 待改造 / 9 做不到） |
| 7 | 否决 JavaFX，建议 Vaadin；否决独立 client | 复议：Vaadin 有条件采纳；访问层放应用内（保留层与边界）；给出 3 种部署拓扑 |
| 8 | T1，不要紧耦合 | 定稿 T1；两处 JS（CodeMirror+ECharts）与 Node 构建链被接受 |
| 9 | 图表用 ECharts；接受构建环境；接受两处 JS | 技术栈锁定；产出"能力降级矩阵"雏形 |
| 10 | 在 dbcli 完成的基础上回看方案 | 复用结论 R3：只复制 `SqlColumnTypes`/`StatementSplitter`，其余借鉴契约；控制台定位收缩 |
| 11 | 从架构看 dbserver/dbproxy/dbcli 怎么配合 | 产出模块协调文档：契约住 `common`、能力自描述、代理暴露自身状态 |
| 12 | 细化"服务端配合"，含 scheduler 吗 | 产出服务端契约（批次 1 冻结）；scheduler 分两桶（写接口 28 / 自描述 4） |
| 13 | 脱敏不做 | 去掉脱敏工作项；`variables` 保留既有屏蔽（后被下一轮推翻） |
| 14 | scheduler 无实际客户，可破坏性改；先做服务端配合并回归 | **实施桶 B**：`/capabilities`、`/health`、会话辨识与 kill、调度三态/`lostSchedules`/优雅降级、代理状态；回归全绿 |
| 15 | 服务端合并；未知模块 → 补 scheduler | 契约文档补 scheduler 一节 |
| 16 | 基于当前改动重写计划 | 产出 plan-v3 |
| 17 | 新模块叫 dbdesk，开始 M0 第 1 项 | 建模块；Vaadin 25.3.2 + SB 4.1.1 构建成功（2:59） |
| 18 | JDK/版本大升级，需重新评估文档 | 发现仓库已到 0.2.2 / Java 21；产出基线复核；刷新契约锚点；重建 dbdesk 并验证（1:56） |
| 19 | 先不写程序，给最终文档 | 产出 [dbdesk-final-plan.md](dbdesk-final-plan.md)（唯一权威计划）+ 文档地图 |
| 20 | 先做 .gitignore；frontend 生成物太多 | .gitignore 补齐；实测 470 个文件全在 `generated/`，忽略即可，不必挪目录 |
| 21 | 新环境离线编译是否要 Node + npm 源 | 分场景回答：运行不需要；当前离线构建不需要；**加自定义 JS 后需要** |
| 22 | 继续 M0 | **V1 闭环**（200/1764B/VAADIN）；**V2 取数三方案测完**（数字见 §2.3）；记录到最终计划 §7.1 |
| 23 | 新环境（无本地 Maven 仓库、无 Node），读完文档后"准备开始后续计划" | 环境复原：配 aliyun 镜像、在线构建 **1:32**、Node v24.22.1；修掉 **JUnit 平台 6.0.3 / 5.12.2 混搭**导致的 surefire NPE；**M0-V1 用真实浏览器闭环**（Edge 138，406 ms，截图）；**Playwright 骨架落地**（禁下载 Chromium，改为驱动系统 Edge）；顺序定为 **Grid → 两个 JS → 启动器** |

---

## 6. 新环境重启清单

1. **核对基线**：`git log --oneline -2` 应为 `dc872cd prepare for dbdesk.` / `3a20581 first commit of 0.2.2.`；`pom.xml` 里 `maven.compiler.release=21`。
2. **确认工具链**：`java -version`（21）、`mvn -v`（3.9+）、`node -v`（24.x，**可能不在 PATH**，见 §7）、`~/.m2/settings.xml` 里 aliyun 镜像可达。
3. **先跑一遍既有回归**（确认环境没坏；中文报错乱码时前置 `$env:MAVEN_OPTS="-Duser.language=en"`）：
   - `mvn -B -pl plugin-scheduler -am test` → 期望 **14/14**
   - `mvn -B -pl dbserver -am test "-Dtest=CapabilitiesApiTest" "-Dsurefire.failIfNoSpecifiedTests=false"` → 期望 **4/4**
4. **控制台三连**（§0 的 1→2→3）：构建 → 起服务 → `MainViewSmokeTest` 绿。
   - **构建前先把 Node 放进 PATH**：`$env:PATH = "C:\Program Files\nodejs;" + $env:PATH`
     （M0-V3 起前端构建要真跑 Vite/npm，找不到 node 会直接失败）。
5. **全量 M0 验证**（4 个测试类，~50 s；需要 dbserver + 应用都在跑）：
   ```powershell
   mvn -B -Pdbdesk -pl dbdesk test `
       "-Ddbdesk.ui.url=http://127.0.0.1:8090/" `
       "-Ddbdesk.it.url=jdbc:postgresql://127.0.0.1:4409/m0"
   ```
   期望 **9/9**（access 5 + 网格 2 + JS 1 + 冒烟 1）。
6. **继续 M1**（见最终计划 §11）：access 层长成真正的执行层、SQL 工作台、ArchUnit 边界。
7. **提交前检查**：`git status --short` 里不应出现 `generated/`、`target/`、`node_modules/`。

---

## 7. 环境坑与命令模板（本机实测）

| 坑 | 现象 | 处理 |
|---|---|---|
| **JUnit 平台版本混搭**（本模块独有） | `Tests run: 0` + `There was an error in the forked process`，dump 里是 `LauncherAdapter.executeWithCancellationToken` 的 NPE | `dbdesk` 的 `dependencyManagement` 钉 `junit-platform-*` = **1.12.2**（见 §2.6） |
| **Playwright 首次 `create()` 就下载 Chromium** | 卡在 `Downloading Chrome for Testing … 0% of 179.4 MiB`（实测 ~170 KB/s） | `PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1` + `LaunchOptions.setExecutablePath(系统 Edge)`；`channel=msedge` **不管用** |
| **PowerShell 把 `-D` 参数拆开** | `Unknown lifecycle phase ".failIfNoSpecifiedTests=false"` | 每个 `-D` 参数**加引号**：`"-Dtest=X" "-Dfoo=bar"` |
| **Maven Central 太慢** | 51 MB 的 `copilot` jar 要 5 分钟（155 KB/s） | `~/.m2/settings.xml` 镜像 central → **aliyun**（实测 1.3–2.3 MB/s，快 8–9 倍） |
| **文件损坏但 `git status` 说干净** | 编译报 ANTLR/乱码，`git checkout -- <file>` 也不生效 | stat 缓存把坏文件当"未修改"；**先 `Remove-Item` 再 `git checkout --`** 才真正重写（本轮 dbcli 的 2 个 .g4 + dbserver 的 5 个 .java 中招） |
| **新装的 Node 不在 PATH** | `node : 无法将"node"项识别为 cmdlet…` | 每条命令前置 `$env:PATH = "C:\Program Files\nodejs;" + $env:PATH`（DSH 进程的环境块是新装前的旧快照） |
| **`mvn clean` 会删掉 100 万行夹具** | `target/m0db` 连同 `m0_probe`/`m0_big` 一起没了，网格测试全挂 | clean 之后先跑一遍 `FetchProbe`（≈20 s）再测 |
| **Jackson 3**（Spring Boot 4） | `com.fasterxml.jackson.databind.ObjectMapper` 编译不过 | 用 `tools.jackson.databind.ObjectMapper`（异常是非受检的） |
| **CodeMirror 抢 Ctrl+Enter** | 按了没反应，光标多一空行 | 自己的 keymap 用 `Prec.highest(...)` 提权（`basicSetup` 已把 `Mod-Enter` 绑给 insertBlankLine） |
| **javac/Maven 中文报错乱码** | 控制台按 GBK 解码 UTF-8 输出 | `$env:MAVEN_OPTS="-Duser.language=en -Duser.country=US"` 换成英文报错 |
| `Select-Object -First N` 掐断长驻进程 | 退出码 1，像是应用崩了 | 长驻进程的输出重定向到文件，**不要**经 `-First` 截断 |
| `mvn -pl dbdesk` 找不到模块 | 模块被 profile 门控 | 必须带 `-Pdbdesk` |
| **`mvn test` 不会更新正在跑的 jar** | 改了代码、跑了 `test`（绿），再点页面发现行为没变 —— 因为应用还跑着旧 jar | 验证界面前先 `mvn -Pdbdesk -pl dbdesk -DskipTests package`，再重启进程（本轮在这里白等了一次 60 s 超时） |
| 用 `Set-Content` 改含中文的文件 | 曾把契约文档写坏、丢了 444 字符；本轮又把 `SqlWorkbenchView.java` 写成一堆乱码，
且 PowerShell 5.1 的 `-Encoding UTF8` 会加 BOM，javac 直接报错 | **一律用编辑器工具（write/edit）改文本文件**，连"只是删一行 import"也别用 shell 重写整份文件 |
| （旧沙箱，已不适用）禁写 `C:\work\repository` / `user.home` | Maven/Vaadin 写盘 AccessDenied | 现在完全访问，不需要 `.m2dbdesk` / `.home`；若再收紧再加回 `-Dmaven.repo.local=` / `-Duser.home=` |
| （旧沙箱，已不适用）`Start-Process` 报 `NO_PROXY` 重复键 | 环境里同时有 `NO_PROXY`/`no_proxy` | 本轮 `Start-Process` 实测可用（起 jar 正常）；再遇到就改用受管后台作业 |

---

## 8. 未决 / 待确认

| # | 事项 | 现状 | 建议 |
|---|---|---|---|
| 1 | 内网离线构建是否上 npm 镜像 | **V3 一开始就需要**（自定义 JS 会触发 Vite/npm）；本机 Node v24.22.1 已装 | 内网 Verdaccio/Nexus + 镜像预装 Node（一次性投入） |
| 2 | 目标平台 | 未定 | Windows 单平台先行，macOS/Linux 后置 |
| 3 | 报表可视化设计器 | 未定（M4） | 默认不做 |
| 4 | WS/REPL 会话是否进 `/status` | 未做（当前只有 pgwire） | 需要"管理 WS 会话"时补（服务端 1–2 人日） |
| 5 | 代理后端健康采集 | 未做（`state` 恒 `UNKNOWN`） | 需要时加探测 |
| 6 | `dbcli` 对齐（`application_name` / `--profile` / 夹具） | 未做，零改动 | 与 dbcli 工作流合并时做（2 人日） |
| 7 | 契约夹具 `dbdesk-docs/contract/*.json` + CI diff | 未做（W0 剩余 2 人日） | 让控制台 `access` 层可对着夹具先写完 |
| 8 | 桶 A（37 人日）排期 | 未动 | M2 |
| 9 | **UI 冒烟用的浏览器** | 现在借系统 **Edge 138**（不下载 Chromium，省 180 MB 且绕开内网卡点） | 本机/CI 版本会随机器变；CI 要可复现就固定版本（容器镜像或预置浏览器目录），别让"Edge 升级导致断言飘"变成噪音 |
| 10 | **Vaadin bundle 缓存会累积旧 chunk** | `src/main/bundles/prod.bundle` 命中时构建 8 s，但跨多次构建攒了 4 份相同的 988 KB chunk（jar 40 MB / JS gzip 3.4 MB）。删掉缓存冷构建后：**1 份 chunk、JS 合计 596.3 KB gzip、jar 34.5 MB** | 已 gitignore；**发布前删缓存强制冷构建**（35 s）。CI 里要么每次冷构建，要么把 bundle 缓存纳入缓存键 |

---

## 9. 文档地图（谁权威、谁历史）

| 文档 | 地位 |
|---|---|
| **本文（dbdesk-handoff.md）** | **入口**：状态、进度、命令、坑、未决 |
| **dbdesk-final-plan.md** | **唯一权威计划**（技术栈、架构、边界、降级矩阵、工作量、M0 状态、风险、36 条决策） |
| **dbdesk-verification-report.md** | **M0/M1 验证报告**（结论、实测数字、验收线对照、风险、复现命令） |
| **m2-verification-report.md** | **M2 验证报告**（能力矩阵、调度器交付、四个阻塞点、五个坑、已知边界、复现） |
| **m4-verification-report.md** | **M4 验证报告**（四层交付、实测数字、8 条设计决策、44 个用例、已知边界、复现、新增坑） |
| **m6-verification-report.md** | **M6 验证报告**（生命周期、访问日志、日志页；三个坑；已知边界） |
| **m6-kickoff.md** | **M6 启动说明**（门户生命周期/访问日志：数据模型、接口、切片、风险） |
| **m5-verification-report.md** | **M5 验证报告**（服务端契约、后端切换、幂等迁移、端到端验证、`<库名>.sysaux` 缺陷、已知边界） |
| **m5-kickoff.md** | **M5 启动说明**（定义上服务端：契约/存储/后端切换/迁移/验收项/风险） |
| **m4-kickoff.md** | **M4 启动说明**（图表/数据集/仪表板/门户：数据模型、设计决策、切片与验收项、风险、优先级建议） |
| **m3-verification-report.md** | **M3 验证报告**（导入/导出：范围决定、交付物、实测数字、取舍、验收证据、已知边界、复现） |
| **pgwire-batch-eof-analysis.md** | **批处理变 I/O 错误（EOF）的根因与修复**：连接池残留语句 → 退役抖动 → 静默断连；修复为"探活后复用 + 关连接前回错误" |
| **dbdesk-acceptance-matrix.md** | **里程碑验收总表**（M0/M1/M2A/桶B → 验收项 → 证据 → 状态；含回归命令与未覆盖项） |
| **javagui-server-contract.md** | **权威契约**（接口形状、实施状态、回归证据、0.2.2 锚点） |
| javagui-baseline-0.2.2.md | 权威：基线变更（0.2.1/17 → 0.2.2/21）影响面 |
| javagui-architecture-coordination.md | 参考：模块分工原则 |
| javagui-client-api-inventory.md | 参考：端点级能力清单（能实现/受限/待改造/做不到） |
| javagui-reuse-from-dbcli.md | 参考：复用决策依据（R3） |
| javagui-vaadin-evaluation.md | 历史：Vaadin 选型论证 |
| javagui-platform-plan-v3.md / -v2 / design / assessment | 历史稿（已被最终计划取代） |
| javagui-m0-checklist.md | 历史（M0 步骤，已被最终计划 §7 取代） |

---

## 10. 一句话交接

**M0 四项 + M1 两块全部落地，73/73 用例全绿，验证报告见 [dbdesk-verification-report.md](dbdesk-verification-report.md)**：
`/sql` 能连库、跑多语句、取消、懒加载翻页、导出 CSV/JSON、错误定位、元数据树、连接配置、本地历史；
`/m1-ops` 用 `/capabilities` 驱动菜单显隐、`/status` 列会话、`/sessions/{id}/kill` 终止（有端到端用例）；
`MainLayout` 把三个页面串成壳，菜单由能力驱动、顶栏轮询 `/health`。
**下一步是 M2（桶 A）**：调度器写接口（37 人日）；DBDesk 侧等接口落地后再接"调度/ETL"页面。
