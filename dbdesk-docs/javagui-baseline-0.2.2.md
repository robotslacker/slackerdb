# 基线变更复核：slackerdb 0.2.1 / Java 17 → 0.2.2 / Java 21

> 触发：仓库做了大版本升级（**0.2.1 → 0.2.2**，**Java 17 → 21**），M0 第 1 项已开工的 `dbdesk` 模块也随之被删除。
> 本文复核全部 `javagui-*` 文档：哪些结论仍成立、哪些前提作废、哪些引用要刷新。

---

## 0. 一句话结论

**服务端契约与方案的骨架全部仍然成立**；作废的是三类东西：**版本号**、**所有 `file:line` 引用**、以及**"Java 17 是仓库基线"这个前提**。
直接后果：Vaadin 25 的三个外部要求里，**Java 21 已被仓库升级自动解决**，只剩 **Spring Boot 4** 与 **Node 26** 两个；`dbdesk` 需按 0.2.2 重建。

---

## 1. 事实（实测，非推测）

| 项 | 升级前 | **现在（0.2.2）** | 对本方案的影响 |
|---|---|---|---|
| 项目版本 | 0.2.1 | **0.2.2** | 所有文档版本号、`dbdesk` 的 parent 版本要改 |
| Java 基线 | `maven.compiler.target=17` | **`maven.compiler.release=21`**（根 pom 注释：方案 B，构建与产物都要求 JDK 21，HOP 2.19 的硬前提） | **Vaadin 25 的 JDK 前提不再需要任何额外工作**；v3 里"仅 dbdesk 用 21"的分叉论证作废 |
| JDBC 驱动 | Java 17 字节码 | **仍是 Java 17 字节码**（README:451：JDK 17 应用可直接加载 driver） | 客户端仍是 17 兼容；不影响控制台（它是 21 进程） |
| Spring Boot | 3.5.14 | **仍是 3.5.14** | Vaadin 25 要求 SB 4.x → **这是唯一剩下的基线冲突**，只能靠 dbdesk 自包含解决 |
| Jetty | — | **12.1.8**（新增 `jetty.version`） | 服务端管理口仍是 Javalin/Jetty 12，与 Vaadin 25 的 Servlet 6.1 同代，无影响 |
| 新增依赖 | — | jna 5.17.0、waffle 3.5.1、brotli4j 1.23.0 | 与本方案无关 |
| 发行内容 | 服务端/代理 | 额外包含 **dbcli（Java 21+）** | 控制台仍是独立产物，不进服务端 dist（决策不变） |
| 构建基线 | JDK 17 + Maven 3.6+ | **JDK 21 + Maven 3.9+** | CI 镜像要求抬升；M0 无需再为 Java 版本做兼容 |
| `dbdesk/` 模块 | 已创建并构建成功 | **目录与根 pom 的 profile 均已被删除** | M0 第 1 项产物丢失，需按 0.2.2 重建 |

---

## 2. 逐份文档的处置

| 文档 | 受影响内容 | 处置 |
|---|---|---|
| `javagui-platform-plan-v3.md`（定稿） | "Vaadin 24"、Java 17 前提、M0 第 1 项描述、镜像风险项 | **已就地更新**（Vaadin 25.3.x、Java 21 为仓库基线、M0 第 1 项改为 25/SB4、风险项改写） |
| `javagui-server-contract.md` | 3 处 "0.2.1"、§11 的行号锚点 | **已更新**：版本号改 0.2.2；§11 追加"0.2.2 复核"与刷新后的行号锚点 |
| `javagui-m0-checklist.md` | M0 步骤里的 Java/构建细节 | 需小改（见 §5） |
| `javagui-vaadin-evaluation.md`（理由留档） | 通篇按"Vaadin 24 可行"论证；当时 Java 17 是约束 | **追加定案说明**：最终选 Vaadin 25.3.x；Java 21 已由仓库升级解决 |
| `javagui-platform-assessment.md`（v1 历史） | 标题/正文按 JavaFX + 0.2.1 | 保留为历史；banner 已说明被取代，不再逐句改 |
| `javagui-platform-plan-v2.md`（历史） | 同上 | 同上 |
| `javagui-architecture-coordination.md` / `client-api-inventory.md` / `reuse-from-dbcli.md` | 版本号与行号零星引用 | 结论无变化；引用按"符号为准"使用 |

---

## 3. 仍然成立的结论（重点，避免误读成"全部推翻"）

1. **服务端契约全部仍在 0.2.2 里**（逐项复核过），控制台 M1 的服务端前置**仍然是 0**：

| 契约 | 0.2.2 中的锚点 |
|---|---|
| `GET /capabilities`、`GET /health`、`POST /sessions/{id}/kill` | `dbserver/.../server/DBInstanceX.java:627,630,633`；404 JSON 前缀判断在 `:357-358` |
| 会话来源 `applicationName` | `DBInstanceX.java:961`（读 `dbSession.applicationName`） |
| `/scheduler/capabilities`、`/scheduler/state/lost` | `plugin-scheduler/.../controller/SchedulerController.java:114,116`；`templateRead` 在 `:196` |
| `dbproxy /status`、`/capabilities` | `dbproxy/.../server/ProxyInstanceX.java:143,168`，路由注册 `:243,244` |

2. **形态与边界不变**：T1 独立进程、应用内 `access` 层（无独立 client jar）、Vaadin + CodeMirror + ECharts、不做数据写回/鉴权/脱敏、报表边界与 PDF 后置、调度三态 + 一键恢复、R3 复用策略。
3. **工作量量级不变**：Java 21 升级对本方案是**移除摩擦**（少了一个兼容约束），不是新增工作；总盘仍按 **≈293 人日**估。

---

## 4. Vaadin 版本决策的更新（唯一需要重新拍的技术点）

- v3 写"Vaadin 24"是在 **Java 17 + Spring Boot 3.5** 的旧基线下作出的（当时三者一致，摩擦最小）。
- 现在 **Java 21 已是仓库基线**，Vaadin 25 的三个前提里只剩两个外部依赖：

| 要求 | 状态 |
|---|---|
| Java 21+ | ✅ 仓库已满足（`maven.compiler.release=21`，机器 JDK 21.0.10） |
| Spring Boot 4.x / Framework 7 | ⚠️ 仓库是 3.5.14 → **dbdesk 自包含引入 4.1.x**（镜像上 `spring-boot-dependencies:4.1.1` 可用） |
| Node 26+ / npm 11.3+ | ⚠️ 本机 Node 24.19 → 由 Vaadin 自动下载到 `~/.vaadin`（离线/内网需预置） |

- **收益**（已核实）：Vaadin 24 免费维护**已于 2026-06-16 结束**；25 生产包传递依赖 **−30%（约 −22MB）**、部署快 **27%**、dev 启动快 50%+、**生产构建不再需要专用 profile**。
- **定案**：**Vaadin 25.3.x + Spring Boot 4.1.x（dbdesk 自包含）+ Java 21（仓库基线）**。

---

## 5. M0 第 1 项的现状与重做要点

**已实测成功过一次**（升级前）：`Vaadin 25.3.2 + Spring Boot 4.1.1 + Java 21`，`mvn -Pdbdesk -pl dbdesk -am -DskipTests package` → **BUILD SUCCESS，2 分 59 秒**，含 Node 自动安装与生产前端构建，产出可执行 Spring Boot jar。**结论有效**：这条链路能跑通。

**但产物已被删除**，需要按 0.2.2 重建，重建时有三处要改：

1. `parent` 版本改 **0.2.2**；
2. **删掉** `maven.compiler.source/target/release=21` 的本地覆盖（仓库已是 21）；
3. 保留 `springboot4.version=4.1.1` + `vaadin.version=25.3.2` 的**自包含 BOM 导入**（这是唯一必须与仓库分叉的地方，注释写清原因）。

重做后要重新记录的四项数据（M0 第 1 项验收）：构建耗时、产物大小、Node 下载位置与版本、`GET /` 返回 200 且页面含 "DbDesk"。

---

## 6. 文档维护策略（行号问题）

从这次复核起执行两条规则：

1. **不把 `file:line` 当唯一证据**：结论性文档写"**符号** + 行号"，并标注基线版本；行号漂移时按符号定位即可。
2. **版本号只在一处维护**：文档里引用项目版本时统一写"当前版本见根 `pom.xml`"，避免每次升级全量改文档（本次已经吃过一次亏：9 份文档、10 处版本引用）。

已按此更新：`plan-v3`、`server-contract`。
