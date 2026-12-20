# 集群 PoC 的测试工具

验证 moraine 集群用的工具。REST 模式（默认）的方案与结论见 [`docs/RESTAPI-POC-PLAN.md`](../../docs/RESTAPI-POC-PLAN.md)，主备转发模式的设计存档见 [`docs/CLUSTER-POC-DESIGN.md`](../../docs/CLUSTER-POC-DESIGN.md)，用户手册见第 17 章。
这些工具都不属于 SlackerDB 的 Maven reactor。

| 目录 | 内容 | 依赖 |
| --- | --- | --- |
| `s3-conformance/` | S3 一致性探针：条件写、并发竞争、用户元数据、写后读、LIST 一致性。**换用任何 S3 兼容存储前先跑一遍**，用法见该目录的 README | 只依赖 AWS SDK，任何分支都能用 |
| `moraine-probe/` | moraine 探针（DuckDB JDBC 2.0.1.0）：挂载与提交耗时、双写者 fencing、S3 中断时挂载和提交的行为（配合 Toxiproxy） | 只依赖 DuckDB JDBC 和 moraine 扩展 |
| `chaos/` | 故障注入与逐事务对账：`ChaosRunner.java` 起三个节点、注入故障、持续写入、结束后对账；`run-rounds.sh` 按轮次无人值守地跑 | 本仓库的源码（`dbmoraine`、`dbserver`），`CLUSTER_MODE=rest` 跑 REST 模式，不设是转发模式 |
| `inline-cache/` | DuckLake 内联数据缓存污染（`Cannot open file "ducklake_inlined_data_*"`、REST 静默少行）的确定性与并发复现，见 [`docs/DUCKLAKE-INLINE-CACHE-BUG.md`](../../docs/DUCKLAKE-INLINE-CACHE-BUG.md) | 只依赖 DuckDB JDBC 和 moraine 扩展 |
| `e24/` | 多机负载分担测试（E24）：`e24.sh` 在控制机上编译、分发、写数据、按节点数逐级压测并出报告；`RUNBOOK-PVE.md` 是 PVE 环境的上机手册 | 本仓库的源码；一台控制机加若干节点机，能免密 SSH |

## 环境

- **对象存储**：SILO（MinIO 的社区分支），单实例，一个 bucket 放租约、catalog 和数据，如 `silo server <目录>`，
  建 bucket `m0-probe`（各工具的默认值）。
- **Toxiproxy**：`toxiproxy-server`（默认端口 8474）。ChaosRunner 用它给每个节点的 S3 流量和转发地址各建一个代理。
- **moraine 扩展**：与 SlackerDB 的 `duckdb_jdbc` 同一个 DuckDB 版本（2.0.1）。另外要在同一个 DuckDB 上 `INSTALL httpfs`。
- **凭据**：只从环境变量 `AWS_ACCESS_KEY_ID`、`AWS_SECRET_ACCESS_KEY` 读取。
- **Windows**：`pause` 场景需要 Sysinternals PsSuspend（`PSSUSPEND` 指向 `pssuspend.exe`，首次运行要接受许可）。

## moraine-probe

```bash
cd tools/cluster-poc/moraine-probe && mvn -q package
MORAINE_EXT=<moraine.duckdb_extension> S3_ENDPOINT=http://127.0.0.1:9000 S3_BUCKET=m0-probe \
AWS_ACCESS_KEY_ID=<key> AWS_SECRET_ACCESS_KEY=<secret> \
  java -jar target/moraine-probe-0.1.0.jar [场景...]
```

场景：`timing`、`timing-latency`（经 Toxiproxy 加延迟）、`fence`、`outage-commit-refuse`、`outage-commit-blackhole`、
`outage-attach-blackhole`、`stale-commit`，缺省全部运行。其余环境变量见 `MoraineProbe.java` 开头的注释。

## chaos：故障注入与对账

### ChaosRunner

一个程序管理全部组件，Mac、Windows、Linux 共用：

- **节点**：三个 dbserver 进程（a、b、c），各由一个「服务管理器」线程看护，进程退出（被杀、看门狗结束进程）1 秒后重启。
  节点 x 的全部 S3 流量经 Toxiproxy 代理 `s3-x`，对外公布的转发地址经代理 `fwd-x`。
- **负载**：5 个客户端每 100 ms 提交一个 5 行的事务，每行带 `(client, seq)`。客户端 0–2 用多主机串，3、4 固定连 StandBy，
  5 是探针（每个事务新开连接）。每个事务记为确认成功、确定失败（COMMIT 前出错，或 COMMIT 收到 `57P03` / `25006`）
  或结果未知（COMMIT 的其他错误、连接中断）。
- **对账**：结束后在主节点上全表核对，规则见设计文档「测试方法」。任一条不满足即为写错，退出码 1。
- **经 dbproxy**：设置 `PROXY_CP`（dbproxy 的 classpath）就另起一个 dbproxy（端口 15440，只靠组播发现后端），
  再加两个经它的客户端（长连接、探针），一起对账。

场景（`scenarios <名称,...|all> <次数>`；`chaos <分钟>` 随机选场景、每 30–60 秒注入一次）：

| 名称 | 注入 | 应换主 |
| --- | --- | --- |
| `crash` | `kill -9` 主节点，1 秒后重启 | 是 |
| `pause` | 暂停主节点 9 秒（SIGSTOP / PsSuspend） | 是 |
| `primary-s3-blackhole` | 主节点到 S3 的响应全部丢失 12 秒，请求照常到达 | 是 |
| `primary-partition` | 其他节点连不上主节点 15 秒 | 否 |
| `s3-outage-30s` / `s3-outage-120s` | 所有节点到 S3 断开 30 / 120 秒（120 秒的不在 `all` 和 `chaos` 里） | 是 |
| `attach-crash` | 杀主节点；新任期一出现就杀新持有者（挂载中） | 是 |
| `slow-attach` | 杀主节点；新持有者到 S3 加 1.5 秒延迟 | 是 |
| `standby-crash` | `kill -9` 一个 StandBy | 否 |
| `crash-stay-down` | `kill -9` 主节点，30 秒内不重启（整机丢失） | 是 |
| `standby-restart-wiped` | 杀一个 StandBy，清空它的本地目录后重启 | 否 |
| `slow-machine` | 所有节点到 S3 加延迟（`SLOW_MACHINE_LATENCY_MS`，默认 250），验证挂载上限加倍；不在 `all` 和 `chaos` 里 | 是 |

运行（在本仓库里编译）：

```bash
cd <SlackerDB 源码> && mvn -q -pl dbmoraine,dbserver,dbproxy -am package -DskipTests
mvn -q -pl dbserver dependency:build-classpath -Dmdep.outputFile=/tmp/dbserver.cp
export CP="<各模块的 target/classes>:$(cat /tmp/dbserver.cp)"
export MORAINE_EXT=<moraine.duckdb_extension> AWS_ACCESS_KEY_ID=<key> AWS_SECRET_ACCESS_KEY=<secret> WORK=<输出目录>
cd <本仓库>/tools/cluster-poc/chaos
# Windows 上用 Java FFM 挂起进程，JDK 21 里 FFM 仍是预览功能，所以所有平台都加这两个参数
java --enable-preview --source 21 -cp "$CP" ChaosRunner.java scenarios all 30
java --enable-preview --source 21 -cp "$CP" ChaosRunner.java chaos 120
```

环境变量：`WORK`（输出目录）、`PG_BASE`（节点 PG 端口起点，默认 15432）、`TOXIPROXY`（默认 `http://127.0.0.1:8474`）、
`LAKE_MAINTENANCE`（`true` 时节点开默认维护）、`THREADS`（节点的 DuckDB 线程数）、`ATTACH_TIMEOUT_MAX_MS`、`PROXY_CP`。
程序占用端口 15432–15434（PG）、25432–25434（转发代理）、19100–19102（S3 代理）、15440（dbproxy）。
集群只有 REST 方式，节点地址与 REST 地址取自 `bind` 与端口，不能再指向代理：转发代理（fwd-x）与 REST 代理（rest-x）还在，
但节点之间的流量不再经过它们，切断节点间连接的场景（如 primary-partition）的结果不能与之前的运行比较；只经过 S3 代理的场景不受影响。
程序把 `MORAINE_EXT` 复制到 `~/.duckdb/extensions/<版本>/<平台>/`（集群模式只加载扩展目录里已有的 moraine）。

输出（`WORK` 目录）：`summary.md`（按场景汇总）、`results.csv`（每次注入一行）、`txns.log`（每个事务）、
`reconcile.txt`（对账结果）、`events.log`（注入、恢复、进程启停）、节点日志 `a.log` 等。

### 辅助脚本

| 文件 | 用途 |
| --- | --- |
| `run-rounds.sh` | Linux 上按轮次（`build unit smoke all3 C E F G`）依次跑，适合放到后台；默认编译本仓库，`SLACKERDB_SRC` 可指向另一份源码，只 `package` 不 `install`，用法见文件开头 |
| `MaintCheck.java` | E 轮的维护检查：快照数和 moraine 维护记录。直连挂载着湖的节点，换主断连时每 5 秒重试，最多 `MAINT_RETRY_SECONDS` 秒 |
| `analyze.py` | 按节点日志算每次注入后新主确认的时间，按场景给出 p50 / p99 / max，与写入恢复并列 |
| `proxy_errors.py` | 每次注入后经 dbproxy 的两个探针的失败数，以及「恢复后仍失败」的次数 |
| `attach-phases.awk` | 把节点日志里每次 `is primary for term N (attach M ms)` 拆成 DuckDB 启动、挂载 lake、挂载 sys 几段 |
| `attach-diagnose.sql` | 对已停掉所有节点的湖单独做一次 ATTACH，统计 S3 请求、挂载耗时和每个子空间的 SST 数 |
| `ExpiryUnderLoad.java`、`expiry-under-load.sql` | 单进程复现「持续写入下快照过期一直提交冲突」（moraine #594，已修复） |

## 原始结果

各轮测试的原始结果（Windows/Linux 混沌日志、E24 的 PVE 结果与诊断）不在 master 的文件树里，只留在历史中：提交 `4d8b7758`（原 gitee `poc-restapi` 分支的最后一次提交，合并提交 `caf045e6` 的第二个父提交；分支已于 2026-12-19 删除）的 `poc/m4/results*`、`poc/e24/results-pve/`。读取：`git show 4d8b7758:poc/<路径>`；整体取出：`git archive 4d8b7758 poc | tar -x -C <目录>`。以后的测试只把结论写进 `docs/RESTAPI-POC-PLAN.md`，原始结果打包交回，不提交。
