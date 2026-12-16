# dbflink-sinker 集群测试结果（PVE，2026-12-16，部分完成）

按 [DBFLINK-SINKER-CLUSTER-TEST.md](DBFLINK-SINKER-CLUSTER-TEST.md) 执行，**测试没有跑完**：A 组 3/3 通过、B 组前 3 个通过，
B4 起失败，C 组和 D 组没有完成。原始结果见 [`poc/dbflink-sinker/results-pve/`](../poc/dbflink-sinker/results-pve/)。

## 环境与版本

| 项 | 值 |
| --- | --- |
| SlackerDB | `master` `78c3c74f`（含 `8105dc63 test: dbflink-sinker cluster test on the PVE environment`） |
| moraine 扩展 | `a00c87ed6c8c78fe1daf7d0524592a233bbdc7d6007ce6a84a23a3ca2af02c63`（文档要求；三节点一致） |
| 环境 | E24 的 8 台 PVE 虚拟机：n1–n3 集群（8 vCPU/32 GB）、n4 Flink 2.3.1（1 JM + 2 TM，16 slots）、silo、driver |
| 数据前缀 | `f2`（新的 catalog；`f1` 是 12-14 的 p0 扩展用 store format 16 写的，`a00c87ed` 只认到 14） |

环境上做了四处修正（都在测试机上）：

1. `/root/e24/moraine.duckdb_extension` 被 12-14 的测试换成了 `7e7ba92e…`（store format 16），按文档换回 `a00c87ed…`；
2. 因为 `f1` 已是不兼容的 format 16，按文档换用新前缀 **`f2`**（没有删除旧数据）；
3. 文档只保留它的 `config.yaml`，会丢掉 Flink 默认的 `env.java.opts.all`；Java 21 下 `flink run` 报
   `InaccessibleObjectException ... java.util`。已把默认的 add-opens 补回；
4. 节点 systemd 服务补了 `Environment=HOME=/root`（否则 DuckDB 找不到 `~/.duckdb` 下的 moraine 扩展）。

## 结果总表

吞吐按 `N ÷ 作业 duration` 计算（B 组包含故障和重启时间）。提交耗时是 `logs` 里 `committed … in N ms` 的中位数/最大值。

| 用例 | 行数 | 结果 | 耗时 (s) | 吞吐 (行/秒) | 提交 ms 中位/最大 | 重启 | verify |
| --- | --- | --- | --- | --- | --- | --- | --- |
| A1 append | 2000 万 | PASS | 94.5 | 211,593 | 2907 / 3690 | 0 | PASS |
| A2 sql-append | 2000 万 | PASS | 141.1 | 141,793 | 2862 / 7342 | 2 | PASS |
| A3 upsert（keys=1000） | 2000 万 | PASS | 21.1 | 947,867 | 1783 / 1817 | 0 | PASS |
| B1 杀 TaskManager | 3000 万 | PASS | 382.9 | 78,340 | 2632 / 5780 | 2 | PASS |
| B2 杀主节点 ×3 | 3000 万 | PASS | 811.4 | 36,972 | 4833 / 8853 | 6 | PASS |
| B3 杀成员节点 ×3 | 3000 万 | PASS | 835.3 | 35,915 | 5202 / 11235 | 4 | PASS |
| B4 计划内停主 ×2 | 3000 万 | **FAIL**（TIMEOUT，2 小时未结束） | 7564 | — | — | 多次 | FAIL |
| B5 随机杀节点（chaos） | 2 亿 | **无效**（没有注入故障，见下） | — | — | — | — | 未核对 |
| B5b 提交中途杀节点 | 3 亿 | **无效**（同上） | — | — | — | — | 未核对 |
| B6 savepoint 重启 | 3000 万 | 未完成（savepoint 已生成，未从它重启） | — | — | — | — | — |
| B6b savepoint 重启（缩容） | 3000 万 | 未完成（同上） | — | — | — | — | — |
| B7 upsert + chaos | 1 亿 | **无效**（没有注入故障） | — | — | — | — | 未核对 |
| B8 同时杀 TM 和主节点 | 3000 万 | **FAIL**（TIMEOUT，2.2 小时） | 7991 | — | — | 多次 | FAIL（状态表 682,000 / 30,000,000） |
| C1w1a | 5000 万 | **FAIL**（TIMEOUT，2 小时） | 7200 | — | — | 多次 | FAIL |
| C1w1b | 5000 万 | 中途取消（测试机停机排查） | — | — | — | — | — |
| C2–C6、D | — | 未运行 | — | — | — | — | — |

## 失败原因

**1. SILO 磁盘写满（02:29:56 起）**

SILO 根盘 192 GB，测试开始时空闲只有 125 GB（文档要求至少 150 GB）。到 02:29:56 节点日志开始出现

```
cannot reach the lease store: S3Exception: Storage backend has reached its minimum free drive threshold
(Service: S3, Status Code: 507)
```

现在 `df` 是 190 GB 已用 / 2.0 GB 空闲；`/data/silo` 下 `flink` 29 GB、`e24` 43 GB，其余是之前集群测试留下的数据。
507 让**租约写也失败**，节点频繁 `leaves term …: renewal overdue`，三个节点的整夜统计是 111 / 102 / 94 次，
term 涨到 362；作业因此反复重启、永远到不了 FINISHED。

B5/B5b/B7 的 chaos 注入脚本有一个 bug（`_chaos_<时间>.log` 被建成了目录，打开日志时抛 `IsADirectoryError`），
故障没注入、作业也没被清理，三个大作业（2 亿 + 3 亿 + 1 亿行）和 B8 一起在跑，这是把磁盘写满的直接原因。

**2. B4 在磁盘满之前就失败（00:13–02:19，第一条 507 在 02:29:56）**

B4 停主两次之后，Flink 作业每隔 1–3 分钟 `RESTARTING` 一次，持续 2 小时后 TIMEOUT；节点日志里只有
`renewal overdue`（看不到 507）。所以除磁盘满外，**集群在写入负载下/计划内换主后还存在租约续约超时的问题**，
需要研发定位（可能是 8 vCPU 节点上 `threads=8` 的 COPY 把租约线程挤住，也可能是 master 的租约续约路径问题）。
文档说租约默认 1/3/5 秒、换主约 6–10 秒；`ClusterConfig` 的注释建议对象存储忙时把四项租约参数一起调大，
可作为复测时的对照实验（例如 renew 2 s / demote 6 s / ttl 10 s / request 3 s）。

**3. 测试脚本的其它 bug（本次的 runner 在 driver 上）**

- `chaos_start` 把日志文件名当目录创建 → B5/B5b/B7 没有注入故障；
- savepoint 输出是 `file:/data/flink/savepoints/...`（单斜杠），解析只认 `file://` → B6/B6b 没恢复；
- 超时/异常的用例没有停掉 Flink 作业，留在 Flink 里反复重启，加速了磁盘写满和集群抖动。

## 结论

- **A 组（无故障正确性）3/3 PASS**：追加、Flink SQL 追加、upsert（keys=1000）三种写法核对全部通过。
- **B 组**：B1（杀 TaskManager）、B2（杀主节点）、B3（杀成员节点）在故障下仍然 `RESULT PASS`，
  作业重启和提交重试都在预期内（重启 2–6 次，提交最大 11.2 s）；B4 及以后没有通过/没有完成。
- **C 组、D 组没有结果**，吞吐/存储结论不能给出。
- 这次不能算通过：需要先解决磁盘空间和 B4 的租约续约问题，再补跑 B4–B8、C、D。

## 下一步

1. 给 SILO 腾出至少 150 GB（清理旧 bucket，例如 `e24` 43 GB，或扩容/加盘），保留 `flink/f2` 以便接着查；
2. 研发排查 `renewal overdue`（B4，磁盘满之前就出现）；同时可在节点配置里调大四项租约参数做对照；
3. 修 runner 的三处 bug（chaos 日志路径、savepoint 路径 `file:/`、失败时停作业）；
4. 重跑 B4–B8、C2–C6、D；A1–A3、B1–B3 的结果可沿用。

## 原始结果

- `poc/dbflink-sinker/results-pve/results/<用例>/`：`verify.txt`、`logs.txt`、`submit.txt`、`dur.json`、
  `role-before/after.txt`、`exceptions.json`、B6 的 `stop.txt`；`results.jsonl`、`run.log`、`suite.log`。
- 完整 Flink 日志在 n4 的 `/opt/flink-2.3.1/log`，节点日志在 n1–n3 的 `/opt/slackerdb/logs/node.log`，
  driver 的 `/root/flink-test` 还留着全部文件（含 `.tar.gz` 未提交的部分）。

## 研发复核（2026-12-16）

按 `poc/dbflink-sinker/results-pve/` 的原始数据逐项核对，结论有三处要修正或补充。

**1. exactly-once 在所有跑到终点的用例里都成立，没有发现 sinker 的缺陷。**

- A1–A3、B1–B3 的 verify 全部通过：行数、去重 id 数、各列之和、逐行内容、遗留暂存表、状态表都对得上。
- B8 虽然没跑完，但已提交的部分是一致的：目标表 682,000 行，去重 id 也是 682,000，与状态表记录的行数相同。
  也就是说已提交的 checkpoint 没有重复、没有丢失，只是没跑完。
- 所有重启都来自集群的瞬时错误：连接被拒、`metadata service … not reachable now`、`not the primary … retry shortly`、COPY 中途断连。
  这些都是设计里"写入端失败交给 Flink 从 checkpoint 恢复、提交端原地重试"的预期路径（设计稿 §7）。

**2. B4 的直接原因是建表失败，不是"写入负载下的租约续约超时"。**

- `B4/prepare.txt` 是一条 `metadata service of database [lake] is not reachable now` 异常，`ct.b4` 根本没建出来。
- `B4/role-before.txt` 显示 B4 开始时（B3 结束后约 11 秒）**没有主节点**：n1 `leaves term 35`，n2、n3 都是成员。
- runner 没检查 prepare 的结果就提交了作业，作业此后约 170 次重启，报的都是
  `Target table ct.b4 does not exist`，2 小时后超时。
- 这 2 小时里作业**一行也没写**，term 却从 35 涨到 254。所以这次换主风暴**不是 COPY 负载造成的**。
  "`threads=8` 的 COPY 挤住租约线程"这个推测不成立。
- 风暴在 B4 之前就开始了：B3 只杀成员，按理 term 不该变，但 term 从 24 涨到了 35。
- 它和 SILO 写满之间是什么关系还要看节点日志：要么是 SILO 在空间接近阈值前已经变慢，要么是另有原因。

**3. A2 期间有节点在没有注入故障时退出过。**

- 第一次跑 A2（23:11，后来重跑）重启了 4 次。
- 采用的那次 A2（23:35）也重启了 2 次，原因是 `Connection to 192.168.6.13:5432 refused`。这说明 n3 的进程在没有人杀它的情况下退出、被 systemd 拉起过。
- 要查原因，需要 n3 当时的 `journalctl -u slackerdb` 和 `node.log`。结果包里没有，还在测试机上的话请补交。

**4. 提交耗时在故障之后变长。**

- B1 的提交耗时中位数是 2.6 s。
- B2、B3 在换主之后升到 4.8–5.2 s，最大 11.2 s，而且一直没有回落，数据量并没有变。
- 第 2 轮请留意故障后的提交耗时是否回落。不回落的话，要看换主后新主节点的 catalog 缓存或 forward 路径。

**改动**（第 2 轮用）：

- `ClusterCheck prepare` / `verify` 遇到换主时自动等待重试，最多 5 分钟；
- 测试方案升到第 3 版：
  - 每个用例开始前检查集群稳定、只有一个作业在跑、SILO 有空间；
  - prepare 不成功不提交作业；
  - 超时必须 `flink cancel`；
  - 保留 Flink 的 `env.java.opts.all`，systemd 服务加 `HOME`；
  - 数据前缀用 `f3`；
  - 不论通过与否都交回节点的 journal。

第 2 轮只补跑 B4–B8、C、D。其中"集群自身反复换主"（第 2、3 条）属于 moraine/dbserver，和 sinker 无关，要单独排查。
如果第 2 轮在 SILO 空间充足的情况下仍然出现，就先停下测试，交回日志。

## 第 2 轮（2026-12-16，08:13–08:29，按 v3 在 B4 停止）

按第 3 版测试方案（`0efc4063`）补跑 B4–B8、C、D。环境：master `0efc4063`；数据前缀 **`f3`**；
moraine 扩展 `a00c87ed…`；SILO 根盘扩到 492 GB，开始时 300 GB 空闲。集群按文档依次启动
（n1 主、n2/n3 成员，term 1）。

**B4 开始前的检查（v3 第 4 节第 0 步）全部通过**：两次 `role` 间隔 30 秒都是 term 1（n1 主、n2/n3 成员）；
`flink list` 无运行作业；SILO 295 GB 空闲。`check prepare` 这次成功：
`prepared ct.b4 (append), state of sink.id b4 cleared`（第 1 轮 B4 的 prepare 失败没有复现，新 `ClusterCheck` 的换主重试生效）。
作业 `f4c23f361a8a8818b2ee0a9f059aef35` 提交后，按 B4 的步骤在 08:20:48、08:22:30 两次停主节点（n1、n2 各 30 秒）。

**第二次停主之后集群没有恢复，进入自持换主**：每次选出的主节点在 35–100 秒后报

```
[LEASE] node … cannot reach the lease store: ApiCallTimeoutException: Client execution did
not complete before the specified timeout configuration: 1000 millis
[LEASE] node … lost term N: renewal overdue
ERROR [CLUSTER] Halting the process: detaching term N took longer than 5000 ms
```

随后进程 halt、被 systemd 拉起、再选出下一任，6 分钟内 term 从 1 涨到 10；B4 作业反复重启。节点 journal 里
`ApiCallTimeoutException` 的次数 n1/n2/n3 是 **9 / 10 / 9**，halt 是 **3 / 2 / 1** 次。当时 SILO 还有
**295 GB 空闲**，不是磁盘问题。

按第 3 版"空间充足时仍出现自换主就停下测试、交回日志"的要求，在第 2 轮 B4 处停止：杀掉 runner
（`run_suite2.py`）、取消 B4 作业、停掉 n1–n3 的 `slackerdb` 冻结现场，收齐 node.log 和 journal（08:12 起）。

**结论**：第 2 轮在 B4 就停了，B4–B8、C、D 没有新结果；A1–A3、B1–B3 沿用第 1 轮。阻塞点不在 sinker：
是 moraine/dbserver 的租约续约在 SILO 上按 1 秒超时，一次超时就 `renewal overdue`，随后 detach 超过 5 秒又触发
halt，形成换主风暴。需要研发定位/调整租约超时（`ClusterConfig` 注释建议对象存储忙时把 renew/demote/ttl/request
四项一起调大；可用 2/6/10/3 秒做对照），之后从 B4 继续补跑。

现场（driver 的 `/root/flink-test` 也在）：`poc/dbflink-sinker/results-pve-round2/` 下有
`node-{11,12,13}.log`、`journal-{11,12,13}.log`、`round2-run.log`、`round2-start.txt`、`round2-stopped.txt`、
`results/B4/`（prepare、role-before、submit）。

## 第 3 轮（2026-12-16 08:35 开始，进行中：12:52 快照）

按测试方案第 3 版和 `94718118`（`test: dbflink-sinker cluster test round 3 with longer lease timings`）执行。
与第 2 轮相同（前缀 `f3`、扩展 `a00c87ed…`、SILO 295 GB 空闲），只把租约参数改为
**renew 2 s / demote 6 s / ttl 10 s / request 3 s**。本节是测试进行中的快照，后续用例跑完再补。

| 用例 | 结果 | 耗时 (s) | 重启 | 备注 |
| --- | --- | --- | --- | --- |
| B4 计划内停主 ×2 | **PASS** | 351.8 | 0 | 两次停主后恢复；63 次提交；verify PASS |
| B5 2 亿行、checkpoint 30 s、chaos 15 轮 | **FAIL** | 6000 超时取消 | 61 | 只提交 62,617,183 / 200,000,000 行；遗留 4 张暂存表；verify FAIL |
| B5b 3 亿行、checkpoint 60 s、chaos 10 轮 | **PASS** | 2464.8 | 11 | 43 次提交；verify PASS |
| B6 savepoint 重启 | **FAIL** | — | — | `flink stop --savepointPath` 报 `Could not stop with a savepoint`，没有取到 savepoint 路径 |
| B6b savepoint 重启（缩容） | **PASS** | 3414.7 | 0 | 219 次提交；verify PASS |
| B7 upsert 1 亿行、chaos 10 轮 | 进行中 | — | — | 12:11 开始；12:27:41 起持续 RUNNING，到 12:52 仍在跑 |
| B8、C（26 个运行）、D（90 分钟） | 未开始 | — | — | |

**B5 失败的原因仍是租约续约超时**：n1 的 journal（自 08:35）里有 **51 次**
`ApiCallTimeoutException ... 3000 millis`，node.log 里有 **30 次 `renewal overdue`** 和 **28 次
`Halting the process: detaching term … > 5000 ms`**；B5 期间 term 从 21 涨到 111，61 次重启多数来自换主
（chaos 只注入 15 次）。B5b 期间 11 次重启基本对应 chaos 的 10 次，之后 12:00 起再没有租约超时。
所以 2/6/10/3 秒的调整明显缓解但**没有根除**：B5 这种 2 亿行 + 30 秒 checkpoint + 随机杀节点的负载下，
SILO 的小对象请求仍会超过 3 秒，继而 `renewal overdue`、detach 超过 5 秒 halt、换主风暴。

按你的要求测试**没有停止**，继续跑 B7 → B8 → C → D；本快照的原始数据在
`poc/dbflink-sinker/results-pve-round3/`（`results/{B4,B5,B5b,B6,B6b,B7}`、`results.jsonl`、`round3-run.log`、
`chaos-*.log`、`round3-node-*.log`、`round3-journal-*.log`）。

### 第 3 轮快照的研发复核（2026-12-16）

**sinker：没有发现缺陷，exactly-once 在所有用例里都成立，包括失败的 B5。**

- **B5 的数据是一致的，只是没跑完**：
  - 目标表 62,617,183 行，去重 id 数相同，逐行内容与 id 全部一致；
  - 状态表记录的也是 62,617,183 行（36 个 checkpoint、144 张暂存表）；
  - 遗留的 4 张暂存表，正好是作业被取消时还没提交的那一个 checkpoint（4 个写入子任务各一张）。
    这是设计内的行为：同一个 sink.id 再启动时会清掉，或者按用户手册 20 章的清理语句手工删。
- **其他用例**：B4、B5b、B6b 全部 PASS。B6b 是从 savepoint 缩容（4→2）恢复的，也通过了。
- **B5b 单次提交 7–22 s 是合理的**：这个用例不限速、60 s 一个 checkpoint，每次提交约 700 万行（3 亿 ÷ 43），
  单次提交折合每秒 50–100 万行。B4 限速 10 万行/秒，每次只提交约 50 万行，所以只要 1.4 s。

**B6 失败与 sinker 无关**：

- `flink stop --savepointPath` 触发时作业正在重启，写入子任务不在运行，Flink 拒绝做 savepoint
  （`... is not being executed at the moment`）。
- 这段时间里 3 台节点的日志都没有换主，所以这次重启的原因还不清楚。
  请在 n4 上取作业 `6d828728879337ae5d889acf7dfacb8a` 的异常补交：
  ```bash
  curl -s http://localhost:8081/jobs/6d828728879337ae5d889acf7dfacb8a/exceptions
  ```
  JobManager 没重启过的话，这个作业的记录应该还在。
- 测试方案已补充：做 savepoint 前先确认作业在运行，并且重启后完成过一次 checkpoint；被拒绝就等 30 秒重试，最多 3 次。
  B6 要按新步骤重跑一次。

**租约超时：2/6/10/3 s 缓解了，但没有根除。根因在 SILO 一侧，不在节点上。**

- 3000 ms 的 `ApiCallTimeoutException` 在 3 台节点上**同时**出现，大约每分钟一次，成员节点也有。
  成员节点只读租约，所以慢的是 SILO 本身。
- **时间分布**：
  - 换主和 halt 按小时统计，08 点 27 次、09 点 104 次、10 点 43 次；
  - 超时从 08:53 一直持续到 10:24，B5 被取消后就停了；
  - chaos 注入在 09:16 就已经结束，超时和换主还又持续了 70 分钟；
  - 之后的 B5b 不限速、写得更多，却再没有超时。
- **初步判断**：B5 期间换主形成了自我维持的循环：
  1. 主节点续约超时后，卸任超过 5 s 触发 halt；
  2. Flink 随之重启，4 个写入子任务重连、清理遗留暂存表、重写上一个 checkpoint 之后的数据；
  3. 新主节点挂载时读 catalog；
  4. 这些请求都压在只有 4 vCPU 的 SILO 上，又让下一次续约变慢，回到第 1 步。

  B5 取消后循环断开，SILO 就恢复了。这只是推断，要确认还需要 SILO 一侧的数据。
- **剩下的用例请同时采集 silo（192.168.6.17）的 CPU**：测试方案 3.7 节的 `cpu` 函数已经把 silo 加进去了。
  如果方便，再加一份 `iostat -x 5`。
- **研发待办（moraine/dbserver，不影响 sinker）**：
  - 卸任时实例关闭超过 `demote_timeout_ms`（5 s）就会 halt 整个进程。日志显示服务本身 0.4 s 内就停了，
    剩下的时间卡在哪里需要单独查。这一步把一次租约丢失放大成了一次进程重启，也是上面那个循环里的一环。
  - **进展（2026-12-16）**：这个卡点光看代码定不下来，于是先加了诊断。
    - **查过的部分**：日志里的 `Server stopped.` 只说明网络协议服务停了。之后 `DBInstance.stop()` 还有几步：
      SQL 历史、组播通告、连接池（逐个关闭使用中的 DuckDB 连接）、回滚、停 REST 服务、关闭系统连接。
      本地单机测试中，即使有会话在执行长查询，降级 stop 也只要 15 ms。
      所以卡点应该在集群特有的步骤上：停 REST 服务、挂着 DuckLake 时回滚或关闭系统连接，或者在 S3 上等待。
    - **新增的诊断**：
      1. 降级时 stop 的每一步都记耗时，超过 500 ms 的一步立刻告警 `Stopping for demotion: <步骤> took N ms`；
         全部完成后汇总一行 `Stopped for demotion in N ms: …`。
      2. halt 前打印 `cluster-role` 线程，以及所有在 DuckDB 或连接池里的线程的栈（`Threads at halt …`）。
    - **请测试人员配合**：当前用例跑完后，换上新编译的 dbserver jar（`git pull` 后按 3.2、3.4 节重新编译、部署）。
      下次出现 `Halting the process: detaching term …` 时，把它前后的 node.log 交回，就能看出卡在哪一步。
