# SlackerDB 集群 PoC 方案设计

2026-12-07 · 在线版本：<https://claude.ai/artifact/BeAz6R1c6b3pHYVivVkBY9>

PoC 要证明一件事：只依赖 S3 兼容存储，1 主 2 StandBy 的 SlackerDB 集群在主节点故障后 10 秒内自动恢复写服务，且任何故障注入下都不出现数据写错。前提已满足：moraine 已在 Mac 与 Windows x64 上编译验证通过，双写者 fencing 行为符合预期（见 [技术方案评估](https://claude.ai/artifact/LJ1jCNTVm7w6o3g7hNj8Ut) 与 `docs/moraine/UPSTREAM.md`、`docs/moraine/WINDOWS-BUILD.md`）。

## 当前状态（2026-12-07）

**进度**：M0–M4 在 Mac 上全部完成，代码与测试脚本在 gitee 的 `poc/cluster` 分支（`cluster/` 租约模块、`dbserver/.../cluster/`、`poc/m0`–`poc/m4`）。M5（经 dbproxy 接入）在 Mac 上完成。闸口 3 只差 Windows 上的运行。

| 里程碑 | 状态 | 结果 |
| --- | --- | --- |
| M0 预检 | 完成 | 闸口 A 通过：挂载 p50 19 ms（注入 30 ms 往返延迟后约 1 秒）；发现并修复 moraine 缺陷 2 个 |
| M1 租约组件 | 完成 | 单元测试 17 个（含 200 种子随机模拟）；SILO 上切换 4.1 秒 |
| M2 dbserver 集成 | 完成 | 两节点两次换主零写错；查清并修复「凭据错误时 ATTACH 永不返回」 |
| M3 StandBy 转发 | 完成 | 三节点两次换主零写错；本机转发多一跳的延迟测不出来 |
| M4 故障注入与对账 | Mac 完成 | 9 类场景各 30 次、S3 中断 120 秒、25 分钟随机混沌：**零写错**；单一故障换主 p99 ≤ 7.7 秒；新主在挂载中崩溃 p50 11.3 秒 |
| M5 经 dbproxy 接入 | Mac 完成 | 修复后经 dbproxy 与直连同样快（单一故障换主 p99 ≤ 7 秒），恢复后不再有失败；顺带发现并修复写入闸门把已生效的提交报成 `57P03` 的问题，复测零写错 |
| 闸口 3 | 未通过 | Mac 已满足（直连与经 dbproxy；10 秒只针对单一故障，见决定 7）；待 Windows 运行 |

**已决定（2026-12-07）**

| # | 问题 | 决定 |
| --- | --- | --- |
| 7 | 新主在挂载中崩溃（连续两次故障）切换 11–12 秒，超过 10 秒 | 闸口 3 的 10 秒只针对单一故障；连续故障单独记录（M4：p50 11.3 秒、max 11.8 秒），租约超时保持 5 秒 |
| 8 | 提交延迟随快照数增长（3 小时内 p50 23 → 228 ms，期间无表维护） | 与集群机制无关，移出闸口 3；「表维护运行中换主」的测试放到工程化阶段。根因在 moraine，issue [#578](https://github.com/morainedb/moraine/issues/578)，修复 PR [#581](https://github.com/morainedb/moraine/pull/581)；**工程化阶段默认开启定期过期快照**。见「提交延迟增长：根因与修复」 |
| 2 | 客户端接入方式 | PoC 除 JDBC 多主机串直连节点外，**还要验证经 dbproxy 接入**（M5），纳入闸口 3 |
| 5 | AWS S3 实测 | 本轮不做，短期也不考虑；PoC 与闸口 3 只以 S3 兼容存储（SILO）为准 |
| 6 | SlateDB 写者是否设重试上限（[slatedb#2320](https://github.com/slatedb/slatedb/issues/2320) 以「设计如此」关闭后） | 不设，保持现状（无限重试）。凭据错误由 moraine [#560](https://github.com/morainedb/moraine/pull/560) 在挂载时快速报错；存储不可用时靠 SlackerDB 自身的超时、租约与看门狗降级 |

**M5：经 dbproxy 接入的验证**（结果见「M5 结果」）

客户端连 dbproxy，由它转到集群节点，要求与直连相同：零写错、单一故障切换 ≤ 10 秒。读代码得到的现状（M5 第 1 步已实测确认）：

1. **dbproxy 只认组播通告的后端**（或本机托管实例）。集群模式下只有主节点的 `DBInstance` 发组播 `HELLO`，StandBy 不发，所以 dbproxy 的后端组里实际上只有当前主节点。
2. **主节点崩溃时条目要 15 秒才过期**（没有 `BYE`）。这期间新连接仍被转到已死的节点，连不上即回 `SLACKERDB-00023`，**不会换下一台重试**；新主要等它自己的 `HELLO`（每 5 秒）才会被加入。预计经 dbproxy 的切换在 15 秒左右甚至更长。
3. **主节点「假死」时** TCP 连接由内核完成，dbproxy 照样转过去，客户端卡到自己的 `socketTimeout`。
4. 取消请求：dbproxy 按后端回的 `BackendKeyData` 记路由；经 StandBy 转发时这个 pid 是主节点的，StandBy 再按 pid 转给主节点，按理可用，需实测。

计划：

1. **先测现状**：`ChaosRunner` 增加一类经 dbproxy 的客户端，跑 M4 的主节点故障场景，记录写错与切换时间，确认上面的判断。
2. **再按结果改**（改的是已在生产使用的 dbproxy，需另行确认）。候选做法：
    - (a) 集群节点都发组播通告（StandBy 也发），dbproxy 连不上或首个回复是 `57P03` 时换组内下一台重试。复用 M3 的 StandBy 转发，改动小，代价是可能多一跳。
    - (b) dbproxy 直接读 S3 上的租约，只转给主节点，没有多余的一跳；dbproxy 需要 S3 凭据与集群配置，改动较大。
3. 改完后重跑经 dbproxy 的 M4 场景与混沌测试，同样对账。

**待办**

- Windows 与 Linux：Windows 两轮已完成（[第一轮](CLUSTER-POC-WINDOWS-RESULTS.md)、[8MB 修复后的第二轮](CLUSTER-POC-WINDOWS-RETEST2.md)）；Linux AARCH64 的 8MB 修复前基线也已完成，零写错，并在 60–70 分钟后复现 attach 超时墙（见 [poc/m4/results-linux-aarch64-silo.md](../poc/m4/results-linux-aarch64-silo.md)）。Windows 第三轮（[CLUSTER-POC-WINDOWS-RETEST3.md](CLUSTER-POC-WINDOWS-RETEST3.md)）：412 已消失、挂载不再增长；C 轮因整机变慢撞上固定 4 秒上限陷入 halt 循环（已改为按需加倍，`c08bb10d`）；快照过期在持续高频写入下仍落不了地（上游 [#609](https://github.com/morainedb/moraine/issues/609)）、维护线程在降级后 join 自己导致 `0xC0000409`（上游 [#610](https://github.com/morainedb/moraine/issues/610)），都是 moraine 的问题。**Linux AARCH64 第三轮已在 `5ac32722` + moraine `7297573` 上完成（C/E/M5-G 跑满 2 小时、零写错，闸口 3 的 2 小时条件达成；`c08bb10d` 的自适应 attach 超时未包含在本轮，Linux 本轮没有触发 4 秒上限）。待办：Windows 在 `c08bb10d` 上重跑 C；Linux 如需与 Windows 完全同版本，可在 `c08bb10d` 上补跑 C。**
- 上游 moraine（2026-12-08）：
    - 已合并：PR [#556](https://github.com/morainedb/moraine/pull/556)、[#557](https://github.com/morainedb/moraine/pull/557)、[#558](https://github.com/morainedb/moraine/pull/558)、[#559](https://github.com/morainedb/moraine/pull/559)、[#560](https://github.com/morainedb/moraine/pull/560)、[#583](https://github.com/morainedb/moraine/pull/583)。
    - [#581](https://github.com/morainedb/moraine/pull/581) 待评审：上游 #580 删除了 overlay 后产生冲突，已变基解决并重新推送，可合并。
    - [#583](https://github.com/morainedb/moraine/pull/583) 已合并（2026-12-08）：上游先合并了 [#582](https://github.com/morainedb/moraine/pull/582)，只给 `block_on`、`block_on_cancellable`、`block_on_commit` 装箱；实测只有 #582 时，ATTACH 用的 `block_on_cancellable_in` 在 512 KiB 栈上仍会溢出（debug 与 release 都会）。维护者把 #582 合进 #583 并重构，覆盖全部 4 个阻塞入口。
    - #560 被上游重写：放弃挂载前的 HEAD 检查，改为挂载期间把 401/403 标为不可重试。但 object_store 0.14.2 的 S3 客户端把 LIST 被拒报成 `Generic`，而新库挂载的第一个请求就是 LIST，所以密钥错误时仍无限重试（fork 的契约测试在同步时发现）。修复在 fork 分支 `fix/s3-list-auth-refusal`（`2b8fd04`），用真实 S3 客户端的测试复现并验证；已提交上游 PR [#593](https://github.com/morainedb/moraine/pull/593)。
    - issue [#579](https://github.com/morainedb/moraine/issues/579) 已随 #583 关闭；[#578](https://github.com/morainedb/moraine/issues/578) 等 #581。
    - 2026-12-08：#581、#593、#595、#596 全部被上游合并（#595 由维护者改写为「规划一次、跨数据提交复用」）。fork 的 `main`（`7297573`）= 上游 `main`（`e05c31f`）加 fork 专用 CI workflow；SlackerDB 的回归检查 `slackerdb/` 移到 fork 的 `poc-slackerdb` 分支；`poc-slackerdb`（`6500e4a`）上 `slackerdb/check.sh` 全部通过（2026-12-09）。
- 上游 SlateDB：issue [#2320](https://github.com/slatedb/slatedb/issues/2320) 已于 2026-12-07 以「设计如此」关闭——无限重试是有意的默认行为（凭据修好后无需重启即可恢复），不想无限重试的调用方可设置 `object_store_max_retries`（[slatedb#1924](https://github.com/slatedb/slatedb/pull/1924)）。SlateDB 侧不会改，凭据错误快速失败只能靠 moraine [#560](https://github.com/morainedb/moraine/pull/560)。
- 自动维护参数 `lake.moraine.*` 已在 `poc/cluster` 实现（`015ed022`）；该节列出的验证随 Windows / Linux 测试进行（测试说明 7.4 轮次 E）。
- moraine 自 2026-12-07 起只在 fork [robotslacker/moraine](https://github.com/robotslacker/moraine) 的独立克隆中维护（`~/work/moraine`），SlackerDB 仓库不再保存其源码；vendored 期间的记录移到 `docs/moraine/`。
- fork 同步上游、或 DuckDB / extension-ci-tools 更新后，先在 moraine 克隆的 `poc-slackerdb` 分支（= fork `main` 加 `slackerdb/`）运行 `slackerdb/check.sh`（fork 专用，不提交上游，说明见该目录的 README）：检查扩展的 DuckDB 版本与 SlackerDB 的 `duckdb_jdbc` 一致、SlackerDB 依赖的修复仍在，并用 SlackerDB 同版本的 JDBC 按 SlackerDB 的用法跑契约测试；全部通过才推送 fork 的 `main`。

**运行要求（M4 得出）**：必须有服务管理器（systemd、Windows 服务等）在进程被看门狗结束后把它重新拉起；客户端用多主机 JDBC 串，`socketTimeout` 建议设短（如 3 秒）。

## 目标与范围

**验收标准**

| 指标 | 标准 | 验证方式 |
| --- | --- | --- |
| 切换时间 | 主节点被杀或挂起后，到新主可接受写入 ≤ 10 秒（每类故障至少 30 次，全部达标） | 客户端持续写入，记录最后一次成功写与恢复后第一次成功写的时间差 |
| 已确认写不丢 | 客户端收到成功的提交，切换后全部可见 | 每条写入带全局唯一序号，切换后与表内数据对账 |
| 无部分写、无双主写 | 报错或结果未知的提交，要么整体可见、要么整体不可见；旧主被封之后的提交一律失败 | 对账 + 检查 catalog 快照序列连续、无分叉 |
| 节点无状态 | 节点本地不保存任何需要恢复的状态；清空节点本地目录后重启，可重新加入集群 | 每轮测试随机清空一个节点的本地目录 |
| 平台 | Windows x64 与 Mac 跑同一套功能与故障测试；Mac 不做压力测试 | 两个平台各跑一遍完整测试 |

**不在 PoC 范围内**

- StandBy 本地读（读扩展）、多主写入、跨区域部署。
- 性能压测与调优、生产级运维界面、发布打包。
- 与现有鉴权、监控体系的完整集成；PoC 只做必要的最小接入。

## 现状：SlackerDB 中可复用的部分

SlackerDB 已有集群所需的大部分部件：一个支持 DuckLake 的 PG 协议服务（dbserver）、一个按连接转发原始 PG 字节流的代理（dbproxy），以及组播服务发现。缺的是主/备角色、选主以及写入安全规则。

| 模块 | 现状 | PoC 中的用法 |
| --- | --- | --- |
| dbserver：PG 协议 | Netty 实现（`PostgresServer`、`RawMessageDecoder`、`PostgresServerHandler`），支持简单与扩展协议、COPY、取消；无鉴权 | 主节点原样使用 |
| dbserver：DuckDB 管理 | 每进程一个内存根库，业务库用 ATTACH 挂入；连接池共享同一库；已始终开启 `allow_unsigned_extensions` | 主节点挂载 moraine catalog |
| dbserver：DuckLake 模式 | `data_dir=:ducklake:` 时按 `ducklake_meta` / `ducklake_path` 拼出 `ATTACH 'ducklake:<meta>' AS <data> (DATA_PATH ...)` | `ducklake_meta` 写 `moraine:s3://...`，即可生成 moraine 的 ATTACH |
| dbserver：会话状态 | 每个会话独占一个 DuckDB 连接，绑定事务状态、预处理语句与 portal、游标、临时表、SET、COPY | 决定了只能按连接转发，不能按语句转发 |
| dbproxy | 只解析 StartupMessage（按 `database` 路由），之后双向转发原始字节；`CancelRouter` 按 BackendKeyData 路由取消请求；同名实例之间轮询，不区分主备 | 复用其转发代码实现 StandBy 转发 |
| 服务发现 | 组播 HELLO（每 5 秒），15 秒未收到即过期；仅用于 dbproxy 发现后端 | 不用于选主（15 秒过长，且不跨网段）；可保留给 dbproxy |
| SYS 系统库 | 始终以读写方式挂载，保存 SQL 历史等，默认在本地 `data_dir` | 集群节点改为内存或可丢弃的本地目录，不参与恢复 |

**PoC 需要补的能力**

- 在 ATTACH 之前加载 moraine 扩展并创建 S3 secret。现有的 `startup_script` 在 ATTACH 之后执行，需要一个「ATTACH 前」的钩子。
- 节点角色（主 / StandBy）、选主与续约、角色切换时挂载或断开 catalog。
- StandBy 的连接转发：目标地址从租约对象中读取，而不是来自组播。
- `FENCED` 与 `COMMIT_OUTCOME_UNKNOWN` 的识别和上报（JDBC 中均表现为 `IOException`，前者消息含 `writer fenced`，后者含 `commit_outcome=unknown`）。

代码位置：`dbserver/.../server/DBInstance.java`（`start`、`attachDatabase`、`buildDucklakeAttachSql`），`dbproxy/.../server/PostgresProxyServerHandler.java`、`CancelRouter.java`，`common/.../discovery/`。

## 总体架构

```mermaid
flowchart TB
    client["客户端（PG 协议 / JDBC）<br/>多主机连接串，连到任一节点均可"]
    subgraph nodes[" "]
        direction LR
        b["节点 B · StandBy<br/>按连接转发到主节点<br/>不挂载 catalog"]
        a["节点 A · 主节点<br/>SlackerDB + DuckDB<br/>读写挂载 moraine"]
        c["节点 C · StandBy<br/>按连接转发到主节点<br/>不挂载 catalog"]
    end
    subgraph s3["S3 / SILO（同一个 bucket）"]
        lease["租约对象<br/>主节点 ID、任期、PG 地址<br/>条件写更新（If-Match）"]
        catalog["moraine catalog<br/>SlateDB 存储<br/>写者 epoch fencing"]
        data["Parquet 数据文件<br/>位于 DATA_PATH 下<br/>只由主节点写入"]
    end
    client --> b & a & c
    b -- 转发 --> a
    c -- 转发 --> a
    a -- 读写 catalog --> catalog
    a -- 写 Parquet --> data
    a -. 续约 .-> lease
    b -. 读取 .-> lease
    c -. 读取 .-> lease
```

节点本地没有需要恢复的状态：所有共享状态都在同一个 bucket 中的三类对象里。三个节点运行同一个程序，角色由租约决定。客户端连到 StandBy 时，整条连接被转发到主节点；只有主节点加载 moraine 并以读写方式挂载 catalog。SYS 系统库放在内存或可丢弃的本地目录，不参与故障恢复。

| S3 对象 | 写入者 | 读取者 | 说明 |
| --- | --- | --- | --- |
| 租约对象（如 `cluster/<集群名>/lease.json`） | 主节点续约；竞选者用条件写抢占 | 所有节点 | 很小的 JSON，见下一节 |
| moraine catalog（SlateDB 目录） | 只有主节点 | 只有主节点 | 正确性由写者 epoch 保证 |
| Parquet 数据文件（DATA_PATH） | 只有主节点 | 只有主节点 | moraine 提交时登记 |

## 模块与元数据方式

dbserver 支持多种 DuckLake 元数据方式，其中只有 moraine 需要程序来保证写入的唯一性与换主。按元数据方式分两种运行方式（dbserver 的 `MetadataMode`）：

| 元数据方式 | 条件 | 节点怎么运行 |
| --- | --- | --- |
| moraine 集群 | `data_dir=:ducklake:`、`ducklake_meta=moraine:s3://...`、配置了 `cluster.name` | 本文描述的方式：租约选主，只有主节点挂载 catalog 并写入，StandBy 把连接转发到主节点，换主由程序完成 |
| 其他（PostgreSQL、quack、本地 DuckDB 文件等），以及不配 `cluster.name` 的单节点 moraine | 其余一切情况 | 每个节点直接启动实例、直接挂载、都可读写；不选主、不转发、不做任何切换。元数据的切换与可靠性由元数据服务自己保证（如 PostgreSQL 的主备），程序不处理。配置了 `cluster.*` 时启动记一条警告后忽略 |

代码按这个边界划分模块：

| 模块 | 内容 |
| --- | --- |
| `dbmoraine`（`org.slackerdb.dbmoraine`） | moraine 特有的全部代码：`lease`（S3 条件写租约，原 `cluster` 模块）、`cluster`（`ClusterConfig`、`ClusterNode`、`StandbyListener`、`ClusterSignals`）、`MoraineLakeOptions`（`lake.moraine.*`）、`MoraineErrors`（`commit outcome unknown` → 40003、`writer fenced` → 25006 并通知降级）。不依赖 dbserver |
| `dbserver` | 依赖 `dbmoraine`。`MetadataMode` 按上表分流；`MoraineCluster` 把 `ClusterNode` 接到 `DBInstance`（节点通过 `PrimaryInstance` 接口启动、降级实例）；`DBInstance` 里只留与元数据方式无关的挂钩（写入闸门、挂载前语句、降级时跳过检查点），其他元数据方式下这些挂钩都是默认值，不起作用 |

发布包不变：dbserver 的 standalone jar 包含 `dbmoraine`。

## 选主与租约

选主只用 S3 的条件写（PUT 带 `If-Match` / `If-None-Match`），不引入 ZooKeeper、etcd 等外部组件，也不依赖节点之间的网络或时钟同步。

```mermaid
stateDiagram-v2
    [*] --> StandBy: 节点启动
    StandBy --> 竞选: 租约 5 秒未变
    竞选 --> StandBy: 条件写失败
    竞选 --> 挂载中: 条件写成功（term+1）
    挂载中 --> StandBy: 挂载超时或租约已变
    挂载中 --> 主节点: 复读租约确认
    主节点 --> 降级: FENCED、续约失败、提交超时
    降级 --> StandBy: 降级完成，不自动重挂
    StandBy: StandBy（转发；每秒读租约）
    竞选: 竞选（条件写 term+1）
    挂载中: 挂载中（边挂载边续约）
    主节点: 主节点（接受写入；每秒续约）
    降级: 降级（断开 catalog，关闭连接）
```

主节点只有一条入口：赢得新任期、挂载完成、复读租约确认仍是自己。任何异常都回到 StandBy，且降级后不自动重挂，只能经过下一轮竞选重新成为主节点。

**租约对象**：一个很小的 JSON。每次写入都带上读到的 ETag 做 `If-Match`；首次创建用 `If-None-Match: *`。

```json
{
  "cluster": "poc",
  "term": 42,
  "holder": "node-a",
  "address": "10.0.0.11:5432",
  "renew_count": 1873,
  "ttl_ms": 5000,
  "write_id": "6f1c…",
  "released": false
}
```

`write_id` 是每次写入的唯一 ID：条件写结果未知（超时、响应丢失）时，重读对象比对它就能判断那次写入是否生效。`released` 为 true 表示持有者已主动交出（计划内切换或停机），其他节点无需等待超时即可竞选。

**时序参数**（PoC 初始值，实测后调整）

| 参数 | 初始值 | 含义 |
| --- | --- | --- |
| 租约超时 | 5 秒 | StandBy 观察到租约的 ETag 连续这么久没变，就开始竞选 |
| 续约间隔 | 1 秒 | 主节点每秒以条件写更新一次（`renew_count` 加一） |
| 读取间隔 | 1 秒 | StandBy 每秒读一次租约，缓存「任期 + 地址」供转发使用 |
| 主节点自我降级 | 3 秒 | 自上次续约成功起超过 3 秒仍未成功，停止开启新事务并降级 |
| 挂载超时 | 3 秒 | 新主挂载 moraine 的上限，超时即放弃 |
| 单次 S3 请求超时 | 1 秒 | 租约读写的 HTTP 超时 |

**为什么不需要时钟同步**：租约对象里不存时间戳。StandBy 只用本机单调时钟计算「同一个 ETag 已经见了多久」，主节点也只用本机单调时钟计算「距上次续约成功多久」。只要主节点自我降级的 3 秒明显短于 StandBy 判定超时的 5 秒，正常情况下旧主会先于新主挂载而停止写入；进程挂起等异常情况下，仍由 fencing 兜底。

**切换时间估算**：最后一次续约到崩溃最多 1 秒，加上 StandBy 判定超时 5 秒、读取间隔带来的最多 1 秒延迟，再加上条件写和挂载。挂载耗时尚未在 S3 上实测，若在 1 秒内，总计约 6–8 秒，留给 10 秒目标的余量不多。挂载耗时是 PoC 第一个要实测的数据。

## 写入安全

正确性由 moraine/SlateDB 的写者 fencing 保证，选主只负责可用性。即使两个节点同时认为自己是主，也只有最后挂载的那个能提交。

**可以依赖的 moraine 行为**（来自 moraine RFC 0003、0006、0008，并已在 Mac 与 Windows 上实测）

- 每次读写挂载都会用 manifest 的比较交换（CAS）把写者 epoch 加一。epoch 较低的旧写者在下一次写 WAL 或 SST 时报 `FENCED`，且不会写入任何字节。
- 被封的句柄不再写任何东西，必须重新挂载才能写。
- 提交已发出但没收到确认时报 `COMMIT_OUTCOME_UNKNOWN`：这次提交可能已生效，也可能没有，但不会只生效一半。moraine 不会重放这类提交，也没有持久化的客户端操作 ID。
- 对象存储写失败时 SlateDB 会无限重试，挂载或提交可能一直不返回。Windows 上已观察到「目录不可写时 ATTACH 挂起」。

**SlackerDB 必须遵守的规则**

1. **先拿租约，再挂载**：只有刚以比较交换赢得新任期（term）租约的节点，才能以读写方式挂载 moraine。挂载完成后再读一次租约，确认任期仍属于自己，才开始接受写入。
2. **被封即降级，绝不自动重挂**：任何一次 `FENCED` 都要立即停止接收新请求、断开 catalog、转为 StandBy。自动重挂会反过来封住新主，形成两个节点互相封锁。
3. **续约失败即自我降级**：主节点按本机单调时钟计时。若在租约超时减安全余量的时间内没有续约成功，或续约时发现租约已被他人拿走，就立即停止开启新事务。这条只为减少无用的提交尝试，正确性仍由规则 2 保证。
4. **结果未知如实上报**：遇到 `COMMIT_OUTCOME_UNKNOWN`，向客户端返回一个可识别的错误（专用的 SQLSTATE 与消息），服务端不重试，由客户端对账。
5. **转发不重发**：StandBy 转发的请求一旦发出，若与主节点的连接中断，只向客户端报错，不在新主上重发。中断发生在 COMMIT 期间时，按结果未知处理。
6. **所有等待都有上限**：挂载、提交、租约读写都由 SlackerDB 设超时。挂载超时就放弃本次接管；提交超时就按结果未知处理，并让该节点降级。

接管顺序中最危险的情况：节点 X 赢得任期 N+1 后挂载很慢，其间节点 Y 又赢得任期 N+2 并完成挂载，随后 X 的挂载才完成，反而封住了 Y。此时 Y 按规则 2 降级，X 按规则 1 发现任期已不属于自己，也放弃写入，等下一轮租约超时后再选主。结果是可用性波动，但不会写错。为减少这种波动，节点赢得任期后在挂载期间也持续续约，并把挂载超时设得小于租约超时。PoC 要用故障注入专门验证这个场景。

## StandBy 转发

StandBy 按连接转发：读到客户端的 StartupMessage 后，把整条连接的原始字节流接到当前主节点。StandBy 自己不执行任何 SQL，也不挂载 catalog。会话状态（事务、预处理语句、临时表、COPY 等）全部留在主节点上，和直连主节点完全一致。

- **实现**：原计划复用 dbproxy 的转发代码并抽到 `common` 模块。M3 实际在 dbserver 的 StandBy 监听里另写了一个约 350 行的转发器（阻塞读写、每条连接两个虚拟线程），没有改动 dbproxy，理由见「M3 结果」。
- **目标地址**：取自租约对象中的主节点 PG 地址。每个节点本来就在轮询租约，直接使用本地缓存的「任期 + 地址」即可。
- **选主期间的新连接**：暂时没有可用主节点时，StandBy 先挂起这条连接的建立，最多等 10 秒；超时则返回 `57P03`（cannot_connect_now）。这样客户端只是连接变慢，而不是立刻报错。
- **主节点变化时的已有连接**：StandBy 发现任期变了，就关闭所有连向旧主的转发连接，客户端重连后会被接到新主。进行中的事务在客户端看来就是连接断开：如果断开发生在 COMMIT 期间，结果未知（写入安全规则 5）。
- **防止转发环路**：只转发给「租约持有者且不是自己」的节点。如果租约持有者是自己但尚未挂载完成，就按「选主期间」处理。转发时在 StartupMessage 里加上 `slackerdb_forwarded_by` 参数；StandBy 收到带这个参数的连接，说明对方把自己当成了主节点，直接回 `57P03`，不再转发。
- **客户端接入**：推荐 JDBC 多主机串（`jdbc:postgresql://n1:p,n2:p,n3:p/db`），任一节点可用就能连上。经 dbproxy 接入也可以：它轮询到任一节点，再由该节点转发，但会多一跳；后续可以让 dbproxy 直接读租约，换去这一跳。
- **代价**：连到 StandBy 的客户端多一个网络跳；PoC 中记录这一跳带来的延迟，但不优化。

## 故障场景与预期行为

每个场景都要在 PoC 中用故障注入复现。「正确性依据」一列说明为什么不会写错；「预计中断」按上一节的时序参数估算，是待 PoC 实测的估计值。

| 场景 | 预期行为 | 正确性依据 | 预计中断 |
| --- | --- | --- | --- |
| 主进程崩溃（kill -9） | 租约停止更新；超时后某个 StandBy 赢得新任期并挂载；其余 StandBy 改向新主 | 旧主已无进程；未确认的提交按结果未知对账 | 约 6–8 秒 |
| 主进程挂起后恢复（长 GC、SIGSTOP） | 挂起期间同上完成切换；旧主恢复后，续约失败或提交报 `FENCED`，立即降级 | moraine 封住低 epoch 写者（写入安全规则 2） | 同上 |
| 主节点访问不到 S3，但客户端仍能访问它 | 主节点续约失败，到时自我降级；StandBy 接管 | 旧主的提交无法落盘，或报结果未知；网络恢复后被封 | 约 6–8 秒 |
| 主与 StandBy 之间断网，但都能访问 S3 | 不切换（租约仍在更新）；经 StandBy 的连接失败，客户端用多主机串直连主节点 | 无写入危险 | 只影响经 StandBy 的连接 |
| S3 整体不可用 | 所有节点都无法续约或抢租约；主节点自我降级，集群拒绝写入；S3 恢复后重新选主 | 无法落盘即无法写错；等待均有超时（写入安全规则 6） | 等于 S3 不可用时长 + 一轮选主 |
| 提交进行中主节点崩溃 | 客户端连接断开，该次提交结果未知 | moraine 的提交要么整体生效、要么整体不生效 | 同主进程崩溃 |
| 新主在挂载过程中崩溃 | 它的租约不再更新，再过一轮超时后由剩余节点接管 | 未完成的挂载不影响已有数据 | 约两轮选主，可能超过 10 秒 |
| 两个 StandBy 同时竞选 | 只有一个的比较交换成功，另一个继续做 StandBy | 租约对象的条件写；即使有误，也由 fencing 兜底 | 无额外中断 |
| 接管互相封锁（见「写入安全」最后一段） | 两个节点都放弃写入，下一轮重新选主 | 写入安全规则 1、2 | 约两轮选主 |
| StandBy 崩溃 | 不切换；连在它上的客户端重连到其他节点 | 无写入危险 | 只影响该节点上的连接 |
| 旧主或新节点重启（包括清空本地目录） | 以 StandBy 身份启动，读取租约后转发到现任主节点 | 启动时不自动以读写方式挂载 | 无 |

## PoC 环境与测试计划

**环境**：一台机器上跑全部组件，Mac 与 Windows x64 各一套，脚本相同。

| 组件 | 做法 |
| --- | --- |
| 对象存储 | 单实例 SILO（MinIO 的维护分支，Mac 与 Windows 都有原生二进制；MinIO 已不可用），一个 bucket 同时存放租约、catalog 和数据 |
| 集群节点 | 3 个 SlackerDB JVM 进程，端口不同，各自的本地目录不共享 |
| 网络故障 | Toxiproxy：每个节点到存储、每个节点间的转发连接各走一个代理，可单独断开、加延迟或黑洞 |
| 进程故障 | 崩溃：Mac 用 `kill -9`，Windows 用 `taskkill /F`。挂起：Mac 用 SIGSTOP/SIGCONT，Windows 用 Sysinternals PsSuspend |
| 负载与对账 | 独立的 Java 测试驱动：多个客户端用多主机 JDBC 串持续写入，记录每条写入的结果 |

**对账方法**

- 每个事务写入一批行，每行带全局唯一的 `(client_id, seq)`。驱动为每个事务记录三种结果之一：确认成功、确认失败（COMMIT 之前就报错）、结果未知（COMMIT 期间连接断开或收到结果未知错误）。
- 每轮故障结束后在新主上全表对账：确认成功的事务必须全部存在；确认失败的必须全部不存在；结果未知的必须整批存在或整批不存在；不能有重复行。
- 检查 DuckLake 快照序列连续、严格递增；用旧主恢复后的提交尝试验证其全部失败。
- 任一条不满足即为「写错」，整个 PoC 不通过。

**测试用例**

1. 「故障场景」表中的每一类，各注入 30 次，记录每次的切换时间与对账结果。
2. 随机混沌测试：持续写入的同时，随机选择故障类型与节点，每 30–60 秒注入一次。Windows 上至少连续跑 2 小时，Mac 上跑一轮功能验证。
3. 专项：「接管互相封锁」——用 Toxiproxy 给新主的挂载加延迟，让它的挂载拖到另一个节点已赢得下一任期之后。
4. 专项：S3 整体不可用 30 秒、120 秒后恢复，确认所有等待都按时退出、恢复后能重新选主。

**度量指标**

| 指标 | 用途 |
| --- | --- |
| 切换时间的分布（最大值、P99） | 判断是否 ≤ 10 秒 |
| moraine 在 S3 兼容存储上的挂载耗时 | 决定租约超时与挂载超时的取值 |
| 提交延迟 P50 / P99 | 与上游 S3 Standard 约 30 毫秒的数据对比 |
| 经 StandBy 转发的额外延迟 | 评估多一跳的代价 |
| 结果未知的事务数 | 评估客户端对账的负担 |
| 租约请求量 | 估算生产环境 S3 请求费用（约每节点每秒 1 次） |

## 实施步骤与里程碑

```mermaid
flowchart TB
    m0["M0 预检<br/>SILO 上实测 moraine 挂载耗时、S3 中断行为、Java SDK 条件写"]
    ga{{"闸口 A：挂载 ≤ 2 秒；S3 中断时能按超时退出"}}
    m1["M1 租约组件<br/>独立 Java 模块：竞选、续约、自我降级，用 Toxiproxy 测试"]
    m2["M2 dbserver 集成<br/>ATTACH 前钩子、角色切换、FENCED 与结果未知的识别"]
    m3["M3 StandBy 转发<br/>复用 dbproxy 转发代码，目标地址取自租约"]
    m4["M4 故障注入与对账<br/>每类场景 30 次，Windows 混沌测试 2 小时"]
    m5["M5 经 dbproxy 接入<br/>节点都发通告，dbproxy 连不上或遇 57P03 换下一台"]
    g3{{"闸口 3：单一故障切换 ≤ 10 秒、零写错（直连与经 dbproxy），Mac 与 Windows 均通过"}}
    m0 --> ga --> m1 --> m2 --> m3 --> m4 --> m5 --> g3
```

M0 不写任何 SlackerDB 代码，只用 DuckDB CLI、JDBC 小程序和本地 S3 存储回答三个问题：挂载要多久、S3 中断时挂载和提交会不会无限等待、Java 的 S3 SDK 能否在 S3 兼容存储上做 `If-Match` 条件写。闸口 A 不通过（例如挂载远超 2 秒，或 S3 中断时只能杀进程才能退出），就先处理这些问题——调整时序、给 moraine 提上游补丁，或重新评估——再进入 M1。

M1 到 M4 是 SlackerDB 中的 PoC 代码。建议放在 gitee 仓库的独立分支（如 `poc/cluster`），新增一个租约模块，对 dbserver 的改动放在配置开关后面，不合入 master，直到闸口 3 通过。

## S3 兼容存储与 AWS S3 的差异

方案的正确性依赖几条 S3 语义：条件写（租约，以及 SlateDB 的 manifest 与 WAL）、用户元数据（SlateDB 用来识别「写成功但响应丢失」）、强一致的读与 LIST。本地存储和 AWS S3 在这些语义上并不完全一致，所以**任何存储在被支持之前，都必须通过 `poc/m0/s3-conformance` 一致性探针**。探针对两者都能运行，以下「SILO 实测」来自 Mac 上的运行，AWS S3 一列来自 AWS 文档与 object_store 源码中的注释，尚未实测。

| 语义 | AWS S3 | SILO 实测 | 方案中的处理 |
| --- | --- | --- | --- |
| `If-None-Match: *` 条件创建 | 支持，冲突时返回 412 | 支持，412，内容不变（C1、C2） | 无差异 |
| `If-Match` 条件更新 | 支持，ETag 不符返回 412 | 支持，412（C3、C4） | 无差异 |
| 并发条件写 | 可能对同一键的并发条件写返回 **409 ConditionalRequestConflict**；object_store 对 `If-Match` 自动重试 409 | 只返回 412；8 写者 × 100 轮，每轮恰好 1 个赢家（C12、C13） | 租约代码把 409 当作「没有赢」，重读租约后再判断；不能把 409 当作错误重试成功 |
| `If-Match` 对不存在的对象 | 返回 404（不是 412） | 404（C5） | 租约代码把 404 与 412 同样当作「条件不满足」 |
| 用户元数据 | 支持 | 读回一致（C6） | SlateDB 依赖它，无差异 |
| 写后读、写后 LIST | 强一致 | 跨客户端 100 次均一致（C9、C10）；单节点部署 | 分布式部署的 SILO 需重测 |
| 延迟 | 同区域每次请求约 20–30 ms | 本机 < 1 ms（C14：p50 0.7 ms） | 只在本地测会严重低估挂载与切换时间；必须用 Toxiproxy 注入延迟，最终在 AWS 上实测 |
| 限流 | 每前缀约 3,500 PUT/s，超出返回 503 SlowDown | 无 | 租约每节点每秒 1 次，影响很小；SlateDB 自带重试 |
| SDK 默认校验头 | 支持新版 SDK 默认的 CRC 校验头 | 未单独测试 | 探针与租约客户端都设为「仅在必需时计算」，避免部分兼容存储拒绝请求 |
| 地址与协议 | 虚拟主机风格、HTTPS | 路径风格、HTTP | moraine 要求 endpoint 带 `http://` / `https://`，见下节 |
| 维护状态 | 托管服务 | MinIO 开源仓库已归档、二进制下载 410；SILO 是社区维护的 MinIO 分支（AGPLv3），本次用的版本当天发布 | 生产选型时需评估 SILO 的维护持续性与 AGPL 对分发方式的影响 |

## M0 结果（Mac · SILO）

原始输出在 `poc/cluster` 分支的 `poc/m0/results-mac-silo-*.md`。Windows 上的复测待进行。

| 项目 | 结果 | 对方案的影响 |
| --- | --- | --- |
| 挂载已有 catalog（每次新实例，同时封住上一写者） | 直连 p50 19 ms；注入往返约 30 ms 延迟后 p50 981 ms、最大 1.1 秒 | 闸口 A「≤ 2 秒」通过，但切换估算变为约 7–9 秒，余量很小；M1 考虑把租约超时从 5 秒降到 4 秒 |
| 单行提交 | 直连 p50 12 ms；30 ms 往返下 p50 39 ms | 与上游在 S3 Standard 上约 30 ms 的数据相符 |
| fencing | 旧写者提交立即失败（`writer fenced`），数据为 1,2,3 | 与本地文件系统上的结果一致 |
| 旧主提交途中断网、新主接管、旧主恢复 | 新主 17 ms 挂载并写入；旧主恢复后那次提交报 `writer fenced`，数据中没有旧主的写入 | 写入安全的核心假设在 S3 上成立 |
| S3 中断时提交（连接被拒或黑洞） | **一直不返回**；`Statement.cancel()` 约 100 ms 后返回 `Failed to commit: Interrupted!`；**但恢复后这次写入实际生效了** | 见下方问题 1 |
| S3 中断时挂载 | **一直不返回，cancel 无效**；恢复后约 25 秒才完成挂载 | 见下方问题 2 |
| endpoint 不带协议（`127.0.0.1:9000`） | moraine 内部 panic，整个 DuckDB 实例失效 | 见下方问题 3 |

**问题 1：被取消的提交报「失败」，实际却生效了。**（已修复：[morainedb/moraine#558](https://github.com/morainedb/moraine/pull/558)，本地已合入，Mac 端到端与 Windows 单测复验通过。） moraine 的设计是：提交一旦发出后被取消，应报 `COMMIT_OUTCOME_UNKNOWN`（`runtime.rs` 中的 `block_on_commit` 就是为此存在）。但主提交路径 `commit_request.rs` 用的是 `block_on_cancellable`，因此报的是普通的 `Interrupted!`。这是 moraine 的缺陷，直接违反「任何时候都不能写错」：客户端会以为没写进去。处理：(a) 修复 moraine 并提交上游 PR；(b) 在修复之前，SlackerDB 把 COMMIT 期间收到的 `Interrupted!` 一律当作结果未知。

**问题 2：S3 中断时挂载无法取消。** 卡住的挂载在 S3 恢复后仍会完成，并封住当时的合法主节点。因此写入安全规则 6 补充一条：挂载超时后，节点必须**结束整个进程**（由服务管理器重启），而不是放弃一个 DuckDB 实例了事。

**问题 3：endpoint 写法。**（已修复：[morainedb/moraine#559](https://github.com/morainedb/moraine/pull/559)，本地已合入，Mac 与 Windows 端到端复验通过。） DuckDB 的 S3 secret 惯用不带协议的 endpoint，moraine 直接交给 object_store 解析导致 panic。处理：SlackerDB 生成 secret 时始终带协议；同时修复 moraine（不带协议时按 `USE_SSL` 补上），提交上游。

**闸口 A 结论**：挂载耗时达标；「S3 中断时能按超时退出」在 moraine 层面不满足，但可由 SlackerDB 用「提交可取消 + 按结果未知处理」和「挂载超时即退出进程」覆盖。问题 1 修复前不进入 M2。

## M1 结果：租约组件（Mac · SILO）

代码在 `poc/cluster` 分支的 `cluster` 模块（`org.slackerdb.cluster.lease`），尚未接入 dbserver。（后来并入 `dbmoraine` 模块，包名改为 `org.slackerdb.dbmoraine.lease`，见「模块与元数据方式」；下面的命令相应改为 `-pl dbmoraine`。）

**组成**

| 类 | 作用 |
| --- | --- |
| `LeaseManager` | 竞选、续约、自我降级；状态 STANDBY → ATTACHING → PRIMARY → DEMOTING |
| `S3LeaseStore` | S3 条件写：412、409、If-Match 时的 404 归为「确定未写入」，其余错误归为「结果未知」；SDK 重试关闭，校验和仅在必需时计算 |
| `LeaseConfig` | 时序参数，构造时检查「自我降级 < 租约超时」「续约间隔 < 自我降级」 |
| `LeaseListener` | 通知调用方挂载（`onAcquired`）或断开（`onLost`） |

**与调用方（M2 的 dbserver）的约定**

- 赢得任期只进入 ATTACHING，此时不得接受写入；挂载完成后调用 `confirmPrimary(term)`，复读确认租约仍属于自己且未超过降级时限，才成为 PRIMARY。
- 每个事务开始前调用 `isPrimaryValid()`：只用本机单调时钟判断，不加锁、不做 I/O。超过自上次续约成功的写入**发起**时刻 3 秒即返回 false，不必等下一次续约失败。
- 提交报 `writer fenced` 时调用 `reportFenced(term)`；计划内切换调用 `stepDown`。两者以及续约冲突、续约超时都会进入 DEMOTING。DEMOTING 期间不参与竞选，直到调用方断开 catalog 并调用 `demotionComplete(release)`；`release=true` 时写入「已交出」。
- 写入结果未知时不盲目重试：重读对象比对 `write_id`。重读也失败时按「未写入」处理，下一轮用原 ETag 重试；若那次写入其实已生效，下一轮会冲突并降级——只损失一次切换，不会写错。
- 租约对象的 `cluster` 与本节点配置不符时拒绝竞选，防止误用其他集群的对象。

**测试结果**

| 测试 | 结果 |
| --- | --- |
| 单元测试（内存存储 + 可控时钟） | 17 个通过：首次创建、跟随、超时接管、自我降级、响应丢失但已生效、请求丢失、结果未知且无法确认、挂载期间被抢、确认超时、被 fence 后不重选、主动交出、两节点同时竞选只有一个胜出、他集群对象、参数校验、JSON 往返 |
| 随机故障模拟 | 3 节点、200 个种子、每个 2000 步：随机存储中断、请求或响应丢失、进程停顿、挂载耗时、fence。断言任意时刻至多一个节点 `isPrimaryValid()`、任期单调递增、一个任期只有一个持有者。**全部通过**。把自我降级时限去掉后，第 0 个种子第 195 步即报「2 个节点可写」，说明模拟能抓到这类错误 |
| `S3LeaseStoreIT`（SILO） | 条件写语义（If-None-Match 已存在、If-Match 旧 ETag 均为冲突）通过；两个节点真实计时切换：主节点停止续约到新主 `isPrimaryValid()` 三次分别为 **4108 / 4106 / 4117 ms**（挂载按瞬时完成计） |

**切换时间**：约 4.1 秒由租约超时决定——StandBy 从首次读到最后一个版本起计 5 秒，而该版本最多在崩溃前约 1 秒写入。加上 M0 实测的挂载（30 ms 往返下约 1 秒）和确认复读，预计约 5–6 秒，比 M0 时估算的 7–9 秒宽松，**暂不把租约超时降到 4 秒**，留到 M3 在注入延迟下实测后再定。

**未做**：Windows 上运行 `S3LeaseStoreIT`；在 Toxiproxy 延迟或中断下运行 `S3LeaseStoreIT`（M1 原计划内容，单元测试已覆盖相同的故障类型，真实网络留到 M3 的整体测试）；AWS S3。

运行方式：

```bash
# 单元测试
mvn -pl cluster test
# 集成测试（需要 S3 兼容存储；不设置 LEASE_S3_BUCKET 时跳过）
LEASE_S3_ENDPOINT=http://127.0.0.1:9000 LEASE_S3_BUCKET=<bucket> \
AWS_ACCESS_KEY_ID=<key> AWS_SECRET_ACCESS_KEY=<secret> \
mvn -pl cluster test -Dtest=S3LeaseStoreIT
```

## M2 结果：dbserver 集成（Mac · SILO）

集群模式已接入 dbserver：两个真实节点在 SILO 上完成两次换主，确认成功的 431 行全部存在，确定失败的行一行都没出现。崩溃换主客户端写入中断 5.2 秒，主节点暂停换主时新主 5.9 秒后可写。代码在 `poc/cluster` 分支：`dbserver/.../cluster/`（`ClusterNode`、`ClusterConfig`、`StandbyListener`、`ClusterSignals`），测试脚本与原始结果在 `poc/m2/`。

**实现方式**

- **开关与配置**：配置了 `cluster.name` 才进入集群模式；其余参数为 `cluster.address`、`cluster.lease`（`s3://bucket/key`）、`cluster.s3_endpoint`、`cluster.moraine_extension` 等，复用 SlackerDB 已有的「带点参数」机制，`ServerConfiguration` 不改。S3 凭据只取环境变量。`ducklake_meta` 必须是 `moraine:s3://...`，否则拒绝启动——其他 catalog 没有写者 fencing。
- **只有主节点有 DuckDB 实例**：StandBy、挂载中、降级中的节点不创建 `DBInstance`，PG 端口由一个轻量监听器应答 `FATAL 57P03`，消息里带上当前主节点地址（M3 已换成转发）。
- **成为主节点**：赢得任期 → 关闭 StandBy 监听 → 新建并启动 `DBInstance`（挂载前加载 moraine/httpfs、创建 S3 secret）→ `confirmPrimary` 复读确认。整个过程受挂载上限约束，超时直接 `Runtime.halt`，由服务管理器重启。上限默认 4 秒（`cluster.attach_timeout_ms`）；上一任没能完成挂载（超时被结束、挂载中崩溃）时加倍，封顶 60 秒（`cluster.attach_timeout_max_ms`），有一任完成后复位。计数存在租约对象里（`confirmed`、`attach_limit_ms`）。固定上限在机器整体变慢时会让每个节点都在同一处被结束、永远选不出主（Windows 第三轮 C 轮），见 [CLUSTER-POC-WINDOWS-RETEST3.md](CLUSTER-POC-WINDOWS-RETEST3.md) 7.1 节。
- **写入闸门**：PG 端口上每条前端报文处理前检查 `isPrimaryValid()`，失效即 `FATAL 57P03` 断开。
- **降级**：失去任期（续约超时、续约冲突、fence、确认失败）→ 以跳过检查点的方式停止整个 `DBInstance` → 回到 StandBy。受 `cluster.demote_timeout_ms`（默认 5 秒）约束，超时同样结束进程。计划内停机先关闭实例，再写入「已交出」，其他节点无需等租约超时。
- **错误码**：`commit outcome unknown` → `40003`（待确认问题 3 按建议采用）；`writer fenced` → `25006`（与 PG 备库拒绝写入一致），并立即通知租约降级；闸门与 StandBy 拒绝 → `57P03`。

**端到端测试**（`poc/m2/run-e2e.sh`，客户端每 100 ms 经多主机串自动提交一行）

| 事件 | 结果 |
| --- | --- |
| 直连 StandBy | `FATAL 57P03 … the primary is 127.0.0.1:15432` |
| `kill -9` 主节点 a | b 接管，写入中断 **5.2 秒**（实例启动 + 两个 catalog 挂载 669 ms）；进行中的一行报 `08006`，归为结果未知，对账时不存在 |
| 重启 a | 约 1 秒后以 StandBy 加入 |
| `SIGSTOP` 主节点 b 9 秒 | a 在暂停后 **5.9 秒**可写（挂载 689 ms）；客户端卡在暂停节点的连接上，到 b 恢复断连才重连，感知 9.1 秒 |
| `SIGCONT` b | b 判定续约超时，未处理任何请求即关闭实例、回到 StandBy |
| 对账 | ok 431、fail 47、unknown 1；**确认成功的行全部存在，确定失败的行没有出现** |

单元测试：`ClusterUnitTest` 8 个（配置校验、secret 拼装与转义、错误码映射与 fence 通知、57P03 报文格式），dbserver 原有测试套件无回归。

**发现的问题**

1. **S3 凭据无效或缺失时，moraine 的 ATTACH 永不返回。** 第一次集成时 ATTACH 卡满 4 秒，被看门狗结束进程。根因分两层（线程栈与对照实验见下）：
    - **触发**：dbserver 的后台连接是 `autoCommit=false`，`CREATE SECRET` 尚未提交。DuckLake 在自己的内部连接上挂载元数据 catalog，看不到这个 secret；moraine 拿不到凭据，退回 AWS 默认凭据链。在同一事务里先 `COMMIT` 再 `ATTACH`，22–42 ms 即完成。
    - **缺陷**：凭据错误被当作临时错误无限重试。object_store 把 403、401 映射为 `PermissionDenied`、`Unauthenticated`，而 SlateDB 0.18.1 的 `should_retry` 只把 AlreadyExists、Precondition、NotModified、NotFound、NotImplemented、NotSupported 视为不可重试；moraine 打开写者时不限重试次数。实测：没有 secret 时超过 400 秒不返回；secret 密码错误（SILO 返回 403）时超过 60 秒不返回，都没有报错。SlateDB 上游 main 未修改。
    - **处理**：SlackerDB 在挂载期间开启自动提交（已提交）。moraine 修复：挂载时先做一次凭据检查，被拒绝立即报错（[morainedb/moraine#560](https://github.com/morainedb/moraine/pull/560)，本地已合入，Mac 端到端：错误密码 2 秒内报错）；SlateDB 侧提的 issue [slatedb/slatedb#2320](https://github.com/slatedb/slatedb/issues/2320) 已以「设计如此」关闭：SlateDB 默认无限重试是有意的，调用方可通过 `object_store_max_retries` 设上限（moraine 用的 SlateDB 0.18.1 已有此选项；moraine 只在只读模式下设为 1，写者仍为无限重试）。完全没有凭据（AWS 默认凭据链连不上实例元数据）时仍会无限等待，不在本次修复范围内。
    - **对集群的影响**：运行中的主节点若凭据失效，提交同样会无限挂起。租约续约会因 403 失败，3 秒后降级，关闭实例卡住时由降级看门狗结束进程，不会写错；但正在提交的客户端只能等到连接断开，结果未知。M4 要覆盖这个场景。
2. **客户端感知的中断取决于它的 socket 超时。** 主节点「假死」时，客户端会一直等在那条连接上。建议客户端设置 `socketTimeout`；M4 测量时区分「集群恢复时间」与「客户端感知时间」。
3. **只闸住了 PG 端口。** 管理端口（REST、数据服务 API）不经过写入闸门；正确性仍由 fencing 保证，但旧主可能在 3 秒内接受注定被封的请求。PoC 中集群模式建议关闭管理端口，工程化阶段补上。

**未做**：Windows 上运行 `run-e2e.sh`；fence 路径的端到端触发（M0 已在 moraine 层验证，dbserver 层由单元测试覆盖映射与通知）。

## M3 结果：StandBy 转发（Mac · SILO）

StandBy 已能把整条连接转发到主节点：三个真实节点在 SILO 上完成两次换主，三个写者（两个固定连某个节点、一个用多主机串）**全部 0 写错**。不连在故障节点上的客户端，崩溃换主中断约 6 秒，暂停换主 5.1–6.2 秒；本机回环上多一跳的延迟测不出来。代码在 `poc/cluster` 分支的 `dbserver/.../cluster/StandbyListener.java`，测试脚本与原始结果在 `poc/m3/`。

**实现方式**

- **转发**：StandBy 读到 StartupMessage 后连上租约中的主节点，补上 `slackerdb_forwarded_by=<本节点 ID>` 转发过去，之后双向原样转发字节；会话状态全部在主节点上。SSLRequest 仍回 `N`（dbserver 不支持加密）。
- **选主期间**：暂时没有可用主节点（租约过期、持有者是自己、主节点连不上）时，新连接最多等 `cluster.forward_wait_ms`（默认 10 秒），每 100 ms 重看一次租约；等不到回 `FATAL 57P03`。实测崩溃换主时，经 StandBy 重连的客户端没有收到错误，只是连接慢了几秒。
- **换主**：每 200 ms 检查一次，看到新任期就断开所有连向旧任期主节点的连接。读不到租约（存储抖动）不算换主，已有连接保留。
- **取消**：握手期从主节点回的 BackendKeyData 记下 pid；CancelRequest 按 pid 送回原主节点，且只在该任期仍是当前任期时才送，避免新主上同号会话被误取消。
- **为什么没有复用 dbproxy**：dbproxy 的转发基于 Netty，与 `ProxyInstance`（别名路由、实例注册、统计）耦合；抽到 `common` 要改动已在生产使用的代码，而 StandBy 需要的只是握手、加一个参数、记 pid、双向转发。工程化阶段若要让 dbproxy 直接读租约，再统一两份实现。

**测试**

- `StandbyForwardingTest` 10 个，用一个真实 `DBInstance` 当主节点：事务与预处理语句经转发正常执行；无主节点时等待后回 `57P03`；等待中主节点出现则连接成功；不转发给自己；已转发的连接不再转发；新任期断开旧连接、读不到租约时保留；取消经转发生效；StartupMessage 编解码与地址解析。dbserver 全量 719 个测试无回归。
- 端到端（`poc/m3/run-e2e.sh`）：

| 事件 | 结果 |
| --- | --- |
| `SELECT 1` 延迟，2000 次 | 直连 p50 165 µs、p99 477 µs；经 StandBy p50 155 µs、p99 320 µs，差异在噪声内 |
| `kill -9` 主节点 a | c 接管（挂载 670 ms）；多主机串写者中断 6.0 秒；固定连 c 的写者先经 c 转发、后 c 自己成为主节点，中断 6.0 秒；固定连 a 的写者在 a 重启前都连不上 |
| `SIGSTOP` 主节点 c 9 秒 | b 接管（挂载 716 ms）；StandBy a 在新任期出现后 0.4 秒断开连向 c 的转发连接，固定连 a 的写者经转发写到 b，中断 6.2 秒；多主机串写者 5.1 秒；固定连 c 的写者要等 c 恢复（9.2 秒） |
| 对账 | 固定连 a：ok 411、fail 92、unknown 2；固定连 c：ok 413、fail 9、unknown 1；多主机串：ok 449、fail 0、unknown 2。**确认成功的行全部存在，确定失败的行没有出现，结果未知的 5 行都不存在** |

**发现的问题**

1. **成为主节点的节点在挂载期间约 0.7 秒拒绝连接。** 它要先关闭 StandBy 监听，`DBInstance` 才能绑定同一端口，这段时间客户端收到 `08001`（连接被拒），设计中「挂载中按选主期间处理、挂起连接」没有做到。语句没有发出，不影响正确性；用多主机串的客户端会换到下一个节点。工程化阶段可让 `DBInstance` 接管已绑定的端口。
2. **固定连单个节点的客户端，可用性受这个节点限制。** 节点挂掉或暂停时转发帮不上忙，仍然推荐多主机串。
3. **dbserver 把取消（DuckDB 中断）报成 `XX000`，不是 PG 的 `57014`。** 与转发无关，直连同样如此；取消本身经转发生效。
4. **转发的代价只在本机测过。** 真实网络上约多一次节点间往返，M4 在注入延迟时一并测。

**未做**：Windows 上运行 `run-e2e.sh`；注入网络延迟下测转发代价（M4）；管理端口的转发（集群模式下仍建议关闭管理端口）。

## M4 结果：故障注入与对账（Mac · SILO）

在 Mac 上完成了「故障场景」表中 9 类场景各 30 次、S3 整体中断 120 秒专项、25 分钟随机混沌，**三轮全部零写错**：356,662 个确认成功的事务全部存在，22,039 个确定失败的事务一个都没出现，930 个结果未知的事务全部「整批存在或整批不存在」；没有重复行，DuckLake 快照号严格递增、无空洞。**单一故障的换主都在 10 秒内**（新主确认 p99 最差 7.7 秒）；**新主在挂载中崩溃这种连续故障超过 10 秒**（p50 11.3 秒）。代码在 `poc/cluster` 分支的 `poc/m4/`（`ChaosRunner.java` 一个程序管全部，Mac 与 Windows 共用），原始数据在 `poc/m4/results/`。

**测试方式**

- 三个节点各由「服务管理器」线程看护，退出（被杀、看门狗结束进程）1 秒后重启。每个节点的 S3 流量与对外转发地址各走一个 Toxiproxy 代理。
- 5 个客户端每 100 ms 提交一个 5 行事务（3 个用多主机串、2 个固定连 StandBy），另有一个每次新开连接的探针。每个事务记为确认成功、确定失败（COMMIT 前出错，或 COMMIT 收到 `57P03` / `25006`）或结果未知，结束后全表对账（对账方法见「PoC 环境与测试计划」）。
- 每次注入前等集群稳定；「新主确认」取自节点日志（新任期确认时刻 − 注入时刻）。

**每类 30 次**

| 场景 | 换主 | 新主确认 p50 / p99 (ms) | 客户端最大间隔 max (ms) | 说明 |
| --- | --- | --- | --- | --- |
| 主进程崩溃 | 30/30 | 6011 / 6783 | 7205 | |
| 主进程暂停 9 秒 | 28/28 | 5690 / 6118 | 9453 | 客户端卡在暂停的主节点上，等它恢复才重连；2 次因测试程序的稳定判定超时跳过 |
| 主节点到 S3 丢响应 12 秒 | 30/30 | 7302 / 7685 | 8229 | 请求照常到达存储，响应全部丢失 |
| 主节点与其他节点断网 15 秒 | 0/30 | - | 341 | 不换主；StandBy 立即拒绝，多主机串换到主节点 |
| S3 整体中断 30 秒 | 30/30 | 36303 / 37167 | 37862 | 中断期间拒绝写入，恢复后约 6 秒选出新主；120 秒专项：121.8 秒 |
| 新主在挂载中崩溃 | 30/30 | 11254 / 11835 | 12559 | 两轮选主，超过 10 秒 |
| 新主到 S3 加 1.5 秒延迟 | 30/30 | 6078 / 6887 | 7598 | 「接管互相封锁」专项，未出现互相封锁 |
| StandBy 崩溃 | 0/30 | - | 689 | |
| StandBy 清空本地目录后重启 | 0/30 | - | 455 | |

挂载耗时 p50 834 ms、max 1163 ms（180 次）。看门狗结束进程 60 次，全部是 S3 丢响应或中断时旧主关闭实例超过 5 秒，由服务管理器重启后以 StandBy 加入。

**M4 中修复的问题**

1. **dbserver：大结果集遇到读得慢的客户端时报错**（master `a422993f`）。背压等待用的 future 绑定在当前业务线程上，Netty 判定为死锁，客户端收到 `ERROR: DefaultChannelPromise@...(incomplete)`。与集群无关，单机同样存在；已修复并加回归测试。
2. **换主期间经 StandBy 的新连接直接报 `57P03`。** StandBy 的租约视图在超时前仍指向刚重启的旧主，旧主把转发来的连接拒绝了。现在目标回 `57P03` 时，StandBy 按「暂无可用主节点」继续等。
3. **节点间断网时，多主机串里排在前面的 StandBy 让客户端等满 10 秒。** 现在主节点连不上、而它的租约在 2.5 秒内刚续过时，StandBy 立即回 `57P03`，客户端换下一个地址；断网场景的客户端间隔从 15 秒降到 0.3 秒。

**发现的问题**

1. **新主在挂载中崩溃时切换超过 10 秒**（p50 11.3 秒、max 11.8 秒）。已决定：闸口 3 的 10 秒只针对单一故障，连续故障单独记录（第 7 项）。
2. **提交延迟随数据增长**：约 3 小时、28.5 万个快照后，提交 p50 从 23 ms 升到 228 ms；挂载耗时不随之增长。测试期间没有做任何表维护（合并小文件、过期快照）。与集群机制无关（续约在独立线程上、转发只搬字节、挂载耗时不变），已移出闸口 3 单独跟踪（第 8 项）。根因是 moraine 每次提交都扫一遍全部快照，见「提交延迟增长：根因与修复」。
3. **主节点「假死」时客户端感知时间取决于 `socketTimeout`**：TCP 握手由内核完成，启动报文却没有回应，新连接也会卡住。建议客户端把 `socketTimeout` 设短（如 3 秒），多主机串才能尽快换到下一个节点。
4. **必须有服务管理器**：旧主在 S3 不可用时关闭实例会超过降级时限，由看门狗结束进程（M4 中 60 次），需要 systemd、Windows 服务等把它重新拉起。

**未做**：Windows 上运行（需 PsSuspend，至少连续 2 小时混沌）；AWS S3；在表维护任务运行时重复故障测试。

**Linux AARCH64（8MB 修复前基线，2026-12-09）**：用 `c407fe58` + `b20c405` 的 linux_arm64 artifact
跑完 M0–M3、A/B/D 与 M5-F：零写错，单一故障换主 ≤ 10 秒，经 dbproxy 与直连一致；轮次 C/E/G 在
60–70 分钟后复现 Windows 第一轮的 attach 增长与 4 秒超时墙（WAL 回放积压，`471642cd` 修复前），
并在 M5-G 观察到一次「StandBy 活着但不服务」的僵尸进程。详见
[poc/m4/results-linux-aarch64-silo.md](../poc/m4/results-linux-aarch64-silo.md)。修复后需在 AARCH64 上
重跑 C/E/G；Linux 的挂载起点比 Windows 高约 0.2 秒，修复后的余量更小。

**Linux AARCH64 第三轮（`5ac32722` + moraine `7297573`，2026-12-09）**：8MB 与租约续约修复均验证有效。
冒烟、E、C、M5-F、M5-G 合计约 604 万行、121 万次成功提交，零写错；C/E/M5-G 都跑满 120 分钟，挂载稳定在
2.0–2.8 秒、无 attaching halt，`lease taken: 412` 为 0，经 dbproxy 与直连一致 —— **闸口 3 的 Linux AARCH64
2 小时条件达成**。遗留：`expire_snapshots` 在持续写入下 15 个周期全部失败，只在停止写入后回收；M5-G
第 90 分钟复现 StandBy 僵尸（已留 jstack 并恢复）。详见
[poc/m4/results-linux-aarch64-3rd.md](../poc/m4/results-linux-aarch64-3rd.md)。

## M5 结果：经 dbproxy 接入（Mac · SILO）

客户端连 dbproxy 时，单一故障下与直连同样快、同样没有写错。修复前 dbproxy 在旧主节点整机丢失时会继续把新连接转给它，最长 13.5 秒；改为方案 (a) 后与直连一致（6.1 秒）。M5 运行中还发现并修复了一个从 M2 起就存在的问题：写入闸门会把已经生效的提交报成 `57P03`（确定失败），见下文。代码在 `poc/cluster`（`ClusterNode`、dbproxy 的 `PostgresProxyServerHandler`、`PostgresServerHandler`），运行方式与原始数据在 `poc/m4/`（`README.md` 的「M5」一节、`results/m5-*`）。

**测试方式**：在 M4 的程序上加一个 dbproxy（只靠组播发现后端，本身不注入故障）和两个经它的客户端（长连接、每事务新开连接的探针），与直连客户端同时运行、一起对账。新增场景 `crash-stay-down`：杀主节点后 30 秒内不重启，模拟整台机器丢失——其余场景里被杀的节点 1 秒后就以 StandBy 在原端口回来，替 dbproxy 转发，会掩盖问题。另用 `proxy_errors.py` 统计每次注入后「恢复后仍失败」的连接：写入恢复只看第一次成功，看不出 dbproxy 还在把一部分连接转给死节点。

**修复前（现状）**：零写错，第一次成功的时间与直连相同，但：

| 场景（各 10 次） | 探针 | 恢复后仍失败 | 最后一次失败 max |
| --- | --- | --- | --- |
| 旧主整机丢失（crash-stay-down） | 直连多主机串 | 0 | 6.1 秒 |
| 旧主整机丢失（crash-stay-down） | 经 dbproxy | 279 | **13.5 秒** |

原因与读代码的判断一致：dbproxy 只认主节点（只有主节点的实例发组播通告）；旧主崩溃后条目要等 15 秒才过期，期间新连接被轮询到死地址，连不上即报 `SLACKERDB-00023`，不换下一台。主节点到 S3 丢响应时，旧主降级先发 `BYE`、新主挂载后才发 `HELLO`，中间 dbproxy 一台后端都没有，报 `SLACKERDB-00018`（库不存在，10 次共 369 个）。

**修复（方案 a）**

1. 集群节点从启动到停机一直发组播通告，不分角色（`ClusterNode`）；实例自己不再通告，换主时不会出现「旧主已 BYE、新主还没 HELLO」的空档。
2. dbproxy 对每条新连接按轮询顺序取组内全部后端作为候选：连不上、在回复任何报文之前断开、或第一个回复是 `57P03` 时换下一台。此时客户端还没有收到任何后端字节，后端也只收到了 StartupMessage，重试不会重复执行任何语句；其他错误（如认证失败）与最后一台的回复原样交给客户端。新增 `BackendRetryRoutingTest`。

**修复后（复测各 10 次，pause 30 次；零写错）**

| 场景 | 写入恢复 p50 / max（直连） | 写入恢复 p50 / max（经 dbproxy） | 经 dbproxy 恢复后仍失败 |
| --- | --- | --- | --- |
| 旧主整机丢失 | 5.9 / 6.5 秒 | 6.0 / 6.5 秒 | 0（最后一次失败 6.2 秒，直连 6.2 秒） |
| 主进程崩溃 | 6.0 / 6.8 秒 | 6.0 / 6.7 秒 | 与直连相当 |
| 主进程暂停 9 秒 | 5.8 / 9.1 秒 | 9.1 / 9.3 秒 | 与直连相当 |
| 主节点到 S3 丢响应 | 6.8 / 7.0 秒 | 6.8 / 7.0 秒 | 与直连相当 |
| 新主在挂载中崩溃 | 11.2 / 12.0 秒 | 11.2 / 12.1 秒 | 与直连相当 |

「与直连相当」指两者都只有个位数的 `08006`（连接在恢复后被断开，例如旧主以 StandBy 身份回来时关闭转发连接），数量与直连相同。暂停场景里经 dbproxy 的探针要等暂停的主节点恢复（约 9 秒）：TCP 握手由内核完成，dbproxy 无法区分「暂停的节点」与「正在等主节点出现的 StandBy」（后者最多等 10 秒），与直连客户端的 `socketTimeout` 问题相同。

**M5 中发现并修复：写入闸门把已生效的提交报成 `57P03`**

- **现象**：修复 dbproxy 后的第一轮里，对账发现 2 个「确定失败却已生效」的事务（PHANTOM），都在暂停场景、都不经 dbproxy（多主机串直连与固定连 StandBy 各一个）。
- **原因**：JDBC 把 COMMIT 作为 Parse/Bind/Execute/Sync 一次发出。主节点在执行 COMMIT 的 16–34 ms 内被暂停，提交在暂停前已写入；恢复时租约已过期，写入闸门拦下了随后的 Sync，回 `57P03`。客户端对 `57P03` 的理解是「语句没有执行」，于是把已生效的提交记为确定失败。M2 起就存在，M4 的 30 次暂停没有碰到这个时序。
- **修复**：闸门只拦截会开始执行的报文（Query、Parse、Bind、Execute、COPY 数据）；Sync、Flush、Describe、Close、CopyFail 放行。已执行的 COMMIT 得到正常应答，下一条语句才被拒绝。新增 `ClusterGateTest`：闸门在 Execute 之后关闭时提交被正常应答且已生效、下一条语句收到 `57P03`；在 Execute 之前关闭时收到 `57P03` 且未生效。旧规则下前者失败。
- **复测**：暂停 30 次及其余场景各 10 次，零写错。

**仍未覆盖**：经 dbproxy 的管理请求（集群节点不通告管理端口）；dbproxy 自身故障（客户端可在连接串里写多个 dbproxy）；Windows 上运行。

## 提交延迟增长：根因与修复（Mac · 本地磁盘）

M4 三小时运行中提交 p50 从 23 ms 升到 228 ms（决定第 8 项）。根因在 moraine：每次带内联数据的提交都把湖里**全部快照记录**扫一遍，提交成本与快照总数成正比，不做维护就没有上限。定期过期快照可以把它压回去；修掉扫描后提交耗时与快照数无关。已向上游提 issue [morainedb/moraine#578](https://github.com/morainedb/moraine/issues/578)，修复已提交 PR [morainedb/moraine#581](https://github.com/morainedb/moraine/pull/581)（分支 `perf/schema-versions-complete`）。

**定位**

- 单进程、单客户端、不起集群、湖放在本地磁盘（不经 S3），每个事务插入 5 行后提交，复现出同样的线性增长：每多 1000 次提交约慢 0.55 ms（M4 为 0.78 ms）。
- M4 的数据里，换主前后提交耗时相同：成本在存下的数据里，与进程无关；单客户端同样增长，与并发无关；插入语句本身始终是个位数毫秒，增长只在提交上。
- 5 行的小插入被 DuckLake **内联**存进 catalog，不生成 Parquet 文件（本地测试 data 目录文件数为 0）。之前写的「数据文件同样数量级」不对，增长的是快照数。
- 对 5.7 万快照时正在提交的进程采样：**93% 的提交时间**在 `GetTableSchemaVersions`。提交内联数据时要查这张表的 schema 版本（只用到「建表版本」和「最后一次结构变化」），而 moraine 读 `ducklake_schema_versions` 的游标为兼容旧存储，**无条件把全部快照记录扫一遍**，即使只查一张表。这张表实际只有 1 条 schema 版本记录。

**影响（未修复、不做维护时）**

| 方面 | 影响 |
| --- | --- |
| 正确性 | 无。3 小时、28.5 万次提交零写错 |
| 换主 / 挂载 | 无。挂载不走这条路径，耗时不随数据增长 |
| 提交延迟 | 按 M4 斜率，持续 30 TPS（每天约 260 万快照）时一天后约 2 秒、两天后约 4 秒，没有上限 |
| 吞吐 | 写客户端多为串行提交，吞吐约等于客户端数 ÷ 提交耗时；M4 中 5 个客户端在 228 ms 时只剩约 22 TPS |
| 换主时的「结果未知」 | 提交越慢，换主时在途的提交越多，`40003` 越多（不会错，但需客户端核实） |

结论：不阻碍闸口 3；**生产中若既不修复也不维护，则是阻碍性问题**。

**维护能否压住：能。** 5.9 万快照时执行 `ducklake_expire_snapshots`（0.4 秒，只留最新 1 个快照）：清理前提交 p50 35 ms，刚清理完 49 ms（推测是已删记录在 SlateDB 合并前仍被扫到，未核实），随后回到 12 ms（与新湖相同）。按 30 TPS 估算，每小时清理一次时提交最多多约 85 ms，每 10 分钟一次时约 15 ms。可用 moraine 的 `META_MAINTENANCE_INTERVAL` 与 `META_MAINTENANCE_EXPIRE_SNAPSHOTS_OLDER_THAN` 自动执行；代价是被清理的快照不能再做时间回溯。

**修复（本地验证）**

- **思路**：自 2026-08-02（moraine #68）起，所有提交路径都在写快照的同一批里写入对应的 schema 版本记录；扫快照只是为了补出更早的旧存储里缺的那些行。新建的湖在格式记录（`FormatValue`）里多存一个 `schema_versions_complete` 标志；带标志的湖跳过扫快照，没有标志的旧湖保持原逻辑。格式记录被改写时（升级格式、启用或撤销 commit log、迁移）把标志原样带过去。
- **为什么不只看格式版本号**：迁移不会回填 schema 版本记录，2026-08-02 前建、后来升级的湖格式号虽新，仍可能缺行。
- **不改变磁盘格式的兼容性**：只在现有 protobuf 记录里加一个字段，旧版本读得了；旧版本改写格式记录时会丢掉这个字段，结果只是退回慢路径，不会读错。

**会不会带来其他问题（含 ALTER TABLE 等 DDL）**

- **DDL**：每次改变表结构的提交（建表、加列、删列、改名、改类型）都在同一批里写 schema 版本记录，跳过扫快照不影响「最后一次结构变化」的结果。用同一套 SQL 分别在修复前后的扩展上运行并对比——加列、改列名、删列、改列类型、建表再删表、内联数据落盘、合并文件、过期快照与清理后再加列、重新挂载后读写——所有查询结果、时间回溯结果和 `ducklake_schema_versions` 内容**完全一致**。
- **过期快照**：schema 版本记录不随快照删除（只有删表清理会删），跳过扫快照后反而不再依赖快照是否还在。
- **少见路径**：表有数据文件、却没有任何 schema 版本记录时，原逻辑用扫描得到的「当前 schema 版本」补一行；修复后仅在这种情况下再扫一次快照求出它，结果不变。
- **旧湖用不上**：2026-08-02 前建的湖没有标志，仍然随快照增长，要靠定期过期快照，或将来上游补一个「确认无缺行后写入标志」的一次性回填。我们的湖都是新建的。
- **未改的另一处扫描**：同一游标还会把这张表的全部数据文件记录扫一遍，成本与这张表的文件数成正比（不是快照数）；内联数据落盘后文件会增多，靠合并文件压住。已在 issue 中一并说明。

**验证结果**

| 项目 | 结果 |
| --- | --- |
| moraine 全部测试 | 1846 个通过、0 失败（新增 2 个；原有一个「旧存储」测试改为显式构造无标志的存储） |
| rustfmt / clippy | 通过 |
| 新湖，修复后，0 → 5 万次提交 | 每 5000 次一组 p50 均为 12 ms、p99 14 ms，不再增长（修复前同样位置 13 → 35 ms） |
| 修复前建的 6 万快照的湖，用修复后的扩展 | p50 34–35 ms，与修复前相同（无标志，走原逻辑，读写正常） |
| DDL 对比 | 修复前后结果完全一致 |

**修复前后的两个版本**在大量清理后重新挂载时都会打印「row summary … not found」等警告，与本修复无关。

### 顺带发现：提交在 DuckDB 工作线程上栈溢出（上游 issue [#579](https://github.com/morainedb/moraine/issues/579)）

- **现象**：DuckDB 执行显式 `COMMIT` 时，如果这条语句的任务恰好落在 DuckDB 的工作线程上，moraine 的提交会把该线程的栈撑爆，进程直接退出（DuckDB CLI 为 SIGBUS，DuckDB JDBC 驱动为 SIGILL，崩溃报告均指向 `MoraineCatalogHandle::block_on_commit`，线程为 `TaskScheduler::ExecuteForever`）。
- **复现（纯上游 `main` 构建，macOS）**：显式 `BEGIN` / `INSERT` / `COMMIT` 循环 200 次、默认线程数（12）——5 次运行全部崩溃，在第 2–29 次提交之间；`SET threads = 1` 或自动提交时不崩溃。崩溃时机随机，取决于哪个线程执行该任务。
- **原因**：提交的 future 按值在 `block_on_commit`（190 KB）、`Runtime::block_on`（142 KB）、`poll`（190 KB）三层栈帧里各存一份，合计约 522 KB，超过 macOS 工作线程默认的 512 KB 栈。Linux 默认 8 MB 无问题；**Windows 默认通常 1 MB，只剩约一半余量**，且 MSVC 下的栈帧大小未测。
- **修法（本地已验证）**：把提交的 future 放到堆上（`Box::pin`）。同一复现 5 次全部通过；上游 e2e 在 macOS 上本身就因这个问题随机失败（`main` 44 个失败，其中 40 个 SIGBUS），加上这个修法后 e2e 全部通过（450 个测试与 263 个 sqllogictest 断言）。已提交 PR [morainedb/moraine#583](https://github.com/morainedb/moraine/pull/583)：每个 `block_on` 入口先把 future 放到堆上，读路径也一并覆盖；新增回归测试（512 KiB 栈的线程上提交一个状态 128 KiB 的 future，修复前栈溢出、修复后通过）；修复后 `block_on_commit` 栈帧最大 38.5 KB（原 190 KB）。
- **为什么 SlackerDB 的运行没遇到**：dbserver 默认把 DuckDB 线程数设为「80% 内存（GB）÷ 10」，至少 1。测试 Mac 为 16 GB，算出来是 1 个线程，没有工作线程。dbserver 把客户端的 `COMMIT` 作为 SQL 语句交给 DuckDB 执行，线程数 ≥ 2 时就可能落到工作线程上：**内存 ≥ 20 GB 的服务器默认就会是 2 个以上线程**。
- **对 Windows 验证的要求**：在 Windows 上运行时把线程数设为 ≥ 2（或用内存 ≥ 20 GB 的机器），以显式 `COMMIT` 持续写入，确认不崩溃；在上游修复前，若出现崩溃，临时办法是把 dbserver 的 `threads` 设为 1。

**已决定（2026-12-07）**：工程化阶段**默认开启定期过期快照**（间隔 10 分钟到 1 小时），即使上游合入修复也开启，用于回收存储；并在维护运行时重做故障测试，届时 M4 对账的「快照号无空洞」改为只检查保留下来的快照。修复已提交上游 PR [#581](https://github.com/morainedb/moraine/pull/581)。

## 自动维护：`lake.moraine.*` 参数（已在 `poc/cluster` 实现，Mac 已验证，快照过期有上游问题）

工程化阶段默认开启自动维护（见「提交延迟增长」）。做法是在 dbserver 配置里加一个总开关和一个透传前缀（`lake.moraine.*`），dbserver 把它们变成 moraine 的 `META_*` 挂载选项，写进业务湖和系统湖的 `ATTACH` 语句。SlackerDB 只负责拼选项，维护线程、调度、重试和记录全部由 moraine 负责；SlackerDB 不另起定时任务，也不自己执行 `CALL ducklake_*`。

**为什么这样做**

- **只在主节点运行**：moraine 只在读写挂载时启动维护线程，StandBy 不挂载湖，因此不会有两个节点同时维护。
- **换主后接着做**：`META_MAINTENANCE_KIND 'routine'` 把上次成功的时间和覆盖到的快照存在湖里（`sys/maintenance_status`），不放在进程内存中。新主节点挂载后最多 30 秒检查一次，距上次成功超过间隔就立即执行。不设这个选项时，计时器会随进程重置，频繁换主可能导致维护一直不执行。
- **旧主写不进去**：旧主节点被 fence 后，它正在执行的维护提交会失败，记为一次失败，由新主节点重做。维护的每次提交都是原子的，不会留下半截结果。
- **不拖慢换主**：挂载时不立即执行维护，第一次检查在挂载后约 30 秒，不影响 10 秒内完成换主。

**参数**

只有两类，不与 dbserver 的其他参数交叉，也不逐项翻译 moraine 的选项：

| 参数 | 默认 | 作用 |
| --- | --- | --- |
| `lake.moraine.maintenance` | `true` | 总开关：`true` 时加上自动维护选项，`false` 时不加任何 `META_MAINTENANCE_*` |
| `lake.moraine.option.<NAME>` | — | 原样透传为挂载选项 `META_<NAME> <值>`；值按 SQL 字面量原样写入，如 `lake.moraine.option.MAINTENANCE_INTERVAL=INTERVAL '30 minutes'` |

只在 `ducklake_meta` 为 `moraine:` 时生效；其他元数据后端忽略这两类参数（启动日志给出提示）。

**内置的默认维护选项**：总开关为 `true`，且没有配置任何 `lake.moraine.option.MAINTENANCE_*` 时使用。

```
META_MAINTENANCE_INTERVAL                    INTERVAL '10 minutes'
META_MAINTENANCE_KIND                        'routine'
META_MAINTENANCE_AFTER_SNAPSHOTS             20000
META_MAINTENANCE_EXPIRE_SNAPSHOTS_OLDER_THAN INTERVAL '1 hour'
META_MAINTENANCE_FLUSH_INLINED_DATA          true
META_MAINTENANCE_MERGE_ADJACENT_FILES        true
META_MAINTENANCE_CLEANUP_OLD_FILES_OLDER_THAN INTERVAL '1 hour'
```

不包含的两项：`DELETE_ORPHANED_FILES` 时长设短了会删掉还没提交的事务写好的文件，造成数据丢失，需要时自行配置，建议不短于 `1 day`；`COMPACT_STORE` 成本高，与 moraine 的默认一致。

规则：

- **整组替换，不合并**：只要配置了任意一个 `lake.moraine.option.MAINTENANCE_*`，内置的默认维护选项就整组不用，只用配置的这些。这样不会出现「默认值和自己配的混在一起」的情况，也避开 moraine 对「同一步骤既关闭又给参数」的报错。想在默认之上改一项，就把整组抄过去再改。
- **总开关为 `false` 时**又配置了 `lake.moraine.option.MAINTENANCE_*`，启动时报错，不猜哪个算数。不以 `MAINTENANCE_` 开头的 `lake.moraine.option.*` 不受总开关影响，照常透传。
- **自定义时缺 `MAINTENANCE_KIND`**：启动日志给出警告，因为这样换主后维护计时会从头算。
- **不允许重复**：同一个选项同时出现在 `lake.moraine.option.*` 和 `ducklake_meta` 的 query 里时，启动报错，不静默覆盖。
- **两个湖用同一组选项**：业务湖和系统湖（审计历史等）都按这组选项维护。系统湖也会持续产生快照，同样需要维护。
- **校验交给 moraine**：dbserver 不检查选项名和值，拼进 `ATTACH`；写错了由 moraine 在挂载时报错，启动失败。时长要写 `INTERVAL`，不要写时间戳：挂载选项只求值一次，时间戳会固定在挂载那一刻。
- **可观测**：启动日志打印实际使用的维护选项（不含凭据）。维护结果通过 `moraine_maintenance_status('<库名>')` 和 `moraine_maintenance_progress('<库名>')` 查询。

**默认值的依据**

- **快照保留 1 小时、间隔 10 分钟**：快照数在「30 TPS × 1 小时」到「30 TPS × 1 小时 10 分」之间波动，约 11–13 万。上游合并 [#581](https://github.com/morainedb/moraine/pull/581) 之前，提交耗时随快照数增长，每 1000 个约 0.55–0.78 ms，这相当于每次提交稳定多出约 60–100 ms；合并之后与快照数无关。#581 合并前，写入量大的部署可把保留时间降到 `10m`。
- **`AFTER_SNAPSHOTS` 20000**：写入突增时不必等满 10 分钟。但它只会让维护提前执行，并不能多清理快照，因为过期仍按保留时间判断。
- **两类删除的时长**：`CLEANUP_OLD_FILES` 和 `DELETE_ORPHANED_FILES` 的时长是安全边界，不是性能参数，宁长勿短。

**风险与需要验证的事项**（工程化阶段，接在 M4 混沌测试之后）

1. **维护与业务提交冲突**：flush、merge 与同一张表的写入可能发生事务冲突。moraine 会重试维护本身，最多 3 次；需要确认业务提交不会因此失败（零写错要求）。验证方法：开启默认维护跑 M4 混沌测试，统计客户端写错。
2. **降级被维护拖住**：关闭实例时会等正在执行的维护结束。一次长时间的 merge 可能超过 `cluster.demote_timeout_ms`（5 秒），这时会按现有兜底结束进程。结果是安全的，但会多一次进程重启；需要测出维护执行中降级的耗时。
3. **换主时正在维护**（决定第 8 项转来的「表维护运行中换主」测试）：确认新主节点在约 30 秒内接着维护，且湖内容与对账结果一致。
4. **维护本身的耗时**：在 10 万级快照、数千个小文件的规模下测一次完整维护的耗时，以及它对同时进行的提交延迟的影响。

**Mac 验证结果（2026-12-08，fork `main` `b20c405`；数据在 `poc/m4/results/threads4-crash-pause-*`、`maint-chaos-120min-*`）**

- **轮次 D（`THREADS=4`，crash、pause 各 10 次）**：零写错，日志中没有栈溢出、SIGSEGV、SIGBUS 或 SIGABRT；10 个退出码 137 对应 10 次 `kill -9`，3 个退出码 143 是收尾时正常关闭三个节点。按「任一客户端第一次成功提交」计，crash 5.5–6.4 秒、pause 4.6–6.1 秒恢复。`summary.md` 里 pause 的「写入恢复」p50 9.0 秒来自探针：注入时它的连接若正好在被暂停的主节点上，要等暂停结束（约 9 秒），与 M5 的说明一致。
- **轮次 E（默认维护，混沌 120 分钟，125 次注入）**：
    - **零写错**：成功 360972、确定失败 12701、结果未知 299（其中 110 个已生效），无丢失、多出、残缺、重复。
    - 单一故障换主都在 10 秒内（crash p99 6.7 秒，主节点到 S3 丢响应 p99 8.8 秒）；`attach-crash` p50 11.5 秒，与 M4 相同。
    - 提交延迟 p50 13 ms、p99 109 ms（M4 无 #581 时 p50 48 ms）。
    - 看门狗结束进程 24 次，正好等于 S3 中断与丢响应的注入次数（11 + 13），与维护无关。
    - 挂载耗时 p99 2.6 秒（M4 为 1.05 秒），可能与快照一直没被回收有关（结束时 36 万个）。
    - **维护本身随换主继续执行**：前 1 小时每约 7 分钟一次（快照数先达到 `AFTER_SNAPSHOTS` 20000），每次 11 个步骤，都没有失败。
    - **快照过期一次也没成功**：湖满 1 小时、有快照到期后，`expire_snapshots` 每次都在第一批失败：`commit conflict: a concurrent commit moved the head on every attempt`。最后一次完整维护停在 02:27（那时还没有快照到期），结束时 361101 个快照一个也没回收；失败后约 35 秒重试一次。业务写入不受影响。

**快照过期在持续写入下无法完成（上游 moraine 问题，[#594](https://github.com/morainedb/moraine/issues/594)）**

- **原因**：维护按每批 64 个快照调用 `ducklake_expire_snapshots(versions => [...])`（`maintenance.cpp` 的 `RunSnapshotExpiryBatches`）。自上游 #580 起，每批是一次「保持 head 的提交」：按当前 head 规划，必须在下一次业务提交移动 head 之前落地，最多试 10 次（`MAX_HEAD_PRESERVING_ATTEMPTS`）。一批的耗时随湖里的快照总数增长（无写入、2 万个快照时约 64 ms 一批），而 50 TPS 时 head 约每 20 ms 移动一次，所以每次都输掉。快照越多越清不掉，问题会自我加剧。
- **单进程复现**（`poc/m4/expiry-under-load.sql` 为纯 SQL 版，在 DuckDB CLI 中连续提交 3000 次，10 次维护全部失败；`poc/m4/ExpiryUnderLoad.java` 可按固定速率提交。均为本地湖，先积压 2 万个快照）：1 TPS 时约 20 秒清完；50 TPS 时每次都在第一批失败，积压只增不减。积压很小时（每 3 秒清一次），50 TPS 也能正常过期。
- **对 SlackerDB 的影响**：写入正确性不受影响。但写入量持续较高时快照不会被回收：存储一直增长，挂载变慢，进而拉长换主时间。上游 #581 合并后提交延迟已与快照数无关，所以不影响提交延迟。
- **应对**：
    - 需要上游修复。已提 issue [#594](https://github.com/morainedb/moraine/issues/594)，附纯 SQL 复现。[后续评论](https://github.com/morainedb/moraine/issues/594#issuecomment-7515786013) 读代码后修正了 issue 里的方向：
        - 每次规划都要扫描全部快照、表、文件等，成本取决于湖的规模，与批次大小几乎无关，所以「冲突时缩小批次」基本无效。
        - 「每轮维护只规划一次、分批落地」能降低成本，但不能根治。
        - 最好的方向是「中间插进来的普通提交与这批无关时，不重新规划，直接接到新的最新提交之后」：被判定可删除的版本，结束点都不晚于当时的最新提交，之后提交产生的新快照看不到它们，所以判定不会失效。
        - 这个方向需要由代码强制三个条件：中间只有产生新快照的普通提交；写集不重叠，特别是名称映射、内联删除和待删文件计划行；缓存失效仍然正确。
    - 已按这个方向实现并提交上游 PR [#595](https://github.com/morainedb/moraine/pull/595)（分支 `fix/expiry-rebase`，基于上游 `main` `dcd4f26`）：
        - 维护请求输给并发提交后，若中间只有产生新快照的提交，且计划写的每个键的值都没变（规划后与落地前各点读一次比对），就沿用原计划，否则重新规划。
        - 其他维护操作行为不变。
        - 新增 4 个单元测试，并做了反向验证：关掉沿用逻辑、或让检查总是通过，都会有对应测试失败。
        - 用纯 SQL 复现验证：修复前 10 次维护全部失败、剩 23002 个快照；修复后每次都成功，首次就回收了 20083 个，最后剩 380 个，数据 23000 行完整。
        - `slackerdb/check.sh` 全部通过。
        - 已合入 fork 的 `main`（`e50d89f`，2026-12-08），`check.sh` 全部通过（含 #595 的 3 个回归测试）。Windows / Linux 测试的轮次 E 以快照被回收为判据。
    - 在上游修复前，SlackerDB 可做的有：低峰期运行维护（目前没有时间窗参数），或在业务允许时短暂暂停写入后手动执行 `CALL ducklake_expire_snapshots(...)`。
    - 工程化阶段的「定期过期快照」（决定 8）要等这个问题解决后才有意义。

## 待确认问题与风险

**需要决定**

1. ~~PoC 代码位置~~：已定为 gitee 仓库的 `poc/cluster` 分支，闸口 3 通过前不合入 master。
2. ~~客户端接入：PoC 是否只覆盖 JDBC 多主机串直连节点，经 dbproxy 接入留到工程化阶段？~~：已决定（2026-12-07）需要验证经 dbproxy 接入，纳入闸口 3，见「M5：经 dbproxy 接入的验证」。
3. ~~`COMMIT_OUTCOME_UNKNOWN` 的 SQLSTATE~~：M2 采用 `40003`（statement_completion_unknown）；被 fence 用 `25006`，非主节点用 `57P03`。
4. ~~M0 发现的两个 moraine 缺陷~~：已修复并提交上游 PR [#558](https://github.com/morainedb/moraine/pull/558)、[#559](https://github.com/morainedb/moraine/pull/559)。
5. ~~AWS S3 实测~~：已决定（2026-12-07）本轮不做，短期也不考虑；PoC 与闸口 3 只以 S3 兼容存储为准。
6. ~~凭据错误无限重试的上游修复~~：已按 (a) 提交 [morainedb/moraine#560](https://github.com/morainedb/moraine/pull/560)；(b) [slatedb/slatedb#2320](https://github.com/slatedb/slatedb/issues/2320) 已被上游以「设计如此」关闭（默认无限重试是有意的，可用 `object_store_max_retries` 设上限），SlateDB 侧不会改，快速失败只能靠 #560；写者不设重试上限（2026-12-07 决定，保持现状）。
7. ~~新主在挂载中崩溃（连续两次故障）时切换约 11–12 秒，超过闸口 3 的 10 秒~~：已决定闸口 3 的 10 秒只针对单一故障，连续故障单独记录；租约超时保持 5 秒（未采用「降到 4 秒」：对存储抖动更敏感，且需重跑 M4）。
8. ~~提交延迟随快照数增长（3 小时内 23 → 228 ms）~~：与集群机制无关，移出闸口 3。根因在 moraine（每次提交扫一遍全部快照），issue [#578](https://github.com/morainedb/moraine/issues/578)，修复 PR [#581](https://github.com/morainedb/moraine/pull/581)；工程化阶段默认开启定期过期快照。见「提交延迟增长：根因与修复」。与集群相关的只剩「表维护（大写事务）进行中换主」，放到工程化阶段测试。

**风险**

| 风险 | 影响 | 应对 |
| --- | --- | --- |
| moraine 在 S3 上挂载耗时超过 2 秒 | 切换时间超过 10 秒 | M0 实测；必要时缩短租约超时，或研究让挂载提速的上游改动 |
| 提交在 DuckDB 工作线程上栈溢出（moraine [#579](https://github.com/morainedb/moraine/issues/579)），DuckDB 线程数 ≥ 2 时进程崩溃 | 主节点崩溃触发换主；内存 ≥ 20 GB 的服务器按 dbserver 默认即为多线程 | Windows 上以线程数 ≥ 2 验证；上游修复前必要时把 `threads` 设为 1；已由上游 [#582](https://github.com/morainedb/moraine/pull/582)、[#583](https://github.com/morainedb/moraine/pull/583) 修复 |
| SlateDB 写失败时无限重试，挂载与提交可能永不返回（SlateDB 确认这是设计如此，[#2320](https://github.com/slatedb/slatedb/issues/2320) 已关闭） | 节点卡死、无法降级 | SlackerDB 侧对挂载和提交设超时；超时后放弃该次操作，必要时重启 DuckDB 实例甚至进程。凭据错误由 moraine [#560](https://github.com/morainedb/moraine/pull/560) 在挂载时快速报错；SlateDB 的 `object_store_max_retries` 可设重试上限，但 moraine 目前只对只读模式设置；**写者不设上限，保持现状**（2026-12-07 决定：设了之后存储短暂不可用会直接报错，而不是等它恢复） |
| 超时后被放弃的提交仍在后台继续，之后可能才落盘 | 客户端已收到「结果未知」，数据却在稍后出现 | 这正是「结果未知」的语义，对账时按「整体存在或整体不存在」判断；降级后关闭整个 DuckDB 实例，确保不再有后台写入 |
| 只读挂载会写 `manifest/` 下的检查点 | 若将来让 StandBy 只读挂载以提供本地读，就违背了「StandBy 不碰 catalog」 | PoC 中 StandBy 不做任何挂载；本地读不在本次范围内 |
| 本地 S3 存储或 Java S3 SDK 的条件写行为与 AWS S3 有差异 | 两个节点可能同时认为自己赢得竞选 | M0 用并发竞选测试验证；即使出错，也由 fencing 兜底，只影响可用性。短期不在 AWS 上实测（决定 5），将来换用任何存储前先跑 `poc/m0/s3-conformance` |
| Windows 上目录不可写时 ATTACH 挂起 | 本地 DATA_PATH 场景卡死 | PoC 只用 S3；挂载超时机制同样覆盖此情况 |
| 上游 PR [#581](https://github.com/morainedb/moraine/pull/581)、[#593](https://github.com/morainedb/moraine/pull/593)（S3 LIST 凭据被拒）未合并（#556–#560、#583 已合并） | 需维护本地补丁 | 本地修复都在 fork [robotslacker/moraine](https://github.com/robotslacker/moraine) 的 `main`（2026-12-07 起 moraine 只在该 fork 的独立克隆中维护，SlackerDB 仓库不再保存源码）；vendored 期间的记录见 `docs/moraine/UPSTREAM.md` |
| 上游测试 `cache::an_open_leaves_its_reads_resident_for_the_next` 偶发失败 | 与本方案无关，但会干扰回归判断 | 已知问题，不阻塞 PoC |
