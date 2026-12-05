# macOS 测试基线（SlackerDB 0.2.3）

后续在 macOS 上的改动都以本文为对照：**改动后全量测试的 Tests / Failures / Errors 不能比这里差，Skipped 不能无故增加。**
本文是 `docs/MACOS-VERIFICATION.md`（验证计划）在真机上的第一次落地。

## 1. 环境

| 项 | 值 |
|----|----|
| 机器 | Apple Silicon（`uname -m` = `arm64`），12 核，16 GB |
| 系统 | macOS 27.0（build 26A425） |
| JDK | Temurin 21.0.13.1+2（arm64） |
| Maven | 3.9.16，离线模式（`-o`），依赖来自本机 `~/.m2` |
| 基线提交 | `28074b0a fix max-os regress issue.` |

## 2. 执行方式

```bash
# 全量（排除 docs 文档站点与 release 装配；dbdesk 只跑单元测试，UI/集成用例按系统属性跳过）
mvn -o -fae -Dmaven.test.failure.ignore=true -pl '!docs,!release' test

# 汇总每个模块的 tests/failures/errors/skipped 与跳过原因
#   读取 */target/surefire-reports/TEST-*.xml
```

> 离线仓库里没有 `maven-install-plugin`，所以用 `test` 而不是 `install`：reactor 会直接使用各模块的 `target/classes`，
> 不需要先安装到本地仓库。

## 3. 基线结果（修复前，`28074b0a`）

整体：**BUILD SUCCESS，用时 5 分 25 秒，0 失败 / 0 错误。**

| 模块 | Tests | Failures | Errors | Skipped | 用时 |
|------|------:|---------:|-------:|--------:|-----:|
| common | 127 | 0 | 0 | 0 | 1.0 s |
| plsql | 617 | 0 | 0 | 0 | 9.5 s |
| dbdriver | — | — | — | — | 没有测试 |
| dbcli | 779 | 0 | 0 | 12 | 37 s |
| scheduler | 50 | 0 | 0 | 2 | 38 s |
| dbsyncer | 60 | 0 | 0 | 0 | 1.2 s |
| plugin | — | — | — | — | 没有测试 |
| dbserver | 686 | 0 | 0 | 1 | 2 分 52 秒 |
| dbproxy | 133 | 0 | 0 | 1 | 54 s |
| plugin-example | — | — | — | — | 没有测试 |
| dbdesk | 191 | 0 | 0 | 88 | 1.8 s |
| **合计** | **2643** | **0** | **0** | **104** | |

## 4. 修复后结果（审计 Top-10 本轮修复，见 `docs/AUDIT-TOP10.md`）

整体结果：**BUILD SUCCESS，用时 5 分 56 秒，0 失败 / 0 错误。** 除新增用例外，各模块数字与基线一致。

| 模块 | Tests | Failures | Errors | Skipped | 与基线对比 |
|------|------:|---------:|-------:|--------:|------|
| common | 127 | 0 | 0 | 0 | 不变 |
| plsql | 617 | 0 | 0 | 0 | 不变 |
| dbcli | 779 | 0 | 0 | 12 | 不变 |
| scheduler | 50 | 0 | 0 | 2 | 不变 |
| dbsyncer | 60 | 0 | 0 | 0 | 不变 |
| dbserver | 689 | 0 | 0 | 1 | +3（`ConnectionRobustnessTest`），用时 2:52 → 3:10 |
| dbproxy | 136 | 0 | 0 | 1 | +3（`ProxyConnectionRobustnessTest`），用时 0:54 → 1:16 |
| dbdesk | 191 | 0 | 0 | 88 | 不变 |
| **合计** | **2649** | **0** | **0** | **104** | +6 |

两个模块多出的耗时来自新增用例（每个类约 20 秒，主要花在约 3 秒以上的长查询和空闲超时等待上）。

## 5. 跳过项清单（必须逐项知道为什么跳过）

| 模块 | 用例 | 数量 | 原因 | 在 macOS 上能否放开 |
|------|------|----:|------|------|
| dbcli | `JdbcChannelIntegrationTest`、`ScriptEngineIntegrationTest` | 4 | 需要 `-Ddbcli.it.url` 指向外部库 | 能：提供外部库 |
| dbcli | `SshClientIntegrationTest` | 6 | 需要 `-Ddbcli.ssh.host` | 能：开启"远程登录"后指向本机 |
| dbcli | `IrErrorTextTest`、`SqlIrContractTest` | 2 | ANTLR 运行时 4.13.2 与冻结文案采集时用的 4.11.1 不一致 | 与平台无关，需要重新采集文案 |
| scheduler | `SchedulerEngineTest`（Hop 端到端） | 1 | 本机没有安装 Apache Hop | 能：安装 Hop |
| scheduler | `SchedulerContractApiTest` | 1 | 缺少契约 fixture `../dbdesk-docs/contract/` | **仓库里没有这个目录**，任何平台上都会跳过 |
| dbserver | `CapabilitiesApiTest#endpointsMatchFixtures` | 1 | 同上，缺少 `dbdesk-docs/contract/` | 同上 |
| dbproxy | `InstanceScannerTest`（大小写冲突的真实目录） | 1 | APFS 默认不区分大小写 | 平台固有限制；逻辑已由 `markCaseCollisions` 的单测覆盖 |
| dbdesk | UI / 集成用例（27 个类） | 88 | 需要 `dbdesk.ui.url` / `dbdesk.it.url` / `dbdesk.management.url` / `dbdesk.scheduler.ui.url` | 能：启动 dbdesk 与后端后传入 URL |

**不出现在 Skipped 里、但实际没有执行的测试：**

* `dbserver` 的 `UdsTest`：`@BeforeAll` 里 `assumeTrue(Epoll.isAvailable())`，macOS 上整类中止，
  surefire 记为 `Tests run: 0`。**macOS 上 UDS 完全没有被验证**（见审计第 7 条）。
* `TPCDSTest`、`CustomerEndToEndTest` 在 `dbserver/pom.xml` 中被永久排除（需要外部数据集和环境）。

## 6. 使用约定

1. 每次在 macOS 上提交改动之前，跑第 2 节的命令，与第 4 节逐模块对比。
2. 新增的跳过项必须补进第 5 节并写明原因；不能写明原因的跳过项视为失败。
3. 耗时最长的用例：`dbserver` 中 `HistoryQueueTest`（14 s）、`DatabaseStabilityTest`（12 s）；
   `scheduler` 中 `SchedulerEngineTest`（36 s）；`dbproxy` 中 `InstanceOverridesTest`（14 s）。
   这些用例的耗时明显上涨时，需要先排查是否引入了等待或超时问题。
