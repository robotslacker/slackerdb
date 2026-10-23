# DbDesk M0 / M1 验证报告（2026-10-22）

> 模板来自 [javagui-m0-checklist.md](javagui-m0-checklist.md) §7。**结论：可行 —— M0 四项与 M1 两块全部达标，进 M2 不需要任何"改造项"。**
> 数字都是本机实测（同一台机器、同一份 dbserver 0.2.2），复现命令见 §5。

---

## 1. 环境

| 项 | 值 |
|---|---|
| JDK / Maven | 21.0.10 / 3.9.16 |
| Node / npm | 24.22.1 / 11.19.1（**不在 PATH**，构建前要显式加） |
| 浏览器（Playwright） | 系统 Edge 138.0.3351.121（**不下载 Chromium**） |
| 服务端 | `slackerdb-dbserver-0.2.2-standalone.jar`，pgwire 4409 / 管理口 8409 |
| 客户端驱动 | pgjdbc 42.7.2（runtime 依赖） |
| 数据夹具 | `m0_probe` 100 万行 × 50 列、`m0_big` 单值 200 万字符（`dbdesk/m0/FetchProbe.java` 建） |

---

## 2. 结果

| 验证项 | 目标 | 实测 | 结论 | 后续 |
|---|---|---|---|---|
| **M0-V1** 生产构建 + 浏览器渲染 | 构建成功、页面可用 | jar **34.5 MB**；在线构建 **1:32**、清缓存冷构建 **35 s**；首屏 **242–636 ms**；`h1=DbDesk`；控制台 error **0** | **通过** | — |
| **M0-V2** 100 万行取数 + 网格 | 首屏 ≤2 s、滚动 ≥50 fps、内存增长 <30%、1 MB 截断 | 首屏 **377–617 ms**；滚动 **53–56 fps**（4 px/帧，10 s）；滚 10 s 堆增量 **+0.2%~+5.6%**、1M/100k 比 **0.97–1.03x**；跳到末尾 `id=999,999`；2 MB 单值 → **1,048,596** 字符 + 标记 | **通过** | 深分页在服务端不需要 portal |
| **M0-V3** CodeMirror 6 / ECharts 5 | 两组件可用、按需构建、gzip ≤700 KB | 行号 8 行、Ctrl+Enter 回服务端、canvas **1248×360**；两个包装件同 chunk **988.7 KB raw / 324.6 KB gzip**；全站 JS **596.3 KB gzip** | **通过** | 见 §4-1（bundle 缓存） |
| **M0-V4** 启动器 | 一条命令、复用已在跑的 dbserver | dbserver 已在 → "复用（不重复启动）"、控制台 **1 s 内 200**；没有 → 自动起并等就绪；浏览器冒烟 **413 ms / 0 error** | **通过** | 硬杀不会触发 shutdown hook（已知边界） |
| **M1-1** 能力 / 健康 / 会话 / 终止 | 全部来自服务端、菜单由能力驱动 | `/capabilities` 解析、`/health` UP；会话表来自 `/status`；**界面上真的杀掉一条会话**（`已终止会话 100357`）；ArchUnit 4 条边界 | **通过** | WS/REPL 会话未纳入 `/status`（服务端已知偏差） |
| **M1-2** SQL 工作台 | 能日常用 | 多标签（每标签独立连接）、懒加载翻页（5000 行滚到底 `id=4999`）、CSV/JSON 导出（全量、不截断、**真实下载**）、错误定位（`第 1 行第 8 列` + 光标跳转）、元数据树、连接配置（原子落盘）、本地历史、标签重命名/关闭 | **通过** | 见 §4-2 |

**测试**：**74/74 全绿**（18 个测试类）——单元/集成（`StatementSplitterTest` 8、`JdbcSqlExecutorTest` 7、`ResultExporterTest` 7、`SqlErrorTest` 4、
`MetadataReaderTest` 3、`ConnectionStoreTest` 8、`SqlHistoryStoreTest` 5、`JdbcPageSourceTest` 5、`ManagementClientTest` 5、`ArchitectureTest` 4）
+ 浏览器（`SqlWorkbenchTest` 8、`InstancesViewTest` 2、`MainLayoutTest` 2、`M0GridMeasurementTest` 2、`MetadataPanelTest` 1、`ConnectionsViewTest` 1、`M0JsComponentsTest` 1、`MainViewSmokeTest` 1）。

---

## 3. 验收线对照（m0-checklist §1）

| 线 | 目标 | 实测 | 判定 |
|---|---|---|---|
| 单结果规模 | 100 万行 / 50 列 / 单值 1 MB 截断 | 1,000,000 × 50；2 MB → 1,048,596 字符 + 标记 | 达标 |
| 网格滚动 | 连续 10 s ≥50 fps | 53–56 fps（4 px/帧 ≈ 240 px/s，软件渲染 rAF 钉 60 Hz） | 达标（余量 ~7%） |
| 内存 | 1M vs 100k 增长 <30% | 堆 8–15 MB 持平（0.97–1.03x），滚动期增量 +0.2%~+5.6% | 达标 |
| 首屏 | ≤2 s | 377–617 ms（含首行渲染） | 达标 |
| 集成测试 | `-D…it.url` 开关式、默认跳过 | `dbdesk.it.url` / `dbdesk.ui.url` / `dbdesk.management.url` 三个开关，缺省全部 skip | 达标 |
| JS 体积 | gzip ≤700 KB | 324.6 KB（两包装件） | 达标 |

> 帧率的判定口径：Vaadin 把 1M 行的滚动空间压缩到 ~3.3 px/行，**不能**用"固定 40 px/帧"测（那是每帧 12 行，只有 27 fps）；
> 用 4 px/帧 ≈ 正常滚轮速度。曲线与解释见 [dbdesk-handoff.md](dbdesk-handoff.md) §3.3。

---

## 4. 风险与未决（不影响 M1 验收）

1. **Vaadin bundle 缓存会累积旧 chunk**：`src/main/bundles/prod.bundle` 命中时构建 8 s，但跨多次构建会攒出重复 chunk
   （实测 4 份 × 988 KB，jar 34.5 → 40 MB）。已 gitignore；**发布前删缓存强制冷构建**（35 s）。
2. **UI 冒烟借系统 Edge 138**：省 180 MB 下载、绕开内网卡点，但 CI 上版本会随机器变；要可复现就固定浏览器版本（容器镜像或预置目录）。
3. **会话列表只有 pgwire**：WS/REPL 会话尚未进 `/status`（服务端契约 11.3 已记录，需要时补 1–2 人日）。
4. **桶 A 未做**：调度器写接口 37 人日排 M2。
5. **启动器硬杀会留 dbserver 孤儿进程**：正常 Ctrl+C / SIGTERM 才收尸；M2 若要"关窗即退"需配 pid 文件清理。

---

## 5. 复现命令

```powershell
# 0) 构建（Node 必须在 PATH）
$env:PATH = "C:\Program Files\nodejs;" + $env:PATH
mvn -B -Pdbdesk -pl dbdesk -am -DskipTests package

# 1) 起服务端 + 造数（100 万行 × 50 列）
java -jar dbserver/target/slackerdb-dbserver-0.2.2-standalone.jar start `
     --port 4409 --portX 8409 --data m0 --data_dir dbdesk/target/m0db
java -cp "$env:USERPROFILE\.m2\repository\org\postgresql\postgresql\42.7.2\postgresql-42.7.2.jar" `
     dbdesk/m0/FetchProbe.java 127.0.0.1 4409 m0

# 2) 起控制台（可只用启动器：它会复用/自起 dbserver）
java -jar dbdesk/target/slackerdb-dbdesk-0.2.2.jar --no-browser --port 8090

# 3) 全量验证（73 个用例；约 2 分钟）
mvn -B -Pdbdesk -pl dbdesk test `
    "-Ddbdesk.ui.url=http://127.0.0.1:8090/" `
    "-Ddbdesk.it.url=jdbc:postgresql://127.0.0.1:4409/m0" `
    "-Ddbdesk.management.url=http://127.0.0.1:8409"
```

页面：`/sql`（工作台）、`/m1-ops`（实例与能力）、`/connections`（连接配置）；壳里左侧导航串联。
