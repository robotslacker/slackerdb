# dbsharding 模块设计（讨论稿）

状态：**已归档（2026-12-14），暂停推进。** 讨论稿第 3 版，P0 验证做到一半。下面的"归档说明"是重启时的入口；正文保留归档时的原样，各节里"待做""待 PVE 执行"等字样指的是归档时的状态。

## 归档说明（2026-12-14）

### 为什么暂停

P0 证明了 scatter-gather 在热数据下有效，但同时暴露出两个**比 sharding 更基础**的问题，在它们解决之前继续做 P1 意义不大：

1. **集群在共享存储变慢时不稳定。** 在 PVE 的单台 SILO 上，用默认租约时序，一条不涉及 sharding 的大查询（Q18 单机执行）或一批大写入（SF100 load）就能让主节点续约超时、降级、断开所有连接（§15.6.2、§15.7.2）。sharding 会放大这个问题。这是 cluster 本身的问题，要先在 cluster 层解决。
2. **收益依赖存储能随并发扩展。** 经 shuffle 的查询受共享存储带宽限制（§15.6.3）；scatter-gather 的加速只在热缓存下测过。单台 SILO 这类存储上，冷数据和 shuffle 都得不到加速。

### 已知结论

| 项目 | 结论 | 详见 |
|---|---|---|
| 扫描切分 | moraine 补丁 0018 的 `ducklake_plan_scan` / `ducklake_scan_task` 已实现并通过正确性测试，按 Iceberg 的 plan → task 模型 | §5.3、§15.1；补丁归档在 `tools/dbsharding/moraine-0018/` |
| hash 分区跨平台 | DuckDB `hash()` 在 x86-64、ARM64、Windows 上结果一致（同一 DuckDB 版本） | §15.4 |
| 正确性 | TPC-H 7 条查询的阶段 SQL 在 1～6 个 worker 下结果都与单机一致 | §15.6 |
| scatter-gather | Q1、Q6 在 6 个 worker 上加速 4.6 倍、4.2 倍，w=1 与单机持平；**只在热缓存下测过** | §15.6、§15.6.3 |
| 广播 Join | 有效但不多（Q5 1.6 倍） | §15.6 |
| 经对象存储的 shuffle | 不成立。耗时 = 计算 / worker 数 + shuffle 量 × 2 / 存储带宽，PVE 上带宽约 110～130 MB/s；6 个 worker 要快过单机，shuffle 存储要 140 MB/s～1 GB/s | §15.6.3 |
| 范围 | 先只做不需要通用 shuffle 的形态（scatter-gather、广播、Top-N、共置、分布式写入），通用 shuffle 暂缓 | §1.4 |
| 对集群的影响 | 读不会拖垮 SILO（6 个节点同时冷读、出口 858 MB/s 时小对象延迟 ≤ 263 ms）；大量写（shuffle、批量写入）会让小对象请求卡 3～15 秒 | §15.7.1、§15.7.2 |
| 共享存储并发上限 | 固定上限（K=1～6）在默认租约时序下都守不住；但测试中主节点同时是协调者和 worker，存储变慢与主节点自身负载没有分开，**结论不完整** | §5.7、§15.7 |

P0 期间顺带做、已独立合入 master 的改进（与 sharding 无关，照常使用）：SQL 历史的执行统计 `sql_history_stats`（`0574fe5c`）；租约时序配置项 `cluster.lease_*`，StandBy 按两者中较长的 TTL 等待（`1f9c3004`）。

### 未解决的问题

1. 集群租约在存储变慢时的稳定性（上面第 1 点）。可选：调大默认租约时序、租约放到独立存储（例如新增 `cluster.lease_s3_endpoint`）、主节点限制本机查询的资源（§15.7.2）。**这一条即使不重启 sharding 也值得单独处理。**
2. 冷缓存下 scatter-gather 的加速比没有测（§15.6.3）。
3. 真实 SQL 历史的覆盖率分析没有做：按耗时占比，有多少慢查询属于能分布执行的形态（§7.2、§1.4 的门槛）。`sql_history_stats` 已经能提供所需的统计。
4. 共享存储并发上限的测试要重做：n1 只当主节点，探针按 PUT / GET 分开，记录 SILO 磁盘 I/O 和主节点 CPU，加不涉及 sharding 的对照（§15.7.2）。
5. PVE 上一轮测试的原始数据（`results.tgz`）没有归档进仓库。

### 什么时候重启

以下条件都满足时再考虑：

* **集群已经能扛住存储变慢**：上面第 1 个问题已解决，用默认（或新的默认）租约时序，单节点的大查询和大写入不再导致主节点降级；
* **有真实负载的依据**：一段时间（例如一到两周）的 SQL 历史（开 `sql_history` 和 `sql_history_stats`）表明，能分布执行的慢查询在慢查询总耗时中占比超过 §1.4 的门槛；
* **目标环境的存储能随并发扩展**：在目标部署上测出共享存储的总带宽和多节点并发读时的表现（§14 第 4 项）。只有这样，冷数据上才可能有加速。

### 重启的步骤

1. 恢复 moraine 补丁：按 `tools/dbsharding/moraine-0018/README.md` 在当前的 moraine 上 `git am`，重新生成 0018（DuckLake 升级后需要），跑 `test/sql/scan_planning.test`，重新构建各平台扩展；
2. 用 `tools/dbsharding/hash-compare/` 在目标平台上确认 `hash()` 仍然一致（DuckDB 升级后必须重做）；
3. 补齐上面"未解决的问题"第 2、4 项的测试（`tools/dbsharding/p0-tpch/`，测试工具需要先加"n1 只当主节点"的选项）；
4. 做第 3 项的 SQL 历史覆盖率分析，按 §1.4 的门槛决定是否进入 P1；
5. 进入 P1 前重读 §2（零影响）、§5.7（共享存储并发上限）、§13（分期），以及 §14 的待讨论项。

所有工具和本文档都在 master（`docs/`、`tools/dbsharding/`）。原来的 `design/dbsharding` 分支已删除。

## 已确定的决策

已确定的决策（2026-12-13）：

| 问题 | 决定 |
|---|---|
| shuffle 中间数据放在哪里 | 单独的临时 bucket，当作临时目录使用（§5.5） |
| 主节点是否当 worker | 可配置（`cluster.sharding.primary_as_worker`，§10） |
| DuckLake 补丁 | 同意做，但**暂不向上游提交任何 PR**；先把"如何证明这条路线有效"和"如何向上游说明"想清楚（§12） |
| 交付方式 | 分期交付（§13） |
| 目标负载 | 适配各种业务场景，不针对某一类查询优化（§7）：任何 SQL 都能正确执行，能分布执行的形态按范围逐期扩大 |
| 范围（2026-12-13 收窄） | 先只做**不需要通用 shuffle** 的形态：scatter-gather、广播 Join、Top-N、共置 Join / 聚合、分布式写入。通用 hash shuffle 暂缓，做不做由真实 SQL 历史的分析结果和 shuffle 存储的方案决定（§1.4） |
| 前提 | **零影响**：任何改动都不能削弱现有能力；不开启 sharding 时，行为与现在完全一致，没有多余的代码路径（§2） |
| 入口 | sharding 使用单独的 PG/JDBC 端口，非 sharding 的连接不会经过 sharding 代码（§2.1） |

## 1. 背景与目标

### 1.1 现状

当前 moraine 集群（`cluster.mode=rest`，见手册“多节点与集群”一章）：

* 主节点以读写方式挂载 moraine，用 `ducklake_rest_serve` 对外提供 catalog；其他节点经 REST 挂载同一个 catalog。
* 一条 SQL **完全在客户端连上的那个节点**执行：规划、扫描、Join、聚合、排序都在本机 DuckDB 里完成，只有取快照、取文件列表、提交经过主节点。

优点（必须保留）：

1. **异构**：节点可以是 Linux x86-64、Linux ARM64、Windows 混合。节点之间只交换 S3 上的 Parquet 和 DuckLake 元数据，二者都与平台无关；集群只要求所有节点的 DuckDB 版本和 moraine 扩展相同（租约里的 `build` 检查）。
2. **无状态**：所有共享状态（租约、catalog、Parquet）都在 S3 上，节点可以随时加入、退出，清空本地目录后重启照样回到集群。

缺点：

* **没有 shuffle**。总吞吐随节点数线性增长（E24：6 节点 5.3 倍），但**单条查询**的上限仍是一台机器：一条大表 Join、高基数 GROUP BY 只能用一台机器的 CPU、内存和 S3 带宽，加节点没有帮助。

### 1.2 目标

在保留现有模式的前提下，增加 **sharding 模式**：一条查询可以拆成多个阶段（stage），每个阶段拆成多个任务（task）分给多个节点执行，阶段之间按键重分布数据（shuffle），使单条查询的处理能力随节点数增长。

* 不能支持的 SQL 形态一律回退到本机执行，结果正确优先于并行。
* 保持异构和无状态：节点加入、退出、宕机不需要任何人工操作，最多让正在运行的分布式查询重试或失败。

### 1.3 非目标

* 不追求 MPP 数据库那种流水线式、毫秒级的分布式执行。分布式执行面向**大查询**：单机要几十秒到几十分钟的查询。小查询仍在本机执行。
* 不做数据预分布（按键把表固定存在某些节点上）。数据始终只在 S3 上，节点不拥有数据，这正是无状态的来源。
* 不改变写入模型：提交仍由主节点完成（单写者）。

### 1.4 范围收窄（2026-12-13）

**结论：先只做不需要通用 shuffle 的部分；通用 hash shuffle 暂缓。**

**为什么收窄。**

1. sharding 只解决"单条查询太慢"。并发高、单条快的负载，现有的 REST 集群加节点就能分担（E24）；数据量不大的查询，单机 DuckDB 几秒内就能跑完，拆分执行的开销反而更大。所以 sharding 的目标本来就是"数据大、单条慢、又不能或不想换大机器"的那部分查询。
2. 在这部分查询里，PVE 初测（§15.6）给出了明确的分界：
   * 不经过 shuffle 的 scatter-gather 达标：Q1、Q6 在 6 个 worker 上加速 4.6 倍、4.2 倍。w=1 与单机持平，说明额外开销很小。
   * 广播 Join 有效但不多（Q5 1.6 倍），还有优化余地。
   * 经对象存储的 shuffle 在现在的做法下不成立：Q3 在 1～6 个 worker 下都约 42 秒，比单机的 7.7 秒慢，而且加 worker 不变快；Q9、QD、Q18 在 6 个 worker 下也只有单机的 0.85、0.72、0.18 倍。四条查询都符合"耗时 = 计算 / worker 数 + shuffle 量 × 2 / 存储带宽"，推出的带宽一致，都在 110～130 MB/s（§15.6.3）。瓶颈在所有 worker 共用的存储（单台 SILO），不在计算，也不在拆分方式。
3. 大数据量下的慢查询，多数是"大事实表过滤、聚合，与小维表 Join，取 Top-N"这一类（很多 MPP 系统也是先把这一类做好，再做 shuffle）。这是业界的普遍情况，不能代替真实数据，所以用 §7.2 的 SQL 历史分析来确认。

**各场景的结论：**

| 场景 | 典型形态 | 结论 |
|---|---|---|
| 报表、BI：大事实表配小维表 | 过滤、聚合、Top-N、与小表 Join | **做**：scatter-gather + 广播 Join（P1） |
| 日志、时序、明细的即席分析 | 过滤 + GROUP BY、Top-N | **做**，同上（P1） |
| 批处理写入 | 大的 CTAS、`INSERT ... SELECT`、导出 | **做**：各 worker 各写各的文件，最后一次提交（P2，§9）。天然并行，不需要 shuffle |
| 数据按键有序写入的两张大表 Join、按该键的聚合或 DISTINCT | 如订单表与订单明细按订单号 Join | **做**：按文件的键范围统计或 `bucket(N)` 分区共置，不移动数据（P2，§5.3.5、§5.3.6） |
| 任意两张大表 Join、高基数 DISTINCT、窗口函数、全局排序 | 键与数据布局无关 | **暂缓**：回退本机执行，等通用 shuffle 的决定 |
| 小查询、点查、交互式查询 | — | 不需要，本机执行 |

**这样做的好处：**
* 代码路径简单：没有阶段之间的大规模数据交换，调度和容错都简单得多，正确性风险小。
* 更容易守住"sharding=off 时零影响"（§2）。
* DuckLake 补丁只需要 0018 这一个（§5.3.3），对上游更好解释。
* 临时 bucket（§5.5）只承载广播数据和局部结果，数据量小。

**代价：** 任意两张大表 Join、窗口函数等形态在 sharding 端口上回退本机执行，速度与现在相同，不会变慢。

**通用 shuffle 什么时候再考虑。** 两个条件同时满足：

* SQL 历史分析（§7.2）显示，"需要通用 shuffle"的查询在慢查询总耗时中占的比例足够大；
* shuffle 存储有了可行的方案：shuffle 数据不再全部挤过同一台对象存储，例如独立的、更快的临时存储，或 worker 之间直接传输。后者会削弱"节点无状态"，放在最后考虑。在此之前，先用广播、共置、局部聚合、只带必要列来减少 shuffle 量。
  * 按 §15.6.3 的模型，6 个 worker 要快过单机，shuffle 存储的总带宽要达到：Q9 约 140 MB/s、QD 约 200 MB/s、Q3 约 630 MB/s、Q18 约 1 GB/s。也就是说，存储带宽到 10 Gbps 量级，多数 shuffle 查询才有收益。这是重新评估时要先测的数字。

**前提：sharding 的负载不能拖垮集群。** 复测发现（§15.6.2），6 个 worker 同时扫描时 SILO 整体卡顿，主节点续约 S3 小对象最长卡 15 秒，主节点自降级，**所有连接（包括没有用 sharding 的）都被断开**。这等于 sharding 打开后影响了现有能力，违反 §2 的零影响原则。进入 P1 之前要解决两件事：
* 租约时序做成配置项：**已完成**（master `1f9c3004`，2026-12-14，`cluster.lease_*`，见 §15.6.2）。它让主节点扛得住存储抖动，不再因此断开所有连接；
* sharding 对共享存储的并发和带宽要有上限（§2.4 新增的一项验证）：**机制已定（§5.7），P0 工具已实现固定上限和存储延迟探针，待 PVE 测试（§15.7）**。调大租约时序只是不再降级，存储被打满时其他会话的读写照样变慢，所以这一项仍然需要。

**是否继续投入的门槛。** 用耗时占比衡量，不用条数：在超过阈值（例如 10 秒）的查询里，统计按本节范围能分布执行的查询占总耗时的比例。占比足够高（例如 30% 以上）就进入 P1；很低（例如 10% 以下）就停在 P0。具体数字由用户确定（§14）。停在 P0 时，已有的成果（0018 的规划函数、hash 跨平台一致性的结论）留作储备；由于零影响原则，现有集群不受任何影响。

## 2. 前提：零影响

这是所有设计选择的前提，优先级高于性能和功能覆盖。

### 2.1 单独的 sharding 端口

sharding 使用**单独的 PG 端口**（`cluster.sharding.port`）。现有端口完全不知道 sharding 的存在：

| 端口 | 谁连 | 行为 |
|---|---|---|
| 现有端口（`port`） | 现有的所有客户端、dbproxy、集群内部的任务连接 | **与现在完全相同**：没有新增的 handler、判断或参数；`SET sharding = ...` 和今天一样由 DuckDB 报"未知参数"错误 |
| sharding 端口（`cluster.sharding.port`） | 明确需要分布式执行的客户端（报表、BI、ETL 作业等） | 每条查询先由计划器决定分布执行还是本机执行；本机执行时交给与现有端口相同的处理逻辑 |

* 节点级开关 `cluster.sharding.enabled`（默认 `false`）关闭时，sharding 端口不开，dbsharding 的类一个都不加载。
* 打开后，现有端口依然不经过任何 sharding 代码。是否使用分布式执行，由客户端**连哪个端口**决定，而不是由会话参数决定。不想受影响的应用继续连原来的端口即可。
* sharding 端口上的会话默认 `sharding = 'auto'`，也可以 `SET sharding = 'off' | 'on'`（这个参数只在 sharding 端口上存在）。
* 集群内部下发给 worker 的任务连的是 worker 的**现有端口**，所以 worker 执行任务走的就是现有的查询路径，不需要任何新代码。

### 2.2 对现有代码的修改范围

dbserver 处理一个 PG 连接的流程是 Netty pipeline：`RawMessageDecoder`（把字节解码成 `QueryRequest`、`ParseRequest` 等对象）→ `PostgresServerHandler`（执行）。

* sharding 端口是一个**新的监听**，pipeline 为：`RawMessageDecoder` → `ShardingHandler`（dbsharding 提供，决定分布执行还是放行）→ `PostgresServerHandler`。
* 现有端口的初始化代码、`RawMessageDecoder`、`PostgresServerHandler` 的行为都不修改。
* 对现有代码的修改只有两处：(1) 启动时，节点级开关打开就多开一个监听（反射加载 dbsharding，与插件加载相同的思路）；(2) 如果 `RawMessageDecoder` 等内部类不能在 `PostgresServer` 之外复用，只改可见性或抽出构造方法，不改逻辑，并用现有全部测试证明行为不变。
* 端口相关的功能（SSL、认证、空闲超时、断连取消、审计、SQL 历史）在 sharding 端口上用同一份代码，行为与现有端口相同。
* dbproxy、多主机连接串可以把 sharding 端口作为另一个服务地址对外提供（成员心跳和组播广播里各带一个地址），具体在 P1 设计。

### 2.3 DuckLake 补丁同样只能"新增"

* 只新增两个表函数 `ducklake_plan_scan`、`ducklake_scan_task`（§5.3），规划部分复用 `Select` 的现有实现，不修改任何现有函数、扫描、提交的代码；需要复用的逻辑用新的子类或新的函数调用，不改原有方法的行为。
* 补丁的 diff 中，对现有文件的改动只允许出现在"注册函数列表"和构建文件里。评审时逐行确认。

### 2.4 怎样证明零影响

| 验证 | 方法 |
|---|---|
| 节点级关闭 = 现在 | dbserver 现有全部测试在 sharding 代码合入前后各跑一次，结果完全相同；另外跑 E24 基准，性能差异在噪声范围内 |
| 打开后现有端口 = 现在 | 在 `cluster.sharding.enabled=true` 的节点上，对现有端口再跑一遍 dbserver 全部测试和 E24，结果必须与关闭时相同 |
| sharding 端口回退 = 现在 | 对 sharding 端口以 `sharding=off` 跑一遍 dbserver 全部测试，结果必须与现有端口相同（证明本机执行时 sharding 端口的行为与现有端口一致） |
| DuckLake 补丁不影响现有功能 | DuckLake 和 moraine 的现有测试全部通过；moraine 集群的 chaos、E24 用带补丁的扩展重跑，结果与不带补丁时一致 |
| 开启后仍不出错 | `sharding=on` 时，对 §7.2 的全部 SQL 比对分布式结果与本机结果（逐行、排序后比对；浮点按误差比较） |
| sharding 负载不影响集群 | 在**默认租约时序**下，在 sharding 端口上持续跑最重的分布式查询（全部 worker 同时冷扫描大表），同时对现有端口跑 E24：存储延迟探针的最大值低于 `cluster.lease_request_timeout_ms`，不出现主节点降级、连接断开，E24 的延迟变化在约定范围内（§5.7、§15.6.2） |

## 3. 核心判断：共享存储下，多数查询不需要 shuffle

传统 shared-nothing 数据库需要 shuffle，是因为数据分散在各节点的本地盘上。SlackerDB 的数据全在 S3 上，**每个节点都能直接读任何一张表的任何一个文件**。由此可以得出：

| 查询形态 | 需要 shuffle 吗 | 做法 |
|---|---|---|
| 大表扫描 + 过滤 + 可分解聚合（`sum/count/min/max/avg`） | 不需要 | 按文件切分扫描，各节点做局部聚合，协调者做最终聚合（scatter-gather） |
| 大表 Join 小表（维表） | 不需要 | 每个任务自己从 S3 读小表（"广播"是免费的，不经过节点之间的网络） |
| 大表 Join 大表 | **需要** | 两边按 Join 键 hash 分区，同一分区交给同一个任务 |
| 高基数 GROUP BY、`count(DISTINCT)`、不可分解聚合（`median`、`string_agg` 等） | **需要** | 按分组键 hash 分区，每个分区做完整聚合 |
| 窗口函数（`PARTITION BY`） | **需要** | 按 `PARTITION BY` 键分区 |
| 全局 `ORDER BY`（无 `LIMIT` 或大 `LIMIT`） | **需要** | 采样确定范围边界，按范围分区，各分区排序后按序拼接 |
| `ORDER BY ... LIMIT n`（Top-N） | 不需要 | 各任务取局部 Top-N，协调者合并 |

所以分期交付：**先做不需要 shuffle 的 scatter-gather**。PVE 初测证实了这个判断：不需要 shuffle 的形态加速明显，经对象存储的 shuffle 反而比单机慢（§15.6）。因此通用 shuffle 暂缓（§1.4）；需要 shuffle 的形态中，凡是能利用数据布局共置的（§5.3.5、§5.3.6），就不移动数据。

## 4. 总体架构

```
       S3 业务 bucket：租约 / catalog / Parquet / 成员心跳         S3 临时 bucket：shuffle 中间文件
          ▲                    ▲                    ▲                        ▲
          │                    │                    │                        │ 写分区 / 读分区
 客户端 ─PG(sharding 端口)─▶ 协调者（= 客户端连上的节点）                              │
          │  1 解析 SQL，决定本机执行还是分布式执行                         │
          │  2 固定快照，取文件列表，切分任务                               │
          │  3 按成员的处理能力分配任务 ──PG(内部)──▶ worker A   worker B   worker C
          │  4 最终阶段在本机执行，结果经原来的 PG 连接返回     （各自本机 DuckDB）
          ▼
   主节点：仍只负责租约、元数据 REST 服务、提交（不变）；可配置为同时当 worker
```

要点：

* **没有中心调度器**。每条分布式查询的协调者就是接收这条查询的节点，查询结束后它不保留任何状态。任何节点都可以当协调者，也都可以当 worker。
* **worker 就是普通的集群成员**。它已经经 REST 挂载了 catalog，任务就是一条普通 SQL，用现有的 PG 协议下发（内部账号 + 令牌），不需要新的 RPC 协议。任务连的是 worker 的现有端口，执行走的就是 dbserver 现有的查询路径（§2.1）。

## 5. 执行模型

### 5.1 阶段与任务

一个分布式计划是若干阶段组成的 DAG：

* **扫描阶段**：读一张表的一部分文件，做过滤、投影、局部聚合，输出按下一阶段的分区键分好区。
* **中间阶段**：读上一阶段某个分区的全部输出，做 Join / 聚合 / 窗口，再按下一阶段分区输出。
* **最终阶段**：在协调者本机执行，读最后一个阶段的输出，做最终聚合、排序、`LIMIT`，结果直接通过客户端原来的连接返回。客户端看不出区别。

每个任务都是**一条完整的 DuckDB SQL**，在 worker 上的一个会话里执行。分布式执行没有引入新的执行引擎，只是在多个 DuckDB 之间切分和拼接。

### 5.2 快照一致

协调者开始时取一次当前快照号 `S`，所有任务都读快照 `S`。不论任务在哪个节点、什么时候执行、重试几次，看到的都是同一个快照，结果与单机执行 `S` 时一致。

快照在查询执行期间可能被 `expire_snapshots` 清理，沿用现有的 `72000`（快照已过期）错误：任务返回该错误时整条查询失败，由客户端重试。

### 5.3 扫描切分：按 Iceberg 的 plan → task 模型

#### 5.3.1 Iceberg 的做法

Iceberg 把"读一张表"分成两半，**两半之间传递的是任务描述**：

1. **规划（plan）**：读 manifest，用分区值和列统计（min/max、null 计数）裁剪文件，为每个剩下的数据文件配上要应用的删除文件，得到 `FileScanTask`（数据文件 + 删除文件引用 + 剩余过滤条件 residual + 起始偏移和长度）。大文件按 manifest 里的 `split_offsets`（行组起始位置）切成多段，目标大小 `read.split.target-size`（默认 128 MB）；小文件按大小装箱成 `CombinedScanTask`，每个文件额外按 `read.split.open-file-cost`（默认 4 MB）计费。REST catalog 规范把规划放到服务端：`planTableScan` 返回任务，或返回 plan-task，由客户端用 `fetchScanTasks` 并行取回。
2. **执行（task）**：引擎把任务分给 worker（Spark 的 executor、Trino 的 split），worker 读任务里列出的文件和范围，应用删除文件和 residual。

整个过程**不用 hash**，是按文件和字节范围切分、按大小装箱。hash 在 Iceberg 里只出现在数据布局上（分区转换 `bucket(N)`，murmur3），以及引擎自己的 shuffle 上，不属于 scan planning。

#### 5.3.2 DuckLake 已有规划的一半

DuckLake 的 REST 接口已经有扫描规划：`POST /v1/tables/{table_id}/scan`（`Select`，说明写的是 "Plans a scan of a table"）。它返回快照下可见的数据文件及其删除文件（含 Iceberg V3 的 Puffin 删除向量）、内联删除、内联行；支持用过滤条件和列统计裁剪文件；文件多时分页，各页可以**并行、任意顺序**取回；还返回 `ducklake_add_data_files` 添加的文件的按名列映射。这与 Iceberg 的 `planTableScan` + plan-task + `fetchScanTasks` 基本一一对应。

**缺的是**：(1) 在 SQL 里拿到这份规划，并按大小装箱成任务；(2) 执行的一半——worker 读"指定的这些文件"，同时正确应用删除文件、列映射和 schema 演进。DuckLake 现在的扫描只能整表读（过滤只按列下推，已查 `DuckLakeMultiFileList::ComplexFilterPushdown`），直接 `read_parquet` 又会绕过删除文件和列映射。

#### 5.3.3 新增的两个函数

（这是设计草案；已实现的接口和与草案的差异见 §15.1。）

完全按 Iceberg 的两半来设计，名字和参数沿用 Iceberg 的概念（只新增，见 §2.3）：

```sql
-- 规划：在协调者上执行，返回任务列表（一行一个 CombinedScanTask）
SELECT task_id, task_bytes, file_count, task
FROM ducklake_plan_scan('lake', 'main.orders',
        snapshot_version  => 123,
        filters           => ['o_orderdate >= DATE ''2026-01-01'''],  -- 裁剪文件，同 Select 的 filters
        columns           => ['o_custkey', 'o_totalprice'],
        target_split_size => '128MB',      -- 对应 read.split.target-size
        open_file_cost    => '4MB');       -- 对应 read.split.open-file-cost

-- 执行：在 worker 上执行，读一个任务
SELECT o_custkey, o_totalprice
FROM ducklake_scan_task('lake', 'main.orders', task => '<上面返回的 task>')
WHERE o_orderdate >= DATE '2026-01-01';
```

* `ducklake_plan_scan` 的规划逻辑复用 `Select` 的现有实现（本地挂载时走本地元数据，REST 挂载时走 REST），只在外面加装箱。做成 SQL 函数而不是让协调者直接调 REST，是因为主节点自己挂载的是 moraine，不经过 REST，两种挂载都要能用。
* `task` 是任务描述（JSON），里面是任务包含的文件、删除文件、列映射、快照号和表结构版本。worker **不需要再向主节点请求文件列表**，减轻主节点 REST 线程池的压力（§11）。
* 任务的大小由 `target_split_size` 决定，dbsharding 用 `cluster.sharding.task_bytes` 传入（默认值改为与 Iceberg 相同的 128 MB，P0 实测后再定）。
* 任务字段与 Iceberg 的对应关系：

| Iceberg | DuckLake（`task` 内容） | 说明 |
|---|---|---|
| `FileScanTask.data-file` | 数据文件：路径、大小、行数、行组数、`footer_size`、加密密钥 | 对应 `Select` 返回的 `FileListEntry` |
| `delete-file-references`（位置删除、V3 删除向量） | 删除文件（Parquet 或 Puffin）、内联删除 | 直接对应 |
| 等值删除（equality delete） | 无 | DuckLake 没有等值删除，不需要 |
| name mapping（`schema.name-mapping.default`） | `column_mappings` | 直接对应 |
| `residual-filter` | 不携带 | worker 执行的任务 SQL 里本来就有完整的 WHERE，结果相同 |
| `start` / `length`（按 `split_offsets`） | 行组序号范围 `row_groups => [起, 止)` | DuckLake 的元数据里只有行组数，没有行组的字节偏移，所以按序号切。P1 只按整个文件，P2 再支持行组范围（需要确认 DuckDB 的 Parquet 读取能否只读指定的行组） |
| `CombinedScanTask` | 一个 `task` 含多个文件 | 装箱规则与 Iceberg 相同 |
| plan-task / `fetchScanTasks` | `Select` 的 `page_tokens` | 文件特别多的表，规划本身也可以分页并行 |
| （无） | 内联行（`inlined_data`） | DuckLake 特有：catalog 里还没写成 Parquet 的行。规划时单独成为一个任务，类型为 `inlined` |

#### 5.3.4 "完全对标"能做到什么程度

* **模型和语义完全对标**：两阶段（plan / task）、任务内容、装箱规则和两个参数、删除文件和列映射的处理、规划分页，都与 Iceberg 一致。熟悉 Iceberg 的上游维护者和使用者能直接看懂，对外可以简单说成"DuckLake 的 FileScanTask"。
* **两处不可避免的差异**：内联行（Iceberg 没有）多一种任务类型；行组按序号而不是按字节偏移切分（DuckLake 元数据里没有偏移）。
* **不做 Iceberg REST 的线格式兼容**：Iceberg 的任务引用的是 Iceberg 的 manifest、`spec-id`、分区结构，Spark/Trino 的 Iceberg 连接器也读不了 DuckLake 的 catalog。只把 JSON 字段名做成一样，并不能让任何现有的 Iceberg 引擎直接使用，反而会让人误以为兼容。所以 `task` 的字段命名尽量沿用 Iceberg，但格式属于 DuckLake 自己。

补丁先只存在于 robotslacker/moraine fork 里，不提交上游（§12）。

#### 5.3.5 按桶 Join 免 shuffle（P2）

DuckLake 已经支持 `bucket(N)` 分区转换（murmur3，与 Iceberg 相同）。两张表按同一个键、同样的桶数分区时，规划可以按桶号把两边的文件配对成任务，直接 Join，不需要 shuffle，相当于 Spark 对 Iceberg 的 storage-partitioned join。

#### 5.3.6 按文件键范围共置（P2）

更常见的情况是表没有分区，但数据按某个键有序写入（按时间、按自增主键、按订单号批量导入）。这时每个数据文件的键都落在一个窄的区间里，DuckLake 目录里本来就有每个文件每一列的最小 / 最大值。规划时：

1. 读出两张表在 Join 键（或 GROUP BY / DISTINCT 键）上每个文件的区间；
2. 如果同一张表的文件区间互不重叠，就按区间把文件切成若干段，两张表区间相交的文件放进同一个任务；
3. 每个任务独立 Join、聚合，结果互不重叠，协调者直接合并，不需要 shuffle；
4. 区间重叠太多（数据与键无关），就回退本机执行（通用 shuffle 暂缓期间）。

TPC-H 就是这种布局：dbgen 分批生成时，每一批的 orders 和 lineitem 覆盖同一段、互不重叠的 orderkey（2026-12-13 在本机确认）。Q3、Q18、QD 以及 Q9 中与 orders 的 Join 都可以这样执行。是否值得做，由 SQL 历史分析里"关联分析"类查询的比例和真实表的文件区间重叠程度决定。

### 5.4 shuffle 的实现

上游任务把输出按分区键写成 Parquet，下游任务读自己那个分区：

```sql
-- 扫描阶段，任务 3，第 0 次尝试：按 o_custkey 分成 16 个分区
COPY (
  SELECT o_custkey, o_totalprice, hash(o_custkey::BIGINT) % 16 AS __p
  FROM ducklake_scan_task('lake','main.orders', task => '<任务 3>')
  WHERE o_orderdate >= DATE '2026-01-01'
) TO 's3://slackerdb-tmp/prod/q-<查询ID>/s1/t3-a0' (FORMAT parquet, PARTITION_BY (__p));

-- 中间阶段，分区 5：协调者明确列出成功的尝试，不用通配符
SELECT c.c_nation, sum(o.o_totalprice)
FROM read_parquet(['s3://slackerdb-tmp/prod/q-<查询ID>/s1/t0-a0/__p=5/*.parquet', ...]) o
JOIN read_parquet([... customer 的分区 5 ...]) c ON o.o_custkey = c.c_custkey
GROUP BY c.c_nation;
```

注意点：

* **分区函数的跨平台一致性**：分区用 DuckDB 的 `hash()`。P0 已实测：同一个 `duckdb_jdbc` 2.0.1.0 在 Linux x86-64、Linux ARM64、Windows x64、macOS ARM64 上，对 130 个单独的值和 680 万个批量值算出的 hash 完全相同（§15.4）。
* **类型必须先统一**（§15.4 实测）：相等的值不一定 hash 相同。不同宽度的整数之间、VARCHAR 与 BLOB 之间 hash 相同；但 `DECIMAL` 按未缩放的整数计算（`1.00::DECIMAL(18,2)` 与 `100::BIGINT` 相同，与 `1.000::DECIMAL(18,3)` 不同），`FLOAT` 与 `DOUBLE` 也不同。所以 Join / GROUP BY 的键在哈希前要先转成两边比较时实际使用的类型，计划器负责插入 `CAST`。
* **NULL 键**：内连接里 NULL 键不会匹配，可以随意分区；外连接、GROUP BY 里 NULL 自成一组，`hash(NULL)` 是固定值，会进入同一个分区，结果正确。
* **数据倾斜**：一个热点键会让一个分区特别大。各分区大小在上游任务结束时就知道；先只检测和报告，后期再处理（大分区再拆、另一侧对应分区复制）。

### 5.5 shuffle 中间数据：临时 bucket

中间数据放在一个**单独的临时 bucket**（`cluster.sharding.shuffle_path`，节点级开关打开时必填），把它当作临时目录：

* 里面的任何内容都可以随时删除，不影响业务数据。没有分布式查询运行时，整个 bucket 可以清空。
* 每条查询的全部中间文件都在 `<shuffle_path>/q-<查询ID>/` 下，查询结束（成功或失败）由协调者删除。
* 兜底清理：给这个 bucket 配置生命周期规则（例如 1 天过期）；另外主节点每 10 分钟删除超过 `cluster.sharding.shuffle_ttl`（默认 6 小时）且协调者已不在成员列表里的查询目录。
* **安全检查**：启动时如果 `shuffle_path` 与 `ducklake_path`、`ducklake_meta`、`cluster.lease` 是同一个前缀或互相包含，拒绝启动 sharding（因为清理会删除这个路径下的内容）。
* 临时 bucket 可以放在另一套更快的对象存储上（例如 NVMe 上的 SILO/MinIO），不必和业务数据在同一套存储。
* 凭据：默认与业务 bucket 相同（环境变量），也可以用 `SLACKERDB_SHUFFLE_AWS_ACCESS_KEY_ID` / `..._SECRET_ACCESS_KEY` 单独指定，`cluster.sharding.shuffle_s3_endpoint` 单独指定地址。

曾比较过的其他位置：

| 方案 | 不作为默认的原因 |
|---|---|
| worker 本地磁盘 + HTTP 读取（Spark 方式） | 中间数据跟节点绑定：节点宕机要重跑它的全部上游任务；节点在查询结束前不能下线，与"随意增删节点"冲突 |
| 内存流式传输（Arrow IPC，MPP 方式） | 任何一个节点宕机整条查询失败；需要反压和内存控制；工作量最大 |

两者等实测证明对象存储是瓶颈再考虑。对象数量的优化（后期）：每个上游任务只写一个按 `__p` 排序的 Parquet 文件，下游用 `WHERE __p = 5` 靠行组的 min/max 统计只读自己那部分，对象数从"上游任务数 × 分区数"降到"上游任务数"。

### 5.6 小结果不经过对象存储

scatter-gather 的局部聚合结果通常很小（几百到几万行）。worker 直接把结果通过 PG 连接返回给协调者，协调者写进本机临时表，再执行最终阶段。超过 `cluster.sharding.inline_result_rows`（默认 100 000 行）才改为写临时 bucket。

### 5.7 共享存储的并发上限

sharding 把一条查询的扫描和 shuffle 分到多个节点**同时**做，对共享存储的压力是单机的 N 倍。存储被打满时，受影响的不只是这条查询：同一个对象存储上的租约续约、其他会话的读写都会变慢。PVE 上 6 个 worker 同时冷扫描时，小对象请求卡到 15 秒，主节点降级、断开所有连接（§15.6.2）。所以协调者必须限制 sharding 同时打到共享存储上的量。

**为什么上限放在协调者、单位是任务。** DuckDB 没有限制 S3 带宽或并发请求数的设置；一条查询同时发出的请求数大致等于它可用的线程数。而 `threads` 只能全局设置（`SET SESSION threads` 报 `option "threads" cannot be set locally`），给 sharding 的会话降线程会影响同一节点上的其他会话，违反零影响。所以只能在协调者这一层控制"同时有几个任务在访问共享存储"：每个任务仍用满它所在节点的线程，上限控制的是同时在扫描或写 shuffle 的任务数。

**机制。**

1. **固定上限**：`cluster.sharding.max_storage_tasks`。协调者同时下发、正在执行的扫描 / shuffle 任务不超过它，其余任务排队，有任务完成再补上。只读本机临时表的最终阶段不计入。
2. **按存储延迟退避**：协调者每隔 `cluster.sharding.storage_probe_ms`（默认 500 毫秒）对共享存储做一次小对象写和读，与租约是同一种请求。延迟超过 `cluster.sharding.storage_latency_ms`（默认取 `cluster.lease_request_timeout_ms` 的一半）时，允许的并发任务数减半（最少 1）；连续 10 秒低于阈值的 1/4 时加 1，直到固定上限。
3. **不需要协调者之间互相通信。** 同一时刻可能有多个协调者（每个开了 sharding 的节点都能当协调者），各自的固定上限加起来可能超过存储能承受的量。但所有协调者探测的是同一个存储、看到的是同一个延迟，延迟升高时会一起退避，与 TCP 拥塞控制的道理相同。不需要把"全局任务数"放到 S3 上协调。
4. 退避只让 sharding 查询变慢，不会失败；回退本机执行的查询不受上限约束（它们本来就是现在的行为）。

**判定标准**（§2.4 "sharding 负载不影响集群"）：在**默认租约时序**下，用全部 worker 同时冷扫描最大的表，探测到的小对象请求最大延迟低于 `cluster.lease_request_timeout_ms`，主节点没有降级。

**PVE 实测（2026-12-14，§15.7.1）**：只靠第 1 条的固定上限守不住判定。K=1、2、3、4、6 每一轮主节点都降级；只放一个 worker 扫描时，Q18 的高基数聚合仍把小对象延迟推到 3.3 秒，Q18 的单机基线也能推到 1.7 秒。所以固定上限只能当上界，真正要起作用的是第 2 条的按延迟退避，并配合把扫描和 shuffle 的请求拆小。

**复核（§15.7.2）**：触发降级的只有要写几 GB shuffle 的 Q18、QD 和单机执行的 Q18；Q1 在 6 个节点同时冷读（SILO 出口 858 MB/s）时探针最大只有 263 ms。这次测试里主节点同时是协调者、worker 0 和单机基线的执行节点，存储变慢和主节点自身负载两个原因混在一起。而且单机执行的 Q18 也能让主节点降级，这首先是 cluster 本身的问题（默认租约时序在这类存储上过紧），不是 sharding 的并发上限能解决的。按延迟退避暂不定为 P1 的方案，先按 §15.7.2 的补充测试分开两个原因。

**P0 已实现的部分**：`ShardTpch` 的 `-Dconcurrency`（即固定上限）和 `-Dprobe` 存储延迟探针（tools/dbsharding/p0-tpch/README.md §2.5）。按延迟退避要等 §15.7 的结果：如果固定上限加一个合理的默认值就够了，P1 先只做固定上限。

## 6. 计划器

### 6.1 方法：在 DuckDB 的语法树上改写，不认识就回退

* 用 DuckDB 自己的 `json_serialize_sql()` 把 SQL 解析成语法树（JSON），在 Java 里识别支持的形态并改写成各阶段的 SQL，再用 `json_deserialize_sql()` 生成 SQL 文本。已在 DuckDB 2.0.1 上确认这个往返可用。解析的就是 DuckDB 方言本身，不存在方言不兼容的问题。
* 需要类型和表信息时，用 `DESCRIBE`、`ducklake_plan_scan`、`ducklake_table_info` 查询。
* **任何没有识别的结构**（不认识的子查询形态、不能确定能否分布执行的函数、非 DuckLake 表、事务里已有未提交的写入、PL/SQL 块等）都**整条回退到本机执行**。回退走的是现有路径，不是错误；`EXPLAIN SHARDING` 和日志里写明原因。
* 函数采用**白名单**：只有确认是确定性、逐行计算的函数才允许出现在分布执行的阶段里。`random()`、`now()`、`nextval()` 等出现时回退（或在协调者先求值一次再下发，后期）。

不选 Apache Calcite：它要求把 DuckDB 方言翻译成另一套语法和类型系统，覆盖不全的地方会悄悄改变语义，而且要引入一整套优化器。

### 6.2 聚合拆分

`count→sum(count)`，`sum→sum(sum)`，`avg→sum(sum)/sum(count)`，`min/max→min/max`，`bool_and/bool_or` 同理。不在表里的聚合函数不拆分，改为"先按分组键 shuffle，再在分区内做完整聚合"，对任何聚合函数都正确。

### 6.3 何时走分布式

会话参数（只在 sharding 端口上存在）：

* `off`：交给与现有端口相同的处理逻辑。
* `auto`（sharding 端口的默认值）：形态支持，并且协调者估算的扫描量（文件总大小）超过 `cluster.sharding.min_scan_bytes`（默认 2 GB）时才分布执行，否则本机执行。高并发短查询、点查询因此始终在本机。
* `on`：形态支持就分布执行（测试和比对用）。

`EXPLAIN SHARDING <sql>` 输出阶段、任务数、分区数、每个阶段的 SQL，以及不能分布执行时的回退原因。

## 7. 适配各种业务场景

目标是"各种业务场景都能用"，而不是"某类查询特别快"。所以衡量标准有两条：**任何 SQL 结果都正确**（靠回退保证），以及**能分布执行的比例尽量高**（靠逐期扩大支持的形态）。

### 7.1 场景与预期行为

| 场景 | 典型 SQL | sharding 下的行为 |
|---|---|---|
| 高并发短查询、点查询 | 按主键查、小范围过滤 | 建议连现有端口；连到 sharding 端口时低于门槛，本机执行 |
| 报表、BI 聚合 | 大表过滤 + GROUP BY 低基数维度 + 维表 Join | scatter-gather + 广播 Join（P1） |
| 即席探索 | 大范围扫描、Top-N、`count(DISTINCT)` | P1 覆盖扫描和 Top-N；DISTINCT 在键可共置时 P2 覆盖，否则本机执行 |
| 关联分析 | 两张或多张大表 Join | 键可共置时 P2（§5.3.5、§5.3.6），否则本机执行（通用 shuffle 暂缓，§1.4） |
| 用户行为、时序分析 | 窗口函数、`PARTITION BY user_id` | 本机执行（通用 shuffle 暂缓）；数据按 `user_id` 共置时可在 P2 之后考虑 |
| ETL / 数据加工 | `INSERT INTO ... SELECT`、`CREATE TABLE AS` | 分布式写入 + 一次提交（P2，§9） |
| 导出 | `COPY (SELECT ...) TO 's3://...'` | 各任务直接写各自的文件（P2） |
| 事务内的读写混合 | `BEGIN; UPDATE ...; SELECT ...; COMMIT` | 本机执行（事务内有未提交写入时始终回退） |

### 7.2 覆盖率怎么衡量

* **标准语料**：TPC-H 22 条、TPC-DS 99 条，以及 DuckDB 自带 sqllogictest 中的 SELECT 语句。
* **真实负载**：dbserver 已有 SQL 历史（`sql_history`）。提供一个离线分析命令，对历史里的每条 SQL 只做规划、不执行，统计"能分布执行 / 回退"的比例和回退原因排行。每期开始时用它决定下一步先支持哪些形态，这比凭猜测排优先级可靠。
* **`sql_history` 记录了什么。** 表 `SQL_HISTORY` 记录 SQL 文本、开始和结束时间、耗时（`Elapsed`）、返回码、影响行数（查询为返回行数）、错误信息和会话。打开 `sql_history_stats=ON` 后（master `0574fe5c`，2026-12-13；与 sharding 无关，是 dbserver 自身的功能，默认 OFF），执行成功的语句还会记下执行统计，取自 DuckDB 的查询级 profiling：
  * `ExecTime`：DuckDB 执行耗时（秒），**不含**把结果发给客户端的时间。覆盖率分析按它算耗时，不用 `Elapsed`：`Elapsed` 只精确到秒，而且会把被网络或客户端拖慢的大结果集算成慢查询，这类查询 sharding 帮不上忙；
  * `CpuTime`：各线程耗时之和。`CpuTime / ExecTime` 接近单机线程数，说明单机已经吃满 CPU，这类查询分布执行的收益最大；
  * `RowsScanned`、`BytesScanned`、`RowGroupsScanned` / `RowGroupsTotal`：扫描量和过滤裁剪的效果，用来判断是否超过分布执行的门槛 `cluster.sharding.min_scan_bytes`（§10）；
  * `BytesRead` / `BytesWritten`：读写文件的字节数（含 S3），区分 IO 密集和计算密集；
  * `MemoryAllocated`（累计分配量，不是峰值）、`BytesSpilled`：溢出到磁盘的查询是 sharding 分摊内存的候选；
  * `PeakBufferMemory` 是**整个进程**的峰值，有并发查询时会把它们算进去，不能当作单条语句的内存，分析时不用它。
  * 实测开销：每条语句多约 0.01～0.1 毫秒。执行失败、由服务端直接应答的语句（SET、SHOW、事务控制）统计为空。
* **离线分析还要补的**（不改 dbserver，遵守零影响）：
  * 形态：用 `json_serialize_sql` 解析 SQL 文本，结合目录判断引用了哪些表、是什么形态；
  * 能否共置：从目录取 Join 键、GROUP BY 键上每个文件的最小 / 最大值，看区间是否重叠（§5.3.6）；
  * 没开 `sql_history_stats` 的历史：从 DuckLake 目录取所引用表的大小（`ducklake_list_files`）估算扫描量，或在测试环境上回放耗时排前的慢查询的 `EXPLAIN ANALYZE`。
* **按耗时占比衡量**，不按条数：只看 `ExecTime` 超过阈值（例如 10 秒）的慢查询，统计各类形态（scatter-gather、广播、可共置、需要通用 shuffle、不可拆）占慢查询总耗时的比例。这个比例决定是否进入 P1，以及通用 shuffle 是否值得做（§1.4）。
* 每期的完成标准里写明覆盖率目标，并且所有能分布执行的 SQL 都要通过与本机结果的比对（§2.4）。

## 8. 如何保持异构与无状态

| 现有优点 | sharding 模式下 |
|---|---|
| 平台无关 | 任务是 SQL 文本，中间数据是 Parquet，分区函数是 DuckDB 的确定性哈希，都与平台无关。dbsharding 是纯 Java 模块；唯一的原生改动是 `ducklake_plan_scan` / `ducklake_scan_task`，随 moraine 扩展一起构建，各平台本来就要构建这个扩展 |
| 处理能力不同的节点混用 | 成员心跳里带 `threads`、`memory_limit`、架构，协调者按 `threads` 加权分配任务。任务粒度小（128 MB），慢节点自然少拿任务 |
| 节点无状态 | worker 不保存任何跨查询的状态。中间数据在临时 bucket，节点宕机不丢任何已完成的中间结果 |
| 随意增删节点 | 新节点出现在成员列表后，下一个阶段的任务就会分给它；节点下线前执行 `CALL sharding_drain()`，不再接新任务，手上的做完再退出；直接宕机见 §8.2 |

### 8.1 成员列表

现在的租约只记录主节点。sharding 需要知道所有可用的 worker，沿用"共享状态都放 S3"的原则：

* 节点级开关打开的节点每 2 秒写一次 `s3://<lease 所在前缀>/members/<node_id>.json`：PG 地址、构建标识、`threads`、`memory_limit`、架构、是否接受任务。
* 协调者 LIST 这个前缀（缓存 2 秒），10 秒内有更新、构建标识与自己相同、接受任务的节点才算可用 worker。判断是否过期用 S3 返回的 `LastModified`，不需要时钟同步。
* 主节点是否出现在可用 worker 里由 `cluster.sharding.primary_as_worker` 决定（默认 `false`：它的 CPU 要优先给所有成员的元数据请求；节点少时可以打开）。主节点身份变化时（换主），心跳里的"是否接受任务"随之更新。
* 不依赖节点之间的网络，也不需要选主；节点退出时删除自己的对象，宕机的对象 10 秒后自然失效。

### 8.2 容错

* **任务失败或 worker 宕机**（连接断开、心跳失效）：协调者把这个任务换一个 worker 重跑，同一任务最多重试 `cluster.sharding.task_retries`（默认 2）次。每次尝试写到自己的路径（`t3-a0`、`t3-a1`），下游只读协调者明确列出的成功尝试，重跑不会产生重复数据。
* **慢任务**：一个阶段的其他任务都已完成，某个任务的耗时超过中位数的 3 倍时，在另一个 worker 上启动备份尝试，先完成的生效（P2）。
* **协调者宕机**：整条查询失败，客户端连接断开（`08006`），由客户端重连重试，与今天节点宕机时的行为一致。中间文件由 §5.5 的清理处理。
* **换主**：worker 读 catalog 经 REST，换主期间任务会因元数据请求失败而失败，按任务重试处理；扫描数据不经过主节点，已在执行的扫描不受影响。
* **快照过期**：整条查询失败，返回 `72000`。

## 9. 分布式写入（P2）

`INSERT INTO t SELECT ...` 和 `CREATE TABLE t AS SELECT ...`：

1. 最后一个阶段的各个任务把结果直接写成 Parquet，放到表的 `ducklake_path` 下（按 DuckLake 的目录规则）。
2. 协调者在**一个事务**里调用 `ducklake_add_data_files` 登记这些文件，经主节点一次提交。
3. 提交失败（冲突 `40001` 等）就删除这些文件，错误返回给客户端。

写入的计算和 S3 带宽分摊到所有节点，提交仍然只有一次，仍由主节点单写者完成，不改变写入安全模型。

## 10. 模块与配置

```
dbsharding/                      新 Maven 模块，纯 Java
  server/    sharding 端口的监听与 pipeline
  handler/   ShardingHandler：决定分布执行，或交给现有处理逻辑
  planner/   语法树改写、形态识别、聚合拆分、函数白名单、回退原因
  exec/      协调者：阶段调度、任务分配、重试、结果拼接
  member/    S3 成员心跳与成员列表
  shuffle/   临时 bucket 路径、清理、安全检查
  tools/     SQL 历史离线覆盖率分析
```

* 依赖 `dbmoraine`（集群配置、S3 客户端、租约路径）。dbserver 只在启动时按节点级开关反射加载它，并开 sharding 端口（§2.2）。
* 只有 `cluster.mode=rest` 的 moraine 集群支持 sharding；其他元数据方式（PostgreSQL 等）下所有节点也都能读写同一个湖，原则上同样适用，后期再评估。

| 参数 | 默认 | 说明 |
|---|---|---|
| `cluster.sharding.enabled` | `false` | 节点级开关（§2.1） |
| `cluster.sharding.port` | 开关打开时必填 | sharding 端口，必须与 `port` 不同 |
| `cluster.sharding.address` | `cluster.address` 的主机 + `cluster.sharding.port` | 对客户端和 dbproxy 公布的 sharding 端口地址 |
| `cluster.sharding.shuffle_path` | 开关打开时必填 | 临时 bucket，如 `s3://slackerdb-tmp/prod/`（§5.5） |
| `cluster.sharding.shuffle_s3_endpoint` | 同 `cluster.s3_endpoint` | 临时 bucket 所在的存储地址 |
| `cluster.sharding.shuffle_ttl` | `6h` | 兜底清理的时限 |
| `cluster.sharding.primary_as_worker` | `false` | 主节点是否接受任务 |
| `cluster.sharding.task_bytes` | `128MB` | 每个扫描任务处理的 Parquet 大小，即 `ducklake_plan_scan` 的 `target_split_size`（P0 实测后再定） |
| `cluster.sharding.max_tasks_per_node` | `threads / 2` | 一个节点同时执行的任务数 |
| `cluster.sharding.max_storage_tasks` | 由 §15.7 定 | 一个协调者同时执行的扫描 / shuffle 任务数上限，即对共享存储的并发上限（§5.7） |
| `cluster.sharding.storage_probe_ms` | `500` | 存储延迟探测的间隔，`0` 关闭按延迟退避 |
| `cluster.sharding.storage_latency_ms` | `cluster.lease_request_timeout_ms / 2` | 存储延迟超过它就把并发任务数减半 |
| `cluster.sharding.min_scan_bytes` | `2GB` | `auto` 模式下走分布式的门槛 |
| `cluster.sharding.broadcast_bytes` | `256MB` | 小表判断门槛 |
| `cluster.sharding.inline_result_rows` | `100000` | 小结果直接返回的上限 |
| `cluster.sharding.task_retries` | `2` | |

内部任务连接的令牌从环境变量 `SLACKERDB_CLUSTER_TASK_TOKEN` 读取，与 `SLACKERDB_CLUSTER_REST_TOKEN` 的做法相同。

## 11. 曾考虑的其他方案

| 方案 | 不选的原因 |
|---|---|
| DuckDB C++ 扩展，在物理计划里插入 exchange 算子，节点之间流式传输 | 性能最好，但要跟着 DuckDB 每个版本的内部接口改；每个平台都要构建原生代码；工作量是本方案的数倍。可作为本方案证明价值之后的演进方向 |
| 用 Spark / Trino / DataFusion Ballista 读 DuckLake | 失去 DuckDB 的 SQL 方言和函数兼容；引入另一套重量级运行时；客户端看到的不再是同一个数据库 |
| 数据预分区存放（shared-nothing） | 直接破坏无状态和随意增删节点 |
| DeepSeek smallpond（DuckDB + Ray + 3FS） | 思路最接近：按分区执行 DuckDB SQL，经共享存储 shuffle。本方案沿用这个思路，但不引入 Ray，调度由 SlackerDB 自己完成，并接到 PG 协议和 DuckLake 快照上 |

## 12. 路线验证与对上游的说明

**暂不向上游（duckdb/ducklake、morainedb/moraine）提交任何 issue 或 PR。** 补丁只放在 robotslacker/moraine fork 的独立分支上。下面两件事都做完、并由用户确认后，才讨论是否提交。

### 12.1 如何证明这条路线有效

路线有效，指三件事同时成立：结果正确、确实更快、没有副作用。每一件都要有可复现的证据。

| 要证明的 | 证据 | 判定 |
|---|---|---|
| 两个函数的结果正确 | sqllogictest：`ducklake_plan_scan` 按不同的 `target_split_size` 规划，`ducklake_scan_task` 执行全部任务，合起来与整表扫描逐行相同。覆盖删除文件、更新后的文件、改名列、新增列、删除列、内联数据、分区表、加密文件 | 全部相同 |
| 分区函数跨平台一致 | Linux x86-64、Linux ARM64、Windows 上对同一批值（各种类型，含 NULL、浮点 -0.0/NaN、长字符串、嵌套类型）计算 `hash()`，逐个比对 | 全部相同 |
| scatter-gather 有效 | TPC-H SF100，PVE 环境（6 × 8 vCPU）：Q1、Q6（单表聚合）、Q3、Q5（广播 Join），1/2/4/6 个节点 | 6 节点耗时 ≤ 单机的 1/4 |
| shuffle 有效 | 同上：Q9、Q18（大表 Join）和一个高基数 `count(DISTINCT)`；另加一个单机内存放不下（会溢出到磁盘或失败）的用例 | 6 节点明显快于单机；单机放不下的用例能完成 |
| shuffle 的代价可接受 | 记录临时 bucket 的写入、读取字节数和请求数，对比查询本身扫描的字节数 | 写出报告，作为门槛（`min_scan_bytes`）的依据 |
| 没有副作用 | §2.4 的全部验证 | 全部通过 |

P0 用手工拆分的阶段 SQL 完成"有效"这部分验证（不写调度器），尽早知道这条路线值不值得做。

### 12.2 如何向上游说明为什么需要这个 PR

上游接受的理由不能是"SlackerDB 需要"，而应是"DuckLake 的通用能力缺口"。准备的材料：

1. **缺口本身**：DuckLake 没有办法让多个进程各读一张表的一部分，同时保持正确的删除、schema 演进和内联数据语义。Iceberg 有对应的能力（scan planning：把一次扫描拆成多个 FileScanTask 交给不同的 worker，REST catalog 规范里也有 `planTableScan` / `fetchScanTasks`），这是 Spark、Trino、Ray/Daft 等分布式引擎读 Iceberg 的基础。DuckLake 要被分布式引擎使用，同样需要它。
2. **改动小且只新增**：规划已经存在（REST 的 `Select`），只是把它暴露到 SQL 并补上执行的一半，模型完全按 Iceberg 的 FileScanTask；不改变任何现有行为；附带完整的 sqllogictest。
3. **有真实使用的数据**：§12.1 的性能结果，说明这个能力在实际系统里带来的收益。

提交前先在 issue 里描述问题和设计，听取维护者意见（例如他们可能更希望用 `AT (...)` 子句或扫描参数的形式，而不是新表函数），再决定 PR 的具体形式。这一步也要等用户确认。

## 13. 分期计划

| 期 | 内容 | 完成标准 |
|---|---|---|
| **P0 验证** | ① fork 上实现 `ducklake_plan_scan` / `ducklake_scan_task` 并完成 §12.1 的正确性测试（已完成）；② `hash()` 跨平台比对（已完成）；③ 手工把 TPC-H 拆成阶段 SQL，在 PVE 上测出加速比和 shuffle 代价（初测已完成，§15.6）；④ SQL 历史覆盖率分析工具的雏形，在一份真实 SQL 历史上按耗时占比统计可分布执行的比例 | scatter-gather 达标（已达标）；④ 的占比超过门槛（§1.4），用户确认后进入 P1 |
| P1 | 节点级开关、sharding 端口与零影响验证（§2.4）；成员心跳；协调者与任务下发，含共享存储的并发上限（§5.7）；scatter-gather + 广播 Join + Top-N；`EXPLAIN SHARDING`；任务重试；临时 bucket 与清理 | 零影响验证全部通过（含 sharding 负载下集群稳定）；TPC-H 中 scatter-gather 类查询自动分布执行且结果与本机一致；冷、热两种缓存状态下各测一次加速比 |
| P2 | 共置 Join / 聚合（按桶 §5.3.5、按文件键范围 §5.3.6）；分布式写入与导出（§9）；`UNION ALL`、CTE；慢任务备份；混合平台集群测试 | 可共置的 TPC-H 查询（Q3、Q18 等）不经 shuffle 分布执行且结果一致；其余明确回退；x86 + ARM + Windows 混合集群通过 |
| 待定 | 通用 hash shuffle（任意大表 Join、高基数 DISTINCT、不可分解聚合）、窗口函数、全局排序、倾斜处理 | 只有满足 §1.4 的两个条件才立项，届时另行设计 shuffle 存储 |

每一期都单独合入 master，每一期都要重新跑 §2.4 的零影响验证。

## 14. 仍待讨论

1. **P0 用哪份真实 SQL 历史做覆盖率分析？** 需要一个开了 `sql_history` 和 `sql_history_stats` 的真实或接近真实的环境，积累一段时间（例如一到两周）的负载后再分析。
2. **临时 bucket 放在哪套存储上？** 范围收窄后，临时 bucket 只承载广播数据和局部结果，数据量小，与业务数据同一套 SILO 的另一个 bucket 即可；通用 shuffle 立项时再重新评估。
3. **§1.4 门槛的具体数字**：慢查询的阈值（例如 10 秒）、进入 P1 的耗时占比（例如 30%）、停在 P0 的占比（例如 10%）。
4. **目标部署的存储带宽是多少？** §15.6.3 表明，冷数据的扫描和所有 shuffle 都受共享存储总带宽限制。PVE 的单台 SILO 约 120 MB/s；生产上用的对象存储（节点数、网卡、是否云上 S3）决定 sharding 在冷数据上能不能加速，以及通用 shuffle 有没有可能成立。

## 15. P0 进展

### 15.1 ducklake_plan_scan / ducklake_scan_task（2026-12-13 已实现）

代码：moraine 分支 `p0-scan-planning`（`fd00a55`，基于 fork 的 `poc-restapi`，已推送到 fork `robotslacker/moraine` 用于 CI 构建），DuckLake 补丁 `patches/ducklake/0018-feat-plan-scans-into-tasks.patch`，测试 `test/sql/scan_planning.test`。**未向任何上游提交。** 归档时整个提交导出在 `tools/dbsharding/moraine-0018/`。

实际接口（与 §5.3.3 的草案相比有几处调整，以这里为准）：

```sql
-- 规划：一行一个任务
SELECT task_id, kind, file_count, task_bytes, record_count, task
FROM ducklake_plan_scan('lake', 'orders',
        schema            => 'main',          -- 可选
        snapshot_version  => 123,             -- 可选，默认当前快照
        target_split_size => '128MB',         -- 可选，也可以是字节数
        open_file_cost    => '4MB');          -- 可选

-- 执行：task 原样传回
SET VARIABLE t0 = (SELECT task FROM ducklake_plan_scan('lake', 'orders') WHERE task_id = 0);
SELECT ... FROM ducklake_scan_task('lake', 'orders', getvariable('t0')) WHERE ...;
```

* **task 是 DuckDB 的 STRUCT**，不是 JSON 字符串：`STRUCT(snapshot_id UBIGINT, table_id UBIGINT, max_file_id BIGINT, kind VARCHAR, data_file_ids UBIGINT[])`。DuckLake 里没有 JSON 解析器，STRUCT 有类型、不用写解析代码。协调者需要传输时用 `to_json(task)`，worker 端 `from_json(...)` 还原，已验证可用；也可以直接写成 STRUCT 字面量。
* **任务只带文件 id，不带文件路径和加密密钥**。worker 按 id 在同一快照下取回文件信息（每个任务一次元数据请求，与普通扫描相同）。这样任务 SQL 进 SQL 历史、审计日志时不会泄露加密密钥。§5.3.3 说的"worker 不需要再请求文件列表"推迟到 P2 再评估。
* **内联行是一个任务，不带内联表名**。REST 挂载把一张表的全部内联行当作一个内联表（名字取当前 schema 版本），直接挂载按 schema 版本分成多个内联表，两边的名字对不上。所以 `inlined` 任务的含义是"这张表在该快照下的全部内联行"，由执行它的节点按自己的挂载方式去读。这是在测试里发现的：主节点直接挂载、成员经 REST 挂载，规划和执行在不同节点时名字不一致。
* **过期检测**：`max_file_id` 是规划时该快照下可见的最大文件 id。执行时重新列一次文件，最大 id 变了（例如内联数据被 flush 成文件、文件被清理），或者任务里的文件已经不可见，就报错 `TransactionContext Error: The scan task of snapshot N is stale ... plan the scan again`，由协调者重新规划。不会悄悄少读或多读。
* **任务扫描不使用整表统计信息**。DuckLake 在快照是当前快照时会用整表统计回答 `count(*)`，对一个任务会返回整张表的行数——测试发现了这个错误，已经在任务扫描上关闭统计信息回调（只影响 `ducklake_scan_task`，不影响普通扫描）。
* **任务扫描不再做文件级裁剪**（文件已经由规划确定），但过滤条件仍然下推到 Parquet 读取，按行组统计跳过数据。
* `filters` / `columns` 规划参数（按列统计在规划时裁剪文件）还没有做，P1 再加；行组范围切分放到 P2（§5.3.3）。
* 装箱规则与 Iceberg 相同：按文件顺序，每个文件权重为 max(数据文件 + 删除文件大小, `open_file_cost`)，最多回看 10 个未满的箱子。`record_count` 是文件的行数（删除前），与 Iceberg 的 record count 含义相同；本地元数据没有行数时为 NULL。

对现有代码的改动（§2.3）：只新增两个文件和函数注册；现有类 `DuckLakeMultiFileList` 只**新增一个构造函数**（接收多个内联表），已有的构造函数和方法一行未改。补丁 487 行新增、0 行删除。

### 15.2 验证结果

| 验证 | 结果 |
|---|---|
| 三种挂载方式：本地 DuckDB 元数据、moraine 直接挂载、moraine 经 `ducklake_rest_serve` 用 REST 挂载 | 都通过 |
| 两张测试表：普通表（多文件、删除、改列名、加带默认值的列、UPDATE、内联行）；分区表（结构体、列表、MAP 列、Parquet 删除文件、删列、分区方式从 `region` 改为 `bucket(4, id)`） | 所有任务的结果合起来，与整表扫描逐行相同（`EXCEPT ALL` 双向为 0），每个任务的 `count(*)` 之和也相同 |
| 一个文件一个任务、默认装箱、指定大小装箱 | 都相同 |
| 带过滤条件（等值、LIKE、OR、嵌套字段、`IN`） | 与整表加同样过滤的结果相同 |
| 规划后 flush 内联数据 | 旧任务全部报"过期"，重新规划后结果正确 |
| REST 上规划、直接挂载上执行 | 相同（发现并修复了内联表名问题） |
| 错误输入：别的表的任务、未知 kind、缺字段、非 STRUCT、`target_split_size => 0` | 都报明确的错误 |
| moraine sqllogictest `test/sql/scan_planning.test` | 43 个断言全部通过 |
| `cargo xtask check-patch-pins` | 补丁序列能应用到 DuckDB v2.0.1 对应的 DuckLake |
| `cargo xtask e2e`（moraine 全部测试，含 DuckLake load 测试 315 个和 12 个 sqllogictest 文件） | 全部通过：Rust 测试、DuckLake load 测试 315 个、12 个 sqllogictest 文件共 1855 个断言（含新增的 scan_planning） |

### 15.3 P0 还剩的工作

1. ~~`hash()` 跨平台比对~~：已完成（§15.4）。用户的实际测试机上可以再用同一工具确认一次。
2. TPC-H 阶段 SQL 测试：PVE 初测和失败用例复测都已完成（§15.6），7 条查询结果全部正确。还缺的数据见 §15.6.3 末尾（SILO 网卡与 CPU、冷缓存下的 Q1/Q6、各 worker 数下的 shuffle 量）。
5. 共享存储并发上限的测试（§15.7）：工具已就绪，待 PVE 执行。
3. SQL 历史覆盖率分析工具的雏形（§7.2）。
4. ~~moraine 的 Linux x86-64 构建~~：已完成。fork `p0-scan-planning`（`fd00a55`）的 CI run 49196972024，扩展 sha256 `7e7ba92ecd01a2f0…`。第一次触发的 run 49192968270 因为 GitHub runner 磁盘 I/O 故障卡在 free-disk-space 一步，已取消重跑。

### 15.4 hash() 跨平台比对（2026-12-13 完成）

工具：`tools/dbsharding/hash-compare/`（`HashCompare.java` + `hash_cases.sql`，用法见其 README）。通过 SlackerDB 实际使用的 `duckdb_jdbc` 2.0.1.0 计算 `hash()`，覆盖所有常用类型（整数、DECIMAL 各宽度、FLOAT/DOUBLE 含 ±0.0、NaN、±inf、非规格化数，各种字符串、UUID、ENUM，日期时间各精度、INTERVAL，LIST/ARRAY/STRUCT/MAP/UNION，NULL，多列组合键）共 130 个值，以及 680 万个批量值和它们按 `hash % 16` 分区后的各分区行数。

在 GitHub Actions 的四种 runner 上运行（robotslacker/moraine 的 `p0-hash-compare` 分支，run 49193212286）：

| 平台 | 结果 |
|---|---|
| Linux x86-64（ubuntu-24.04） | 与参考输出完全相同，`cases.csv` 逐字节相同 |
| Linux ARM64（ubuntu-24.04-arm） | 完全相同 |
| Windows x64（windows-2025） | 完全相同 |
| macOS ARM64（macos-15，以及本机） | 完全相同 |

结论：**hash 分区在 x86/ARM/Windows 混合集群上是一致的**，前提仍然是所有节点使用同一版本的 DuckDB（集群已经用租约里的构建标识保证这一点）。

参考输出（本机 macOS ARM64。`os=`、`platform=` 两行因平台而不同，其余各行在任何平台上都必须相同）：

```
duckdb=v2.0.1 8d78114e90
platform=osx_arm64
cases=130 bulk=6800000
section decimal  9 65f45b9e7e606e64b7a97c46287df256
section float    19 03f9c0d72e60db82864611a3d9d91bde
section int      38 935cd87abf73c6e6752dc71e0c4d1979
section multi    4 ab23894f0d328dab8453d1c80845d157
section nested   15 35127688e5135492ec7771d7cab2dec2
section string   23 e79db62e475ca0789b7ed074b3a397a3
section time     22 097e4c0efef653e25b9bbd5424e7410b
bulk    BIGINT                 1000000 712940a41ef38c1468ed96a35a413b15
bulk    DATE                   200000 c5e888a2f0227df9b6425a0b0096c44e
bulk    DECIMAL(18,2)          1000000 712940a41ef38c1468ed96a35a413b15
bulk    DOUBLE                 1000000 742ea818a6e0c2a6d17ed67501936b2c
bulk    INTEGER                1000000 8d39225028e48c2236934fb24abc72d9
bulk    TIMESTAMP              200000 a8edb8b9ba9e5da8df9d4a507957c8ac
bulk    UUID                   200000 230aa4ffb606f6dc5511d301fcc65b10
bulk    VARCHAR                1000000 0b9064f628ded8f541c06376322a4644
bulk    VARCHAR long           200000 2380ccf3b6721521953a56dc229fcf6b
bulk    hash(BIGINT, VARCHAR)  1000000 52b2fd54809caa293d7922cb4a527dac
parts16 BIGINT                 3084c85ea82eb6e6904244a45c1aee80
parts16 DATE                   7c52fb13a44f405fb3b530fffc792515
parts16 DECIMAL(18,2)          3084c85ea82eb6e6904244a45c1aee80
parts16 DOUBLE                 050dec62ed193f37cd75db1953012dd1
parts16 INTEGER                ff5b8f3bf661bbeae2da3cadd32cc79e
parts16 TIMESTAMP              0cc1b5684ad3e5f8195da8180ac01df4
parts16 UUID                   122cf2187d20a83f0043f0fe5b768478
parts16 VARCHAR                46bcd3f2750d7c8d087eab900372e02d
parts16 VARCHAR long           c0f3f1cac68da70788c2b61c0bb540ff
parts16 hash(BIGINT, VARCHAR)  0ab9ec7e2165cf76f8344aca1b0a9d82
all 605035b89a573eb1b1be744fa7720c49
```

同时确认的 hash 语义（与平台无关，计划器要遵守）：

| 情况 | 相等？ | hash 相同？ | 对计划器的要求 |
|---|---|---|---|
| `0.0` 与 `-0.0`；`NaN` 与 `-NaN` | 是 | 是 | 无 |
| `INTERVAL 1 MONTH`、`30 DAY`；`1 DAY`、`24 HOUR` | 是 | 是 | 无 |
| `'Abc'` 与 `'abc'`，NOCASE 排序规则下 | 是 | 是（带排序规则哈希时） | 带排序规则的键要带着排序规则哈希 |
| `1::INTEGER` 与 `1::BIGINT`；`'a'::VARCHAR` 与 `'a'::BLOB` | 是 | 是 | 无 |
| `1.00::DECIMAL(18,2)` 与 `1.000::DECIMAL(18,3)` | 是 | **否** | 先转成同一个 DECIMAL 类型 |
| `1::FLOAT` 与 `1::DOUBLE` | 是 | **否** | 先转成同一个浮点类型 |

### 15.5 TPC-H 阶段 SQL 测试（工具与执行方法）

工具：`tools/dbsharding/p0-tpch/`（`ShardTpch.java`、`tpch.sh`，部署和启停沿用 E24）。范围按 §12.1 而不是只有最初的四条：
* Q1、Q6：单表聚合；
* Q5：广播 Join，广播表经临时前缀分发；
* Q3：一次 shuffle Join；
* Q9：两次 shuffle；
* Q18：shuffle 聚合；
* QD：高基数 `count(DISTINCT)`，单机内存可能放不下的用例。

worker 数取 1、2、4、6，每种重复 3 次，结果与单机执行逐行比较。

执行方式（详见工具 README）：
* 协调者（n1）用 `ducklake_plan_scan` 规划，任务按字节数分给 worker。一个 worker 的全部数据文件合成一个任务：任务就是文件 id 列表，这样每个 worker 只 bind 一次。
* worker 经各自的 PG 端口执行阶段 SQL，阶段之间用 `COPY ... PARTITION_BY (__p)` 写到临时前缀，`__p = hash(键) % W`。
* 每次执行后从 Parquet footer 统计 shuffle 的文件数、行数和字节数，然后删除这次的临时文件。

本机演练（2026-12-13）：Mac 上的 3 个 dbserver 节点（REST 模式），本地 SILO，SF1 与 SF3，7 条查询 × 1/2/3 个 worker。**全部执行的结果与单机执行逐行相同**。本机 3 个节点共用一台机器的 CPU，耗时没有意义。

演练中发现的问题：

| 问题 | 处理 |
|---|---|
| 经 PG 端口执行 `COPY ... (RETURN_STATS)`，结果行之前没有 RowDescription，pgjdbc 报 `Received resultset tuples, but no field structure for them` | dbserver 现有问题，与 sharding 无关。工具改为事后读 Parquet footer。P1 的协调者如果依赖 `RETURN_STATS`，要先修这个问题 |
| DuckDB 的表别名必须写在 `AT (VERSION => ...)` 之前（`lake.t x AT (VERSION => 5)`），写在后面是语法错误 | 计划器生成 SQL 时要注意（§6） |
| dbserver 默认线程数 = memory_limit 的 GB 数 ÷ 10，PVE 节点只有 2 个线程 | 本测试统一 `threads=8`（`DB_THREADS`），不改默认值 |
| 分区目录名含 `=`，删除 S3 对象时路径要按 SigV4 规则编码，否则 403 | `tpch.sh clean` 已处理；P1 的临时文件清理（§5.5）同样要注意 |
| 估算：SF100 的数据约 34 GB；Q18 一次执行的 shuffle 约 3.5 GB | SILO 需要 45 GB 以上空闲；每次执行后删除临时文件 |

### 15.6 PVE 初测结果（2026-12-13）

环境：PVE，6 个 dbserver 节点（8 vCPU、32 GB，`threads=8`、`memory_limit=18.6 GiB`），单台 SILO，SF100（lineitem 600,037,902 行、22.7 GB、200 个文件，快照 209），moraine 扩展 0018（`7e7ba92ecd01a2f0…`）。耗时取最快的一次；代码 699fc2d2 加 §15.6.2 的租约临时补丁（只影响选主，不改查询语义；现在已改为配置项）。

| 查询 | 单机基线 | w=1 | w=2 | w=4 | w=6 | 6 个 worker 加速 | shuffle（w=6） |
|---|---:|---:|---:|---:|---:|---:|---:|
| Q1 | 7.63 s | 8.45 s | 4.46 s | 2.37 s | 1.66 s | 4.59x | 9 KB |
| Q6 | 3.17 s | 3.15 s | 1.84 s | 1.06 s | 0.76 s | 4.15x | 1.6 KB |
| Q5 | 8.78 s | 15.5 s | 12.2 s | 7.58 s | 5.48 s | 1.60x | 21 MB |
| Q3 | 7.66 s | 42.0 s | 47.7 s | 44.5 s | 40.7 s | 0.19x | 2.4 GB |
| Q9 | 28.3 s | 50.1 s | 37.5 s | 34.9 s | 33.2 s | 0.85x | 1.7 GB |
| Q18 | 15.3 s | 74.3 s | 72.0 s | 60.0 s | 失败 | – | – |
| QD | 36.4 s | 86.6 s | 61.3 s | 48.4 s | 失败 | – | – |

结论（2026-12-14 复测后修订，分析见 §15.6.3）：

* **scatter-gather 达到 §12.1 的判定，但只证明了热数据**：Q1、Q6 在 6 个 worker 上的耗时都不到单机的 1/4。w=1 与单机持平，扫描任务、规划和 PG 下发的额外开销很小。6 个 worker 的效率约 70%～77%，剩下的来自最慢 worker 的长尾，以及 n1 同时兼任主节点和协调者。表中取的是 3 次里最快的一次，数据已在 DuckDB 的内存文件缓存里（§15.6.3），测到的是 CPU 的并行加速；冷数据下的加速比还没有测。
* **广播 Join 有效但不多**：Q5 w=1 比单机多 6.7 秒。原因是两个串行阶段（先写广播文件，各 worker 再从 S3 读回），以及每个 worker 都要整表读一遍 customer；单机执行时这些在一条流水线里完成。
* **经对象存储的 shuffle 不成立，已由四条查询确认**：Q3 在 1～6 个 worker 下都约 42 秒，不随 worker 数下降。Q9、QD、Q18 加 worker 后趋近一个下限，下限正好等于"shuffle 量写入再读回 / 约 120 MB/s"（§15.6.3）。所有 worker 共用一台 SILO，加 worker 只会更挤。
* **全部 7 条查询结果正确**：Q18、QD 在 6 个 worker 下的失败不是拆分错误，是 SILO 卡顿导致主节点租约超时、连接被断开；全新集群上复测通过（§15.6.1）。这同时暴露了 sharding 负载影响集群稳定的问题（§15.6.2、§1.4）。

据此收窄了范围（§1.4）：通用 shuffle 暂缓，P2 改为共置 Join / 聚合（§5.3.6）和分布式写入。

#### 15.6.1 Q18、QD 的 6 worker 复测（2026-12-14）

主跑里这两格各 3 次都失败在同一处：`scan on worker 4`（第 5 台节点 n5）的连接被关闭，扫描进行到 24～38 秒时中断。随后在全新集群上单独复测，两次都正确：

| 查询 | 单机基线 | w=6 | 加速 | shuffle@6 | 正确性 |
|---|---:|---:|---:|---:|---|
| Q18 | 10.5 s（36.1 s 冷） | 56.6 s（83.2 s） | 0.18x | 3.5 GB | 2 ok |
| QD | 30.3 s | 42.1 s | 0.72x | 2.2 GB | 2 ok |

复测的基线是热缓存（Q18 10.5 秒，主表里 15.3 秒），口径略有差别；QD 的 0.72x 与主表 w=4 的 0.75x 一致，Q18 无论 w=4 还是 w=6 都远慢于单机。

失败原因：两次失败的时刻（14:00:30、14:12:34）主节点 n1 的租约续约都卡满 15 秒才超时；n5 进程没有重启、没有 OOM、没有租约告警，日志无 ERROR。全新集群上同一格一次就跑通，说明这是 SILO 在 6 个 worker 同时扫 21～22 GB 时整体卡顿带来的时序问题，不是阶段 SQL 拆分错误。

#### 15.6.2 环境问题：租约续约被 S3 抖动打断（复现时必须知道）

租约的 S3 请求超时原来是 1 秒，`demoteAfter` 3 秒。SILO 在湖里大量写/读 Parquet 时，小对象 PUT 会卡 1.3 秒（SF100 load 阶段）、10 秒（run 阶段）、甚至 15 秒（Q18/QD 的 6 worker 扫描期）。后果是主节点自降级，`demoteTimeout` 5 秒内没 detach 完就 halt，客户端全部 `connection closed`。SF1 load、SF100 load、第一轮 run 都因此中断过。

当时的临时处理：改下面三处后重新 `e24.sh deploy`，之后 200 批 load（26 分钟）与 53 分钟的 run 都没有再降级：

* `ClusterNode`：租约 S3 客户端请求超时 `Duration.ofSeconds(1)` → `15`；
* `LeaseConfig`：`ttl` 5 秒 → 60 秒，`renewInterval` 1 秒、`demoteAfter` 3 秒 → 30 秒；
* `tools/cluster-poc/e24/e24.sh`：`log_level=INFO` → `${LOG_LEVEL:-INFO}`，方便临时开 DEBUG。

安全条件不变（`demoteAfter < ttl`、`renewInterval < demoteAfter`）。`ttl` 不能调太大：调到 300 秒时新节点要等旧租约过期 5 分钟才敢竞选，而 `e24.sh start` 只等 120 秒，报 `n1 did not become primary in 120 s`。建议把这几个值做成 `cluster.*` 配置项、默认值保持现状；这次是为了让测试跑完才临时改代码，没有随本提交改动。

**已改为配置项（master `1f9c3004`，2026-12-14）。** 这是 cluster 本身的改进，与 sharding 无关：

| 配置项 | 默认（与原来相同） | PVE 测试用的值 |
|---|---:|---:|
| `cluster.lease_request_timeout_ms` | 1000 | 15000 |
| `cluster.lease_ttl_ms` | 5000 | 60000 |
| `cluster.lease_renew_interval_ms` | 1000 | 1000 |
| `cluster.lease_demote_after_ms` | 3000 | 30000 |

* 启动时检查 `renew_interval < demote_after < ttl`，以及 `request_timeout < demote_after`（否则一次卡住的请求就会导致降级）；
* StandBy 改为按本节点与持有者写在租约里两者中较长的 TTL 等待：`demote_after < ttl` 是跨节点的条件，各节点配置不同（滚动修改期间）时，原来可能在持有者仍可写入时就竞选；
* `e24.sh` 从 `e24.env` 的 `LEASE_REQUEST_TIMEOUT_MS`、`LEASE_TTL_MS`、`LEASE_RENEW_INTERVAL_MS`、`LEASE_DEMOTE_AFTER_MS` 读取这四项，`log_level` 从 `LOG_LEVEL` 读取。**以后在 PVE 上复测不用再改代码**，在 `e24.env` 里设上表右列的值即可；
* 用法和代价写在集群手册的"租约时序"一节（`docs/zh_cn/18-多节点与集群.adoc`）：主节点真故障时，换主要等旧租约过期，上表的值约 60 秒。


#### 15.6.3 复测后的分析（2026-12-14）

**1. 经 shuffle 的查询，耗时由存储带宽决定。** 对 Q3、Q9、QD、Q18 按"耗时 = 计算 / worker 数 + 固定下限"做最小二乘拟合（w=1、2、4、6；Q18 的 w=6 和基线取复测值）：

| 查询 | 可并行的计算 | 固定下限 | shuffle@6 | 推出的带宽（shuffle × 2 / 下限） | 拟合值（w=1/2/4/6） | 实测值 |
|---|---:|---:|---:|---:|---|---|
| Q3 | ≈ 0 s | 43.8 s | 2.4 GB | 110 MB/s | 43.7 / 43.7 / 43.8 / 43.8 | 42.0 / 47.7 / 44.5 / 40.7 |
| Q9 | 20.2 s | 29.3 s | 1.7 GB | 116 MB/s | 49.4 / 39.3 / 34.3 / 32.6 | 50.1 / 37.5 / 34.9 / 33.2 |
| QD | 52.5 s | 34.5 s | 2.2 GB | 128 MB/s | 86.9 / 60.7 / 47.6 / 43.2 | 86.6 / 61.3 / 48.4 / 42.1 |
| Q18 | 20.8 s | 55.8 s | 3.5 GB | 126 MB/s | 76.5 / 66.2 / 61.0 / 59.2 | 74.3 / 72.0 / 60.0 / 56.6 |

四条形态不同的查询推出的带宽一致（110～130 MB/s），下限就是 shuffle 数据经 SILO 写入再读回的时间，计算部分随 worker 数正常下降。另一个独立的旁证：Q18 单机冷执行 36.1 秒、热执行 10.5 秒，多出的 25 秒读了约 3～4 GB，也是 120～140 MB/s。所以 PVE 上这台 SILO 的有效总带宽约 120 MB/s（相当于一条 1 Gbps 链路；网卡和 CPU 数据仍待确认）。

据此，6 个 worker 要快过单机，shuffle 存储的总带宽要达到：Q9 约 140 MB/s、QD 约 200 MB/s、Q3 约 630 MB/s、Q18 约 1 GB/s（单机基线减去计算部分 / 6，得到 shuffle 允许的时间）。这把 §1.4"通用 shuffle 什么时候再考虑"的第二个条件变成了可以测的数字。注意：shuffle 量只有 w=6 的数据，拟合时假设它不随 worker 数变化。

**2. Q1、Q6 的加速是在热缓存下测得的。** DuckDB 2.0.1 默认 `enable_external_file_cache=true`，读过的远程 Parquet 会留在内存里；dbserver 和 E24 都没有关掉它。Q1 在 6 个 worker 上 1.66 秒扫完 lineitem 的 7 列（按列宽估计约 8～11 GB），单机基线 7.6 秒也相当于每秒 1 GB 以上，远超 SILO 的 120 MB/s，只可能来自内存缓存。因此：
* 热数据下，加速来自 CPU 并行，结论成立；另外 6 个节点的缓存合起来是单机的 6 倍，单机放不下的热数据分到各节点后就能放下，这是 sharding 的额外收益；
* 冷数据下，单机和所有 worker 都从同一台 SILO 读，总带宽不变，在 PVE 这种环境里预计几乎没有加速。冷数据能否加速取决于对象存储能否随并发扩展（例如云上 S3、多节点 SILO），要在目标环境上实测（§14 第 4 项）；
* 主表里 Q18 的基线（15.3 秒）比复测（10.5 秒）慢，可能是主跑中各查询轮流执行、缓存被挤掉了。以后的测试要分别给出冷、热两种口径：工具已经把第一次（冷）的耗时记在括号里，报告应一并给出。

**3. sharding 的负载会影响整个集群。** 6 个 worker 同时冷扫描时，SILO 的小对象请求最长卡 15 秒，主节点续约超时、自降级、断开所有连接（§15.6.2）。共享存储被打满时，受影响的不只是 sharding 查询，还有租约和其他会话的读写。这是 P1 之前必须解决的前提（§1.4、§2.4）。其中租约部分已经改为可配置（§15.6.2）；对共享存储的并发上限，机制见 §5.7，测试见 §15.7。

**4. 对范围收窄（§1.4）的影响。** 结论不变，而且更明确：
* scatter-gather、广播 Join 仍然要做，但收益要按冷热两种口径说清楚；
* 通用 shuffle 暂缓的理由从"推测是 SILO"变成"四条查询一致证明是存储带宽"，重新评估时先测目标环境的存储带宽；
* 新增前提：sharding 对共享存储的并发要有上限（机制 §5.7，待 §15.7 测试），租约要能承受存储抖动（已可配置，§15.6.2）。

**还需要的数据**：~~SILO 的网卡速率和 CPU 占用（确认 120 MB/s 的来源）~~ 已测，见 §15.7.1（网卡是 virtio，`speed` 读不到；出口峰值 858 MB/s、CPU 峰值 70%）；Q1、Q6 在冷缓存下 w=1、6 与单机冷执行的对比；各 worker 数下的 shuffle 量。

### 15.7 共享存储并发上限的测试（含 PVE 执行结果）

目的：确认 §5.7 的固定上限能否让集群在**默认租约时序**（1 / 5 / 1 / 3 秒）下扛住 sharding 负载，并定出 `cluster.sharding.max_storage_tasks` 的默认值。

* 工具：`ShardTpch` 新增 `-Dconcurrency=K`（`tpch.sh` 的 `CONCURRENCY`）：一个阶段最多 K 个 worker 同时执行，其余按顺序等空位；`-Dprobe=500`（`PROBE_MS`）：每 500 毫秒在控制机上用租约同款 S3 客户端（`S3LeaseStore.client`）写一个小对象再读回，记录延迟。探针不经过任何节点，节点上 DuckDB 忙不忙不影响它。汇总表多一张"Storage latency"表，每次请求记在 `tpch-*.probe.csv`。
* 本地验证：对本机 SILO 用 `SIGSTOP` 暂停 2.5 秒，探针测到 2527 毫秒；查询结束时还卡着的请求按已等待的时间计入，并标为 `unfinished`。正常时 p50 约 10 毫秒。
* PVE 上的做法（README §2.5）：先撤掉上次的临时租约补丁、重新部署；不设 `LEASE_*`；`CONCURRENCY` 依次取 2、3、4、6（6 即不限，放在最后，因为预计会复现降级），每轮跑 Q1、Q18、QD，6 个 worker，各 2 次（第 1 次冷、第 2 次热）。
* 判定：探针最大延迟低于 1000 毫秒，且 n1 日志里没有 `leaves term`、`renewal overdue`。满足判定的最大 K 就是默认值的依据；同时记下各 K 下 Q1（热、CPU 密集）的耗时，作为上限的代价。
* 如果 K=2 也不满足（单台 SILO 被两个节点冷扫描就打满），说明固定上限不够，P1 必须做按延迟退避，或者把 shuffle 和扫描的请求进一步拆小。

#### 15.7.1 PVE 执行结果（2026-12-14）

执行条件：8bb5c9bc，默认租约时序（请求超时 1 秒、续约 1 秒、3 秒不续约就降级、TTL 5 秒），沿用上次 SF100 的数据（`PREFIX=tpch100`，快照 209，lineitem 600,037,902 行 / 22.7 GB），每轮 Q1、Q18、QD × 6 worker × 2 次；上一轮的临时租约补丁已按手册第 1 节撤掉。SILO：4 vCPU / 15 GB，`ens18` 是 virtio 网卡（`/sys/class/net/ens18/speed` 返回 -1，取不到速率），测试期间每 5 秒采样一次网卡与 CPU。

| CONCURRENCY | Q1 sharded（热） | Q18 | 探针最大延迟 | 主节点降级 |
|---:|---:|---|---:|---|
| 1 | 8.89 s（0.87x） | sharded 失败 | 3326 ms（sharded 期间） | 是 |
| 2 | 4.59 s（1.67x） | sharded 失败 | 3094 ms（sharded 期间） | 是 |
| 3 | 3.16 s（2.43x） | 单机基线就失败 | 1685 ms（基线期间） | 是 |
| 4 | 3.07 s（2.50x） | sharded 失败 | 7737 ms（sharded 期间） | 是 |
| 6（不限） | 1.71 s（4.48x） | sharded 失败 | 10261 ms（sharded 期间） | 是 |

（K=1 是计划外补跑的一轮，因为 K=2 已经失败。）

结论：

* **没有任何 K 满足判定**：1、2、3、4、6 每一轮 n1 都以 `leaves term …: renewal overdue` 降级，探针最大延迟 1.7～10.3 秒，全部高于 1 秒的请求超时和 3 秒的降级窗口。Q18 断连之后的 `connection closed` 是级联，QD 因此每轮都失败。
* **固定上限不是对症的办法**：探针延迟随 K 增大而变长（3.3 秒 → 10.3 秒），说明限制并发确实减少了同时施加的压力；但只放一个 worker 扫描（K=1）时 Q18 仍把探针打到 3.3 秒。更关键的是 K=3 那一轮：Q18 连**单机基线**都失败了，单节点扫 22 GB 的高基数聚合就让探针到了 1.7 秒。也就是说长尾不是"多少 worker 同时在扫"造成的，单条扫描本身就能触发。
* **Q1 与 Q18 的差别**：Q1（低基数聚合）在所有 K 下探针最大只有 263 ms、从未降级；Q18（`GROUP BY l_orderkey`，1.5 亿分组）每次都触发。差别在扫描期间节点侧的聚合形态，值得作为下一项排查的起点（例如 DuckDB 的聚合是否把读请求推到了长尾、是否有内存压力导致的停顿）。
* **代价**：Q1 从 K=6 的 4.48x 掉到 K=1 的 0.87x，K=2/3/4 分别是 1.67x/2.43x/2.50x。用并发上限换稳定，代价很大而且换不到稳定。
* 按判定，`cluster.sharding.max_storage_tasks` 的默认值**不能**用固定 K 确定。

SILO 侧采样（每 5 秒）：出口峰值 **858 MB/s**（约 6.9 Gbit/s，平均 167 MB/s，对应 6 个 worker 连续读 22 GB 的扫描），CPU 峰值 **70%**（4 核）。所以 §15.6.3 把 120 MB/s 换算成"一条 1 Gbps 链路"并不成立：链路和 SILO 的 CPU 都还有余量。120 MB/s 应理解为 shuffle **写入再读回**这条路径的有效吞吐（小文件多、fsync 多），而长尾更像 SILO 在混合读写时的自身停顿（fsync / 队列），不是带宽或 CPU 打满。

对 P1 的建议：

* 上限改成**按延迟退避**：客户端看到 S3 长尾就把并发压下来，而不是固定一个 K；
* 把扫描和 shuffle 的**请求拆小**（更小的文件组、更小的 Parquet 分片），缩短单次请求，也缩短长尾的暴露面；
* Q18 类高基数聚合先单独查清楚为什么单机扫描就能把 SILO 打到 1.7 秒，再谈上限。

#### 15.7.2 复核：两个原因混在一起，问题首先在 cluster（2026-12-14）

按 §15.7.1 的数字重新看，有三点与上面的结论不同：

**1. 只有写 shuffle 的查询会触发，读不会。** 每轮都会重启集群，Q1 是每轮第一条查询，它的第 1 次是冷数据。K=6 时 5 个冷节点同时从 SILO 读，SILO 出口峰值 858 MB/s 应当就出现在这时，但探针最大只有 263 ms，任何一轮都没有降级。触发降级的是 Q18、QD，它们要写 2.2～3.5 GB 的 shuffle（大量 PUT）。租约续约本身也是一次 PUT（条件写）。这与 SILO 的写路径（fsync、写队列）变慢、读路径不受影响一致，有待原始数据里探针的 PUT 与 GET 分开统计来确认（`tpch-*.probe.csv` 的 `op` 列）。
  * 对 P1 的含义是好消息：P1 的范围是 scatter-gather 和广播 Join，写出量只有 KB～MB 级，目前没有证据表明它会拖垮集群。
  * 对 P2 是警告：分布式写入（CTAS、`INSERT ... SELECT`）同样是大量 PUT，与 shuffle 一样会触发，P2 必须带写入的并发上限。

**2. 主节点自身的负载没有排除。** 测试里 n1 同时是主节点、协调者、worker 0，单机基线也在 n1 上执行，而 `DB_THREADS=8` 正好占满 n1 的 8 个 vCPU。两处迹象：
  * K=3 那一轮在 Q18 的单机基线（只在 n1 上执行）期间降级，但控制机上的探针最大只有 1685 ms。降级需要约 3 秒内续约都不成功。单次 1.7 秒的存储延迟不足以单独造成，除非有连续几次 1 秒以上的请求（每次续约都在 1 秒时超时），这要看 `probe.csv` 里降级时刻前后的明细。如果没有连续的慢请求，就说明 n1 上租约线程看到的延迟比存储本身更差，很可能是 Q18（1.5 亿分组的聚合）压满了 n1 的 CPU 或内存，租约线程和它的 HTTP 请求跟着变慢；
  * K=1 时排在第一个执行的 worker 正好是 n1。
  
  所以"K=1 也降级"不能说明固定上限无效：K=1 时只有 n1 在执行，正好是最坏的位置。

**3. 首先是 cluster 本身的问题。** 单机执行的 Q18 不涉及 sharding，在现有集群上同样会发生；§15.6.2 里 SF1、SF100 的 load（单节点批量写入）也因为同样的原因中断过。即：在单台 SILO 这类存储上，用默认租约时序（1 秒请求超时、3 秒降级），一条大查询或一批大写入就可能让主节点降级、断开所有连接。sharding 只是放大了它。这个问题要在 cluster 层解决，可选的做法：
  * 调大默认租约时序：代价是主节点真故障时换主变慢（例如 5 / 15 / 20 秒，换主约 20 秒）；
  * 租约放到独立的存储上（例如增加 `cluster.lease_s3_endpoint`，指向另一个小的 S3 服务）：数据存储变慢时只影响查询，不再连带断开所有连接，换主速度不变；
  * 主节点上限制本机查询的资源（例如主节点的 DuckDB 线程数少于 vCPU 数），让租约线程总有 CPU 可用。dbserver 的默认线程数（内存 GB 数 ÷ 10，PVE 上是 2）本来就不会占满 CPU，这次是测试为了公平统一设成了 8。

**下一轮测试（分开两个原因）**：
* n1 只当主节点：协调者、worker、单机基线都放在 n2～n6 上（工具需要加一个选项，worker 数最多 5）；
* 探针按 PUT / GET 分开统计；SILO 上同时记录磁盘 I/O（`/proc/diskstats`），n1 上记录 CPU 和 GC；
* 不涉及 sharding 的对照：在 n2 上单独执行 Q18，以及一条大的 CTAS，看主节点是否降级；
* 在这之后再决定：并发上限用固定值还是按延迟退避，以及 cluster 的租约时序和租约存储怎么改。

**需要的原始数据**：这次的 `results.tgz`（尤其是 `tpch-*.probe.csv`、`run-*.n1.warn.log`、`silo-sample.log`），用来按时间对照降级时刻、探针的 PUT / GET 延迟和 SILO 的网卡、CPU。

