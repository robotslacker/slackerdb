# SlackerDB 集群 PoC：moraine 上的主备转发模式

2026 年 12 月在 Mac、Windows x64、Linux AARCH64 上完成，2026-12-11 归档。

**本模式的代码不合入 master，也没有发布。** 它证明了「只依赖 S3 的无状态集群可以做到零写错、单一故障 10 秒内恢复」，
但只解决高可用：连到 StandBy 的连接被整条转发给主节点，计算和数据读写都落在一个节点上。后续工作改为 REST 模式
（原 gitee `poc-restapi` 分支，2026-12-11 合入 master 后删除；方案见 [RESTAPI-POC-PLAN.md](RESTAPI-POC-PLAN.md)）：主节点仍按本文的租约选主、仍是唯一的元数据写者，
但用 DuckLake 的 REST 服务对外提供元数据，其他节点在本机执行 SQL、直接读写 Parquet，实现负载分担。
本文的租约、写入安全、看门狗、错误码和 moraine 上的经验在 REST 模式里沿用。

测试工具在 [`tools/cluster-poc/`](../tools/cluster-poc/README.md)。

## 1. 目标与结论

**目标**：三台 SlackerDB 共用 S3 上的一个 DuckLake，节点本身不保存状态。任一节点故障时：

- **不写错**：确认成功的提交不丢；确定失败的提交不出现；结果未知的提交整批存在或整批不存在；没有重复行，快照号严格递增；
- **单一故障 10 秒内恢复写入**（闸口 3）。

**结论：达成。**

- 三个平台的所有轮次都零写错。每一轮结束后对客户端提交的每个事务逐条对账，长轮次一轮约 160–240 万行。
- 单一故障时写入恢复 p50 为 6–9 秒（Mac：崩溃 6.0 秒、暂停 5.8 秒、主节点到 S3 丢响应 6.8 秒）。
- 2 小时随机混沌在三个平台上都跑满，直连和经 dbproxy 两种接入方式都包括在内，经 dbproxy 的恢复时间与直连相同。

超过 10 秒的情况有三类，都决定单独记录、不算失败：

- 连续故障：新主挂载到一半又出故障，11–17 秒；
- 机器整体变慢、挂载上限加倍之后的那一次换主（约 15–20 秒，机器很慢时更长）；
- S3 本身中断：中断多久就停多久，恢复后约 6 秒选出新主。

**不在范围内**：StandBy 本地读、多主写入、跨区域部署、AWS S3 实测（决定只以 S3 兼容存储 SILO 为准）。

## 2. 架构

```mermaid
flowchart TB
    client["客户端（PG 协议 / JDBC）<br/>多主机连接串或 dbproxy"]
    subgraph nodes[" "]
        direction LR
        b["节点 B · StandBy<br/>按连接转发到主节点<br/>不挂载 catalog"]
        a["节点 A · 主节点<br/>读写挂载 moraine"]
        c["节点 C · StandBy"]
    end
    subgraph s3["S3（同一个 bucket）"]
        lease["租约对象<br/>条件写（If-Match）"]
        catalog["moraine catalog<br/>SlateDB · 写者 epoch fencing"]
        data["Parquet 数据文件"]
    end
    client --> b & a & c
    b -- 转发 --> a
    c -- 转发 --> a
    a -- 读写 --> catalog
    a -- 写 --> data
    a -. 续约 .-> lease
    b -. 读 .-> lease
    c -. 读 .-> lease
```

- 所有共享状态都在一个 bucket 里：租约对象、moraine catalog（SlateDB）、Parquet 数据文件。节点本地没有需要恢复的状态，
  清空本地目录后重启即可重新加入。
- 三个节点运行同一个程序，角色由租约决定。只有主节点加载 moraine 并读写挂载业务湖和系统湖；StandBy 不执行任何 SQL。

### 2.1 按元数据方式分流

只有 moraine 需要程序保证写入唯一和换主，其他元数据服务本身支持多个写者：

| 元数据方式 | 条件 | 节点怎么运行 |
| --- | --- | --- |
| moraine 集群 | `data_dir=:ducklake:`、`ducklake_meta=moraine:s3://...`、配置了 `cluster.name` | 租约选主，只有主节点挂载并写入，StandBy 转发，换主由程序完成 |
| 其他（PostgreSQL、quack、本地文件），以及不配 `cluster.name` 的单节点 moraine | 其余一切情况 | 每个节点直接挂载、都可读写；不选主、不转发。可靠性由元数据服务自己负责。配置了 `cluster.*` 时记一条警告后忽略 |

代码划分：`dbmoraine` 模块放 moraine 特有的全部代码（`lease`：S3 条件写租约；`cluster`：节点角色、StandBy 转发；
`MoraineLakeOptions`：`lake.moraine.*`；`MoraineErrors`：错误码映射与 fence 通知），不依赖 dbserver。
dbserver 只用 `MetadataMode` 分流，用 `MoraineCluster` 把节点接到 `DBInstance`；`DBInstance` 里只留与元数据方式无关的挂钩
（写入闸门、挂载前语句、降级时跳过检查点）。

### 2.2 选主与租约

只用 S3 条件写（`If-Match` / `If-None-Match: *`），不引入 ZooKeeper、etcd，也不依赖节点间的网络或时钟同步。

```mermaid
stateDiagram-v2
    [*] --> StandBy: 启动
    StandBy --> 竞选: 租约 5 秒未变
    竞选 --> StandBy: 条件写失败
    竞选 --> 挂载中: 条件写成功（term+1）
    挂载中 --> StandBy: 挂载超时或租约已变
    挂载中 --> 主节点: 复读租约确认
    主节点 --> 降级: fence、续约失败、提交超时
    降级 --> StandBy: 不自动重挂
```

租约对象是一个很小的 JSON：

```json
{"cluster": "prod", "term": 42, "holder": "node1", "address": "10.0.0.1:5432",
 "renew_count": 1873, "ttl_ms": 5000, "write_id": "6f1c…", "released": false,
 "confirmed": true, "attach_limit_ms": 4000}
```

- `write_id`：条件写结果未知（超时、响应丢失）时，重读对象比对它判断那次写入是否生效。重读也失败就按「未写入」处理，
  下一轮用原 ETag 重试；若其实已生效，下一轮会冲突并降级，只损失一次切换，不会写错。
- `released`：计划内停机时主节点先关闭实例再写入「已交出」，其他节点不必等租约过期。
- `confirmed`、`attach_limit_ms`：上一任是否完成挂载、本任期的挂载上限（见 2.5）。
- `cluster` 与本节点配置不符时拒绝竞选，防止误用其他集群的租约对象。
- 409（AWS S3 对并发条件写可能返回）、412、`If-Match` 遇到 404 都当作「没有赢」，重读后再判断。

| 时序 | 值 | 含义 |
| --- | --- | --- |
| 租约超时 | 5 秒 | StandBy 观察到同一个 ETag 持续这么久，就开始竞选 |
| 续约 / 读取间隔 | 1 秒 | 主节点每秒条件写续约；StandBy 每秒读一次，缓存「任期 + 地址」 |
| 自我降级 | 3 秒 | 主节点距上次续约成功超过 3 秒，停止开启新事务并降级 |
| 单次租约请求超时 | 1 秒 | |

**不需要时钟同步**：租约对象里不存时间戳。StandBy 只用本机单调时钟计算「同一个 ETag 见了多久」，主节点只计算
「距上次续约成功多久」。自我降级的 3 秒明显短于 5 秒，正常情况下旧主先于新主挂载停止写入；进程挂起等异常情况由 fencing 兜底。

**换主时间** ≈ 最后一次续约到故障（≤ 1 秒）+ 租约超时 5 秒 + 读取间隔（≤ 1 秒）+ 新主挂载（1–4 秒），实测单一故障 6–9 秒。

### 2.3 写入安全

正确性由 moraine/SlateDB 的写者 fencing 保证，选主只负责可用性：每次读写挂载都用 manifest 的比较交换把写者 epoch 加一，
epoch 较低的旧写者下一次写 WAL 或 SST 时报 `writer fenced`，不写入任何字节。即使两个节点同时认为自己是主，也只有最后挂载的能提交。

SlackerDB 遵守的规则：

1. **先拿租约再挂载**：只有刚赢得新任期的节点才能读写挂载；挂载完成后复读租约，确认任期仍属于自己才接受写入（`confirmPrimary`）。
2. **被 fence 即降级，绝不自动重挂**：自动重挂会反过来封住新主，形成互相封锁。
3. **续约失败即自我降级**：只为减少无用的提交尝试，正确性仍由规则 2 保证。
4. **结果未知如实上报**：提交已发出但没有确认时返回 `40003`，服务端不重试，由客户端对账。提交要么整体生效、要么整体不生效。
5. **转发不重发**：StandBy 转发的连接中断时只向客户端报错，不在新主上重发。
6. **所有等待都有上限**：SlateDB 写对象存储失败时无限重试（上游认定为设计如此，slatedb#2320），挂载可能永不返回且无法取消，
   恢复后还会完成并封住当时的合法主节点。所以挂载、降级超时后**结束整个进程**，由服务管理器重启，而不是放弃一个 DuckDB 实例。

**写入闸门**：主节点在 PG 端口上处理每条前端报文前检查任期是否有效（只看本机单调时钟，不加锁、不做 I/O），失效即回 `57P03` 并断开。
闸门**只拦会开始执行的报文**（Query、Parse、Bind、Execute、COPY 数据），放行 Sync、Flush、Describe、Close、CopyFail：
JDBC 把 COMMIT 作为 Parse/Bind/Execute/Sync 一次发出，若在 Execute 之后拦下 Sync，已生效的提交会被报成「语句没有执行」。

最危险的接管顺序：节点 X 赢得任期 N+1 后挂载很慢，Y 又赢得 N+2 并完成挂载，随后 X 的挂载才完成，反而封住了 Y。
此时 Y 按规则 2 降级，X 按规则 1 发现任期已不属于自己也放弃写入，等下一轮选主。可用性波动，但不会写错（`slow-attach` 场景专门验证）。

### 2.4 StandBy 转发

- 读到客户端的 StartupMessage 后，连上租约中的主节点，补上 `slackerdb_forwarded_by=<本节点 ID>` 转发过去，之后双向原样转发字节。
  会话状态（事务、预处理语句、临时表、COPY）全部在主节点上。每条连接两个虚拟线程、阻塞读写，没有复用 dbproxy 的 Netty 代码
  （它与 dbproxy 的实例路由耦合，抽出来要改已在生产使用的代码）。
- **防环路**：只转发给「租约持有者且不是自己」；收到带 `slackerdb_forwarded_by` 的连接说明对方把自己当成主节点，直接回 `57P03`。
- **暂时没有主节点**：新连接最多等 `cluster.forward_wait_ms`（10 秒），每 100 ms 重看一次租约，等不到回 `57P03`。客户端只是连接变慢。
  目标回 `57P03`（刚重启的旧主）时同样继续等。主节点连不上、而租约 2.5 秒内刚续过（节点间断网）时立即回 `57P03`，让多主机串换下一个地址。
- **换主**：每 200 ms 检查一次，看到新任期就断开所有连向旧主的连接。读不到租约（存储抖动）不算换主，已有连接保留。
- **取消**：握手时记下主节点回的 BackendKeyData；CancelRequest 按 pid 送回原主节点，且只在该任期仍是当前任期时才送。
- **代价**：多一跳，本机测不出差异（`SELECT 1` p50 155 µs 对直连 165 µs）。

### 2.5 看门狗

| 情况 | 处理 |
| --- | --- |
| 挂载超过上限 | 结束进程（退出码 3）。上限默认 4 秒；上一任没完成挂载时加倍（4 → 8 → 16 … 封顶 60 秒），有一任完成后复位，计数存在租约里。固定上限在机器整体变慢时会让每个节点都在同一处被结束、永远选不出主 |
| 降级（关闭实例）超过 5 秒 | 结束进程。S3 不可用时旧主关闭实例常会超时，属预期 |
| 租约存储 5 分钟没有任何应答 | 结束进程。之前每 30 秒重建一次 S3 客户端；读写失败记 WARN |

**必须有服务管理器**（systemd、Windows 服务等）在进程退出后把它重新拉起，重启后以 StandBy 加入。

### 2.6 错误码

| SQLSTATE | 含义 | 客户端怎么处理 |
| --- | --- | --- |
| `57P03` | 不是主节点或暂时没有主节点，语句**没有执行**。读不到租约的 StandBy 在消息里写明失败了多久和最近一次的错误 | 换连接重试 |
| `08006` 等 | 连接在换主时被断开 | 重连；断在 `COMMIT` 期间按结果未知处理 |
| `40003` | 提交已发出但无法确认（moraine `commit outcome unknown`） | **不能直接重试**，先查数据确认是否生效 |
| `25006` | 本节点已被 fence，没有写入任何内容 | 重连后重试 |
| `40001` | 并发事务冲突（原为 `25000`） | 重试事务 |
| `72000` | 事务读到的快照已被维护过期（原为 `3F000`） | 开新事务重试；快照保留期要长于最长的事务 |
| `57014` | 查询被取消（原为 `XX000`） | |

**换主时已有的连接会被断开，客户端必须重连。** 断开的连接不会自己恢复，在原连接上重试的程序会一直失败。HikariCP 等连接池会剔除
SQLSTATE `08` 开头的连接；自己管理连接的程序遇到 `08xxx`、`57P03` 都应关闭连接、新建后再试，重试要有间隔和上限。

### 2.7 接入

- **JDBC 多主机串**（推荐）：`jdbc:postgresql://n1:5432,n2:5432,n3:5432/lake?connectTimeout=2&socketTimeout=15&loginTimeout=15`。
  `socketTimeout` 必须设：主节点被暂停（虚拟机冻结）时 TCP 不会断开，只有超时才能换节点。
- **dbproxy**：每个集群节点从启动到停机一直发组播通告（不分角色，避免换主时「旧主已 BYE、新主还没 HELLO」的空档）。
  dbproxy 对每条新连接按轮询顺序试组内后端：连不上、在回复任何报文前断开、或第一个回复是 `57P03` 时换下一台。
  此时后端只收到了 StartupMessage，重试不会重复执行语句。原先 dbproxy 只认主节点，整机丢失时新连接被转给死节点长达 13.5 秒；
  改后与直连相同（6.0 秒）。

## 3. 配置

每个节点只有 `cluster.node_id`、`cluster.address` 不同：

```
data=lake
data_dir=:ducklake:
ducklake_meta=moraine:s3://my-bucket/prod/lake
ducklake_path=s3://my-bucket/prod/data/
bind=0.0.0.0
port=5432
memory_limit=3GB

cluster.name=prod
cluster.node_id=node1
cluster.address=10.0.0.1:5432
cluster.lease=s3://my-bucket/prod/lease.json
cluster.s3_endpoint=http://s3-host:9000
cluster.moraine_extension=/opt/slackerdb/ext/moraine.duckdb_extension
advertise_address=239.255.66.77:46677    # 可选：dbproxy 经组播发现节点
```

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `cluster.name` | 必填 | 集群名，写进租约 |
| `cluster.node_id` | `cluster.address` | 集群内唯一 |
| `cluster.address` | 必填 | 其他节点和客户端访问本节点 PG 端口的 `host:port` |
| `cluster.lease` | 必填 | 租约对象 `s3://bucket/key` |
| `cluster.s3_endpoint` / `cluster.s3_region` | 空（AWS）/ `us-east-1` | endpoint 含协议 |
| `cluster.moraine_extension` | 必填 | 扩展文件路径 |
| `cluster.attach_timeout_ms` / `cluster.attach_timeout_max_ms` | 4000 / 60000 | 挂载上限与加倍封顶 |
| `cluster.demote_timeout_ms` | 5000 | 降级上限 |
| `cluster.forward_wait_ms` | 10000 | StandBy 等主节点的上限 |
| `cluster.lease_unreachable_halt_ms` | 300000 | 租约存储无应答多久结束进程，0 关闭 |
| `cluster.moraine_store_memory` | `8MB` | moraine 未写成 L0 的数据上限（见 5.1「挂载耗时随换主次数增长」） |
| `cluster.moraine_cache_memory` | 640 MiB | moraine 块缓存上限 |

运行要求：

- S3 凭据只从环境变量 `AWS_ACCESS_KEY_ID`、`AWS_SECRET_ACCESS_KEY` 读取。
- 所有节点用同一个 moraine 扩展文件，其 DuckDB 版本与 `duckdb_jdbc` 一致（2.0.1），另需 `httpfs`。
- PG 端口固定、`access_mode=READ_WRITE`。
- 挂载前的 `CREATE SECRET` 必须先提交：DuckLake 在自己的内部连接上挂载元数据库，看不到未提交的 secret，moraine 拿不到凭据会一直重试。
  所以挂载期间临时改为自动提交。

### 3.1 自动维护

moraine 只在读写挂载时启动维护线程，所以只在主节点运行。dbserver 只拼挂载选项，调度、重试和记录全部由 moraine 负责：

| 参数 | 默认 | 作用 |
| --- | --- | --- |
| `lake.moraine.maintenance` | `true` | 总开关 |
| `lake.moraine.option.<NAME>` | — | 原样透传为挂载选项 `META_<NAME> <值>`，值是 SQL 字面量，如 `INTERVAL '30 minutes'` |

内置默认（总开关为 `true` 且没配任何 `option.MAINTENANCE_*` 时）：间隔 10 分钟、`KIND 'routine'`、`AFTER_SNAPSHOTS 20000`、
过期 1 小时前的快照、刷内联数据、合并相邻文件、清理 1 小时前的旧文件。不含 `DELETE_ORPHANED_FILES`（设短了会删掉未提交事务写好的文件）
和 `COMPACT_STORE`。

- `KIND 'routine'` 把上次成功的时间存在湖里，换主后新主约 30 秒内接着执行；不设时计时随进程重置，频繁换主会让维护一直不执行。
- 配置了任意一个 `option.MAINTENANCE_*` 就整组替换，不与默认值合并；总开关为 `false` 时又配了 `option.MAINTENANCE_*` 启动报错；
  同一选项同时出现在 `option.*` 和 `ducklake_meta` 的 query 里启动报错。时长写 `INTERVAL`，不写时间戳（挂载选项只求值一次）。
- 查看：`moraine_maintenance_status('lake')`、`moraine_maintenance_progress('lake')`。

**为什么默认开启**：修复前 moraine 每次提交内联数据都把全部快照记录扫一遍（#581），3 小时不维护提交 p50 从 23 ms 升到 228 ms；
修复后定期过期快照仍用于回收存储。

### 3.2 内存

节点进程内存 ≈ `-Xmx` + `memory_limit` + `cluster.moraine_cache_memory` + 约 300 MB，留出余量后不超过物理内存的 80%。
**集群节点要显式设置 `memory_limit`**：DuckLake 的表统计缓存每次提交加一条新项（约 0.7 KB/提交/表），旧项不再使用，
只在 DuckDB 内存达到 `memory_limit`（默认物理内存 80%）时淘汰。moraine 块缓存则在上限处封顶。
实测设 `moraine_cache_memory=64MB`、`memory_limit=24MB`、约 225 次提交/秒时，RSS 从第 4 分钟起稳定在 0.9–1.0 GB。
查看用量：`moraine_memory_tally('__ducklake_metadata_lake')`、`duckdb_memory()`。

## 4. 测试方法

**环境**：一台机器上跑全部组件：单实例 SILO（一个 bucket 放全部对象）、Toxiproxy（每个节点的 S3 流量和转发地址各一个代理）、
三个 dbserver 进程（各由「服务管理器」线程看护，退出 1 秒后重启）。工具见 `tools/cluster-poc/`。

**负载与对账**：5 个客户端每 100 ms 提交一个 5 行事务，每行带唯一的 `(client, seq)`；3 个用多主机串、2 个固定连 StandBy，
另有 1 个探针每个事务新开连接；经 dbproxy 时再加两个。每个事务记为确认成功、确定失败（COMMIT 前出错，或 COMMIT 收到 `57P03` / `25006`）
或结果未知。结束后在主节点全表对账：确认成功的整批存在、确定失败的整批不存在、结果未知的整批存在或整批不存在、无重复行、
无不属于任何事务的行、DuckLake 快照号严格递增（开维护时只检查保留下来的快照）。任一条不满足即为写错，整个 PoC 不通过。

**度量**：写入恢复 = 注入后第一个开始并成功提交的探针事务的完成时刻 − 注入时刻；新主确认 = 新任期在节点日志里确认的时刻 − 注入时刻。

**故障**：主节点崩溃、暂停 9 秒、整机丢失 30 秒；主节点到 S3 丢响应 12 秒；主节点与其他节点断网 15 秒；S3 整体中断 30 / 120 秒；
新主在挂载中崩溃；新主到 S3 加 1.5 秒延迟（接管互相封锁）；StandBy 崩溃；StandBy 清空本地目录后重启；整机变慢。

| 轮次 | 内容 |
| --- | --- |
| unit | `mvn -pl dbmoraine,dbserver test`：租约单元测试（含 3 节点、200 个种子、每个 2000 步的随机故障模拟，断言任意时刻至多一个节点可写）、转发、闸门、错误码 |
| smoke | `scenarios crash 25` |
| A / B | 全部场景各 30 次；S3 整体中断 120 秒专项 |
| C | 随机混沌 120 分钟，维护关闭 |
| D | `THREADS=4`，确认显式 COMMIT 不再栈溢出 |
| E | 随机混沌 120 分钟，`LAKE_MAINTENANCE=true`，第 65、115 分钟查快照是否真的被回收 |
| F / G | 经 dbproxy：各场景 ×10；混沌 120 分钟 |

## 5. 结果

| 平台 | 最后一轮 | 结果 |
| --- | --- | --- |
| Mac arm64 | A、B、C、D、E、经 dbproxy | 零写错（A/B/C 三轮 356,662 个确认成功事务全部存在）；单一故障新主确认 p99 ≤ 7.7 秒；经 dbproxy 与直连一致 |
| Windows x64（8 核 32 GB） | 第五轮：unit、smoke、C、E | 零写错（C 165 万行、E 170 万行）；E 的快照过期 15/15 次成功，快照数稳定在约 17.7 万 |
| Linux AARCH64（64 核） | 第五轮：unit、smoke、C、E、G | 零写错（C 176 万、E 165 万、G 241 万行）；`lease taken: 412`、StandBy 僵尸均为 0；E 的快照过期在持续写入下成功 |

Mac 上每类 30 次（A）：

| 场景 | 换主 | 新主确认 p50 / p99 | 客户端最大间隔 |
| --- | --- | --- | --- |
| 主进程崩溃 | 30/30 | 6.0 / 6.8 秒 | 7.2 秒 |
| 主进程暂停 9 秒 | 28/28 | 5.7 / 6.1 秒 | 9.5 秒（卡在暂停的主节点上） |
| 主节点到 S3 丢响应 | 30/30 | 7.3 / 7.7 秒 | 8.2 秒 |
| 主节点与其他节点断网 | 0/30 | — | 0.3 秒 |
| S3 整体中断 30 秒 | 30/30 | 36.3 / 37.2 秒 | 37.9 秒 |
| 新主在挂载中崩溃 | 30/30 | 11.3 / 11.8 秒 | 12.6 秒 |
| 新主挂载加 1.5 秒延迟 | 30/30 | 6.1 / 6.9 秒 | 7.6 秒，未出现互相封锁 |
| StandBy 崩溃 / 清空后重启 | 0/30 | — | 0.7 / 0.5 秒 |

挂载 p50 约 0.8 秒（Mac）、2.3 秒（Linux AARCH64）。Windows 与 Linux 上超过 10 秒的换主集中在 S3 中断、连续故障和挂载上限加倍后的那一次。

### 5.1 发现并解决的问题

**SlackerDB**

| 问题 | 现象 | 解决 |
| --- | --- | --- |
| 挂载前的 S3 secret 未提交 | moraine 拿不到凭据，挂载永不返回 | 挂载期间临时改为自动提交 |
| 写入闸门拦了 Sync | 已生效的 COMMIT 被报成 `57P03`，对账出现幻影提交 | 闸门只拦会开始执行的报文 |
| dbproxy 只认主节点 | 整机丢失时新连接被转给死节点 13.5 秒 | 节点一直通告；dbproxy 遇 `57P03` 或连不上换下一台 |
| 挂载耗时随换主次数增长 | 运行 60–70 分钟后挂载超过 4 秒，进入结束进程的循环 | 新主要回放上次写 L0 以来的全部日志（默认 64 MiB 才写 L0）；`moraine_store_memory` 设为 8MB |
| 续约结果被丢弃 | 新主约 1 秒后以 `lease taken: 412` 退位 | 修正 `confirmPrimary` 与续约的并发处理 |
| 整机变慢时挂载上限固定 | 每个节点都在同一处被结束，选不出主 | 挂载上限按需加倍 |
| 租约存储失败只记 DEBUG | StandBy 活着却不竞选也不转发（约 1/45 的重启） | 记 WARN；30 秒重建 S3 客户端；5 分钟无应答结束进程 |
| 换主期间经 StandBy 的新连接报 `57P03` | 刚重启的旧主拒绝转发来的连接 | 目标回 `57P03` 时继续等主节点 |
| 大结果集遇到读得慢的客户端 | `DefaultChannelPromise@...(incomplete)` | 修正 dbserver 背压等待（与集群无关，已在 master） |
| `CALL` 返回行时 pgjdbc 报错 | "Received resultset tuples, but no field structure" | 与集群无关，已在 master 修复 |

**moraine 上游**（均已合并）

| PR | 内容 |
| --- | --- |
| #556、#557 | Windows 编译；Windows 本地 `DATA_PATH` |
| #558 | 提交发出后被取消时报 `COMMIT_OUTCOME_UNKNOWN`，不再报「失败」（原先客户端以为没写进去，实际已生效） |
| #559 | S3 endpoint 不带协议时不再 panic |
| #560、#593 | 凭据被拒（含 S3 LIST 的 401/403）时挂载快速报错，不再无限重试 |
| #581 | 提交延迟随快照数增长（issue #578） |
| #583 | 显式 COMMIT 在 DuckDB 工作线程（macOS 512 KiB 栈）上栈溢出（issue #579）；dbserver 线程数 ≥ 2 时会遇到 |
| #595、#625 | 持续写入下快照过期一直提交冲突、永远回收不了（issue #594、#609） |
| #596 | 新主挂载后先把回放的日志写成 L0 |
| #612 | 维护线程在实例销毁时 join 自己（Windows `0xC0000409`，Linux 退出码 134；issue #610） |
| #615 | 同一批合并提交里并发 UPDATE 丢更新（issue #614） |
| #628 | DuckLake 重新加载表结构后重新绑定预处理语句 |

**未解决**：快照过期开始真正删除快照后，挂载逐渐变慢（两种模式都有，第五轮 Linux E 从约 2.3 秒升到 13.7 秒）。原因是 SlateDB 对删除只写墓碑，
打开存储时预热快照子空间要先读完全部墓碑。已报 moraine issue #645，修复 PR #646（预热大段时只读 SST 的索引和过滤器）待评审；
本地每个请求加 10 ms 延迟时，过期后的打开从 5.3 秒降到 0.4 秒。

### 5.2 S3 兼容存储与 AWS S3

| 语义 | AWS S3 | SILO 实测 | 处理 |
| --- | --- | --- | --- |
| `If-None-Match: *` / `If-Match` | 支持，冲突 412 | 支持，412 | 无差异 |
| 并发条件写 | 可能返回 409 | 只返回 412，8 写者 × 100 轮每轮恰好 1 个赢家 | 409 当作「没有赢」 |
| `If-Match` 对不存在的对象 | 404 | 404 | 与 412 同样处理 |
| 用户元数据 | 支持 | 一致 | SlateDB 依赖 |
| 写后读、写后 LIST | 强一致 | 一致（单节点部署） | 分布式部署的存储需重测 |
| 延迟 | 每次请求 20–30 ms | < 1 ms | 本机测试会低估挂载与换主时间，要用 Toxiproxy 加延迟；注入 30 ms 往返后挂载 p50 约 1 秒 |
| 维护状态 | 托管 | MinIO 开源仓库已归档；SILO 是社区分支（AGPLv3） | 生产选型需评估 |

换用任何存储前先跑 `tools/cluster-poc/s3-conformance`。

## 6. 决定

| 问题 | 决定 |
| --- | --- |
| 连续故障超过 10 秒 | 闸口 3 的 10 秒只针对单一故障；租约超时保持 5 秒（降到 4 秒对存储抖动更敏感） |
| 提交延迟随快照增长 | 与集群机制无关，移出闸口 3；默认开启定期过期快照 |
| 客户端接入 | 多主机串与 dbproxy 都要验证 |
| AWS S3 | 不实测，只以 SILO 为准 |
| SlateDB 写者重试上限 | 不设（无限重试），靠 SlackerDB 的超时、租约和看门狗兜底 |
| StandBy 预热 | 不做：首次当主节点约 1.8 秒冷启动，换来的余量不值得增加的复杂度 |
| dbserver 默认线程数 | 不改（内存 GB × 0.8 ÷ 10），由用户调 |
| 本模式的去向 | 不合入 master、不发布；由 REST 模式取代（已合入 master） |

## 7. moraine 的构建与维护

- moraine 不在 SlackerDB 仓库里，在 fork [robotslacker/moraine](https://github.com/robotslacker/moraine) 维护：`main` 跟随上游；
  `poc-slackerdb`、`poc-restapi` 分支带上游未合并的修复和 SlackerDB 的回归检查（`slackerdb/check.sh`：扩展的 DuckDB 版本与
  `duckdb_jdbc` 一致、依赖的修复仍在、用同版本 JDBC 跑契约测试）。修复只进这些分支，再向上游提 PR。
- 扩展由 fork 的 GitHub Actions 手动触发构建（Linux x86-64、Linux AArch64、Windows x86-64），产物供测试机使用。
- 构建命令是 `cargo xtask build-extension`，不要直接 `make release`。Windows 上要注意：仓库禁止行尾转换（否则 `patches/ducklake/*.patch`
  变成 CRLF 后打不上）、开启长路径；Rust 用 `+crt-static` 与 DuckDB 的 `/MT` 一致；Git 的 `usr\bin` 放在 PATH 末尾（它的 `link`
  会遮蔽 MSVC 的链接器）；受限环境下 `TMP`/`TEMP` 要指到可写目录。
