# dbflink-sinker 集群测试结果（PVE，2026-12-16 – 12-18，已完成）

按 [DBFLINK-SINKER-CLUSTER-TEST.md](DBFLINK-SINKER-CLUSTER-TEST.md) 执行，共 9 轮。下面先是总结，之后按时间顺序保留各轮的记录和研发复核。

## 总结（2026-12-18）

**结论**：dbflink-sinker 在 3 节点 moraine 集群、S3（SILO）上通过了正确性、故障切换和 exactly-once 测试。
最后一轮（第 9 轮，moraine 扩展 `5c99c6d7…`、租约 3 / 20 / 30 / 10 秒、默认自动维护）7 个用例全部 PASS，期间没有一次 `renewal overdue`。
在旧扩展 `a00c87ed…` 上，第 4 轮也是 10/10 PASS。

| 第 9 轮用例 | 内容 | 耗时 (s) | 结果 |
| --- | --- | --- | --- |
| tr2a | 追加 5000 万行，`--max-rows 500000` | 246.2 | PASS |
| tr3a / tr3b | 追加 5000 万行，checkpoint 10 秒 | 318.3 / 1447.2 | PASS |
| tb2 | 杀主节点 3 次（新主 29.8–32.5 秒上任） | 577.8 | PASS |
| tb5 | 随机杀节点 15 次，2 亿行 | 2767.5 | PASS |
| tb7 | upsert + 随机杀节点 10 次 | 3694.2 | PASS |
| tc5 | upsert 2000 万行、500 万个 key | 180.6（第 4 轮 4527.9） | PASS |

**测试中发现并处理的问题**：

| 问题 | 处理 |
| --- | --- |
| 第 3 轮两例各少 3–4 行：暂存表的内联数据在集群上读不出来，提交却记成成功 | sinker：暂存 schema 关闭内联、提交时核对行数（`df75454e`）。根因在上游：DuckLake 的 schema 版本缓存（duckdb/ducklake#2055、PR #2056，未合并）和 moraine 的内联登记版本（morainedb/moraine#667，#668、#669 已合并） |
| moraine 提交的另外两个缺陷 | morainedb/moraine#670、#671，#672、#673 已合并 |
| REST 读不了超过 100 MiB 的内联行 | duckdb/ducklake#2054（未处理）；sinker 的暂存表不内联，不受影响 |
| 空闲集群反复换主（第 5–8 轮）：自动合并写满 SILO 唯一的盘，写延迟到约 1 秒，主节点续约超时；失败的维护每 30 秒重来，中断的合并留下没提交的文件 | 租约时序改为 3 / 20 / 30 / 10 秒（第 9 轮验证）；手册第 17 章"租约时序""自动维护"已写明。上游 morainedb/moraine#686 |
| 第 1 轮 SILO 写满（507） | 方案里要求开始前至少 150 GB 空闲 |

**原始现场**：各轮交回的原始文件原来在 `poc/dbflink-sinker/results-pve*/`，测试结束后已从 master 删掉；
下文提到的这些路径都在提交 `f645a4d6` 里，例如 `git show f645a4d6:poc/dbflink-sinker/results-pve-round9/run9.log`，
或 `git checkout f645a4d6 -- poc/dbflink-sinker` 全部取回。

---

## 第 1 轮（2026-12-16，部分完成）

按方案执行，**测试没有跑完**：A 组 3/3 通过、B 组前 3 个通过，B4 起失败，C 组和 D 组没有完成。原始结果在 `poc/dbflink-sinker/results-pve/`（见上面"原始现场"）。

### 环境与版本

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

### 结果总表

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

### 失败原因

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

### 结论

- **A 组（无故障正确性）3/3 PASS**：追加、Flink SQL 追加、upsert（keys=1000）三种写法核对全部通过。
- **B 组**：B1（杀 TaskManager）、B2（杀主节点）、B3（杀成员节点）在故障下仍然 `RESULT PASS`，
  作业重启和提交重试都在预期内（重启 2–6 次，提交最大 11.2 s）；B4 及以后没有通过/没有完成。
- **C 组、D 组没有结果**，吞吐/存储结论不能给出。
- 这次不能算通过：需要先解决磁盘空间和 B4 的租约续约问题，再补跑 B4–B8、C、D。

### 下一步

1. 给 SILO 腾出至少 150 GB（清理旧 bucket，例如 `e24` 43 GB，或扩容/加盘），保留 `flink/f2` 以便接着查；
2. 研发排查 `renewal overdue`（B4，磁盘满之前就出现）；同时可在节点配置里调大四项租约参数做对照；
3. 修 runner 的三处 bug（chaos 日志路径、savepoint 路径 `file:/`、失败时停作业）；
4. 重跑 B4–B8、C2–C6、D；A1–A3、B1–B3 的结果可沿用。

### 原始结果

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

## 第 3 轮：主套件完成 + 补跑（截至 2026-12-17 09:17，补跑仍在进行）

（上面 12:52 的快照只到 B7；本节补上主套件余下用例和 00:55 起的补跑。原始数据替换为最新快照，在
`poc/dbflink-sinker/results-pve-round3/`。）

### 主套件（2026-12-16 08:35 – 2026-12-17 00:31）

| 用例 | 结果 | 耗时 (s) | 重启 | 备注 |
| --- | --- | --- | --- | --- |
| B4 | PASS | 351.8 | 0 | 63 次提交 |
| B5 | FAIL | 6000 超时 | 61 | 62,617,183 / 200,000,000 行；verify：遗留 4 张暂存表 |
| B5b | PASS | 2464.8 | 11 | 43 次提交 |
| B6 | FAIL | — | — | `flink stop --savepointPath`：`Could not stop with a savepoint`（研发复核：触发了正在重启的作业） |
| B6b | PASS | 3414.7 | 0 | 219 次提交 |
| B7 | FAIL | 3603.8 超时 | 11 | 22.2M / 100M；n12 从 12:24 起卡住 |
| B8 | PASS | 441.5 | 0 | 30 次提交 |
| C1w1a | PASS | 1972 | 0 | 196 commits |
| C1w1b | PASS | 670 | 0 | 67 commits |
| C1w2a | PASS | 2988 | 1 | 210 commits |
| C1w2b | PASS | 2603 | 0 | 217 commits |
| C1w4a | PASS | 1600 | 1 | 104 commits |
| C1w4b | PASS | 2217 | 1 | 103 commits |
| C1w8a | PASS | 665 | 0 | |
| C1w8b | PASS | 447 | 2 | 67 commits |
| C2r100000a / b | PASS | 2584 / 2895 | 0 | |
| C2r500000a | **FAIL** | 1536.6 | 1 | **49,999,997 行（少 3 行）**，见下 |
| C2r500000b | PASS | 1827 | 0 | |
| C2r1000000a / b | PASS | 2166 / 1634 | 0 | |
| C3cp10000a | **FAIL** | 2600.1 | 1 | **49,999,996 行（少 4 行）**，见下 |
| C3cp10000b | PASS | 984 | 1 | |
| C3cp30000a / b | PASS | 558 / 731 | 1 / 1 | |
| C3cp60000a / b | PASS | 469 / 526 | 0 | |
| C4a / C4b | PASS | 67.4 / 286.8 | 0 / 1 | upsert keys=1000 |
| C5a / C5b | **无效** | 1060.0 / 87.7 | 0 | **runner bug**：提交时漏了 `--keys 5000000`，按默认 1000 个 key 跑，verify 自然失败 |
| C6a / C6b | **未提交** | — | — | **runner bug**：n4 的 `env.sh` 没有 `URL1`，作业没有提交成功（`job None`） |
| D | PASS | 90 min | — | 见下 |

C1 的 8 个 PASS 中，C1w1a–C1w4b 及 C1w8a 是 n12 卡住期间（12:24–17:00）的数据，C1w8b 也在 17:00 换 n12 时
重启过 2 次；这些已清 `done` 标记重跑（见下）。

**D 的观察**（22:59:53–00:31:08，每 10 分钟一次）：f3 前缀总大小 141,511,508,281 →
（23:20 峰值 141,712,213,115）→ 141,427,730,148 字节，**净减约 83.8 MB**；C1 八张表
`ducklake_table_info.file_size_bytes` 合计 10,961,817,631 字节（约 10.96 GB）。每 10 分钟的维护查询记录在
`results/D/d-maint.log`；`target-size.txt` 因解析带 `|` 的表格写成了 0（正确值在 `c1-file-stats.txt` 里）。

### 补跑（2026-12-17 00:55:50 起，进行中）

补跑前：重启了 22:35 起卡住的 n13（重新加入 term 124）；n4 的 `env.sh` 补上
`URL1='jdbc:slackerdb://192.168.6.12:5432/lake?connectTimeout=5&socketTimeout=300'`（已验证 `SELECT 1` 通过）；
runner 的 C5 参数加上 `--keys 5000000`；C1 八个和重新失败的用例清 `done` 后按 `--only` 重跑。

| 用例 | 结果 | 耗时 (s) | 备注 |
| --- | --- | --- | --- |
| B6（重试） | **PASS** | 00:55:50→01:04:01 | 按新步骤的旧做法（sleep 60 后 stop）这次成功 |
| B7（重试） | **PASS** | 01:04:01→01:36:01 | 重启 6 次 |
| C1w1a | PASS | 2858.7 | 480 commits |
| C1w1b | **TIMEOUT** | 3602.9 | 394 commits，取消 |
| C1w2a | **TIMEOUT** | 3602.9 | 412 commits，取消 |
| C1w2b | **TIMEOUT** | 3603.0 | 401 commits，取消 |
| C1w4a | PASS | 3086.4 | 216 commits |
| C1w4b | PASS | 2963.0 | 211 commits |
| C1w8a | PASS | 2074.3 | 116 commits |
| C1w8b | PASS | 949.6 | 44 commits |
| C2r500000a（重试） | **TIMEOUT** | 3602.9 | 214 commits；没有完成，无法确认 3 行缺口是否复现 |
| C3cp10000a（重试） | 进行中 | — | 09:03:59 开始，09:05:07 起 RUNNING |
| C5a/b（带 `--keys 5000000`）、C6a/b（带 URL1） | 未开始 | — | |

### 本轮发现

1. **两例 exactly-once 不成立**：`C2r500000a` 目标表 49,999,997 行、`C3cp10000a` 49,999,996 行，各少 3 / 4 行；
   状态表记录 50,000,000、遗留暂存表 0、逐行内容与 id 一致（0 错）、min=1 / max=50000000。
   两例都出现过 `failed to commit [stg_… rows=…]` 并重启 1 次，是作业 FINISHED 后 verify 查出来的。
   两次重试（C2r500000a 已超时、C3cp10000a 在跑）暂未复现。证据：`results/C2r500000a/`、`C3cp10000a/`。
2. **节点卡住**：n12 自 12:24:23（`serves as a member of term 119`）起 4 小时无日志、进程在（16.8 GB）、5432 在监听；
   17:00 重启后恢复。n13 自 22:35:27（member term 123）起同样卡住，00:55 重启后恢复。两次都在 chaos 杀节点之后。
3. **租约续约超时（2/6/10/3 s）仍会在 B5 期间出现**：n1 journal 51 次 `ApiCallTimeoutException … 3000 millis`，
   node.log 30 次 `renewal overdue`、28 次 halt；B5 期间 term 21→111。12:00 之后到 09:17 为 0 次；
   01:21 起集群稳定在 term 128（n13 主，n11/n12 成员）。
4. **C 组提交慢、耗时长**：抽查 C1w1b 的 394 次提交，中位 5.77 s、最大 14.2 s，每次约 12 万行，
   50M 行要 35–60+ 分钟，三次 C1 重跑和 C2r500000a 撞上 1 小时上限被判 TIMEOUT；
   同一配置前后两次可从 670 s 到 3600 s 超时。C1w1b 日志累计提交行数 95.4M（应为 50M），有重启后重放重复提交记录。
5. 研发在 `64793730` 加了降级 stop 的分步计时与 halt 前线程栈诊断，按复核要求**等当前补跑结束后**换新编译的 dbserver jar；
   测试方案 `cpu` 函数已把 SILO（192.168.6.17）加进采样，这一轮的 CPU 日志还没有它，之后要补。此外按复核建议还要加 `iostat -x 5`。

## 第 3 轮完整结果的研发复核（2026-12-17）

**结论**：主套件回答了故障恢复和 exactly-once 的问题（B4、B5b、B6 重试、B6b、B7 重试、B8 都通过，B5、B7 首次失败是超时，已提交的数据一致），C 组吞吐数据也够了。剩下要处理的只有两例缺行，C5、C6 也还没有有效结果。第 4 轮只跑这些，见测试方案"第 4 轮"。

### 两例缺行：原因与修复

`C2r500000a` 少 3 行，`C3cp10000a` 少 4 行。证据（`results/C3cp10000a/`；`results/C2r500000a/` 里的 verify 已被重试覆盖，日志还在）：

1. 两例都只在第 1 或第 2 个 checkpoint 提交失败过一次：`ERROR: IO Error: Cannot open file "ducklake_inlined_data_<表 id>_<版本>"`，作业重启 1 次。
2. 重启后同一个 checkpoint 重放，"committed 4 staging table(s), 458455 rows"，这个行数是 committable 里记的，不是实际插入的。
3. 状态表记了 50,000,000 行，目标表少 3、4 行，没有重复、没有错行。缺的行数约等于每张暂存表 1 行。

根因后来已在本机复现并查明（2026-12-16）：DuckLake 进程内的结构版本目录缓存被污染，与刷写维护无关，见
[DUCKLAKE-INLINE-CACHE-BUG.md](DUCKLAKE-INLINE-CACHE-BUG.md)。下面是当时的解释。

解释：写入子任务分批 `COPY` 进暂存表；checkpoint 前最后一批很小时，DuckLake 把这几行"内联"在 catalog 里（`ducklake_inlined_data_*`），不写 Parquet。这部分在第一次提交时读不出来，重放时暂存表只剩 Parquet 里的行，提交照常成功。根因在 DuckLake / moraine 的内联数据（可能与每 10 分钟的 `FLUSH_INLINED_DATA` 维护同时发生）；`RESTAPI-POC-PLAN.md` §5.3 记录过内联数据的另一个问题。

sinker 这边的两处修复：

- **提交时核对行数**：追加时每条 `INSERT ... SELECT` 的影响行数必须等于 committable 的行数；upsert 先统计暂存表行数。不一致就抛 `Row count mismatch`，事务回滚，作业失败并从 checkpoint 重放，状态表不会记下缺行的暂存表。即使数据库再读丢数据，也不会悄悄少行。
- **暂存 schema 关闭数据内联**：DuckLake 上写入端和提交者首次连接时执行 `ducklake_set_option(<catalog>, 'data_inlining_row_limit', 0, schema => '__dbflink')`（已经是 0 就不做）。暂存表和状态表的数据全部写成 Parquet，不再碰内联数据；目标表和其他 schema 不受影响。

本地单机和 DuckLake 下的测试：行数不符时回滚、目标表和状态表都不变、暂存表保留；关闭内联后暂存 schema 里 1 行的插入也写成数据文件，目标表仍按默认内联；sinker 全部 36 个测试通过。

### 其他

- **C 组耗时**：每次提交中位 5.8 s、约 12 万行，50M 行要 35–60+ 分钟。这是吞吐数据，不是缺陷，不再重跑。P4 零拷贝要不要做，等第 4 轮结束后按这些数据决定。
- **C1w1b 日志累计 95.4M 行**：`logs` 按 sink.id 从 taskexecutor 日志里取行，补跑沿用了主套件的表名和 sink.id，两次运行的提交记录都被算进来了。以 verify 为准；第 4 轮每次用新名字。
- **节点卡住**（n12 12:24 起、n13 22:35 起，都在 chaos 杀节点后）：没有线程栈无法定位。第 4 轮遇到时先 `jstack` 再重启。
- **C5、C6 无效**是 runner 问题（漏参数、`env.sh` 缺 `URL1`），第 4 轮补跑。
- **D**：90 分钟内前缀总大小净减约 84 MB；`target-size.txt` 为 0 是解析问题，以 `c1-file-stats.txt` 为准。

## 第 4 轮（2026-12-17 09:44 起，进行中；12:51 快照）

按第 4 版测试方案执行（sinker 修复 `df75454e: never commit staged rows that cannot be read back`，带
`64793730` 的降级诊断）。环境沿用第 3 轮：前缀 `f3`、租约 2/6/10/3。driver 编译 `df75454e`，
dbserver jar 逐台换到 n11–n13 并重启；sinker jar 换到 n4 的 `/opt/flink-test` 和 `/opt/flink-2.3.1/lib`，
重新编译 `cluster-test.jar`。之后上游只有一笔无关的 `46238185` bundle 清理。

**部署时发现并解决的问题**：重启 Flink 后，一个 **12-15 22:57 启动的旧 TaskManager（PID 259600）** 还在
（`stop-cluster.sh` 没停掉它），R2a 两次都跑在旧 sinker 上（没有 `disableInlining`）→ 轮询 3 分钟仍查不到
`data_inlining_row_limit | 0 | SCHEMA | __dbflink`，按文档停止。手工 `CALL ducklake_set_option(...)` 能成功、
也能查到该行，确认 SQL 没问题。随后杀掉所有 JM/TM 干净启动（**2 TM / 16 slots**），并先把该 option 设成
**100** 作标记：重新启动后 sinker 自己把它改回 **0**，检查通过。

### 结果（到 12:51）

| 用例 | 结果 | 耗时 | commits | inlined 日志行 |
| --- | --- | --- | --- | --- |
| R2a（50M，`--max-rows 500000`） | **PASS** | 3130.5 s（52.2 min） | 105 | 0 |
| R2b（同上） | **PASS** | 3838.0 s（64.0 min） | 100 | 0 |
| R2c | 12:48:21 起运行中 | — | — | — |
| R3a/b/c、C5a/b、C6a/b | 未开始 | — | — | — |

R2a、R2b 的 `verify` 全项通过（50,000,000 行、去重 id 相同、各列和、逐行内容、0 出错行、无遗留暂存表、状态表
50,000,000）；`logs` 里 `ducklake_inlined_data` 计数 **0**。R2b 期间 11:17:31 有一次 RESTARTING→RUNNING（n13 卡住）。

### 节点又卡住（这次有 jstack）

- **n11**：09:38 重启后停在 term 128（n12 已是 term 129 主），`node.log` 不再更新；09:42–09:43 先取了
  3 份 jstack（`jstack-n11-*.txt`），重启后加入 term 129。
- **n13**：11:17:30 最后一条日志是 `Finish COPY transaction failed ... Failed to send DuckLake REST request
  "POST /v1/lake/transactions/commit" ... Failed to read connection`，之后 1.5 小时无日志。R2c 的 precheck 在
  11:56:57 失败，runner ABORT 停止（R2c 已 prepare 的目录为空）。12:47 先取 3 份 jstack
  （`jstack-n13-*.txt`，每份约 61 KB）再重启，加入 term 130（n11 主、n12/n13 成员）；12:48:21 续跑，
  R2a/R2b 跳过，R2c 开始（suite PID 596352）。

### 本轮 runner

`run_suite4.py`：只跑 R2×3、R3×3、C5×2、C6×2，不开 chaos，超时 **2 小时**；每个用例用 `cpu`（含 SILO
192.168.6.17）和 SILO 上 `iostat -x 5` 采样（已装 sysstat）；每例记录 `logs | grep -c ducklake_inlined_data`
（应为 0）；出现 `Row count mismatch` 就 cancel、保留暂存表、收证据后停止。原始数据（含两次 abort 的日志、
jstack、node/journals）在 `poc/dbflink-sinker/results-pve-round4/`。

## 第 4 轮 12:51 快照的研发复核（2026-12-17）

**缺行修复**：R2a、R2b 都通过，`ducklake_inlined_data` 计数 0，暂存 schema 的内联已由 sinker 自己关掉（先手工设 100 作标记，sinker 改回 0）。R2b 中途换主重启 1 次，verify 仍全部通过。第 3 轮的缺行发生在 C2r500000a、C3cp10000a 两例里，R2c、R3×3 跑完再下结论。

**"节点卡住"不是卡住，是检查方法错了**（测试方案的 `role` 是研发写的，责任在研发）：

- 按设计（`ClusterNode` 类说明、`RestRelay`），成员**不会因为换主而重新加入**。它经本机 REST 中转挂载主节点的 catalog，换主后中转自动连到新主，成员实例照常工作，不再写新日志。所以成员 node.log 的最后一条一直是 `serves as a member of term <旧值>`。
- 时间线吻合：n11 09:38 加入 term 128，09:40 n12 赢得 term 129，n11 一直显示 128；n13 09:40 加入 term 129，11:17 n11 赢得 term 130，n13 一直显示 129。第 3 轮的 n12（term 119）、n13（term 123）也是同样的情形。
- n13 的 3 份 jstack（12:47，那时已"卡住" 1.5 小时）：没有线程阻塞，`pg-biz` 工作线程空闲，租约线程照常运行（CPU 9.2 s）。R2b 在 11:17 换主之后继续写了 34 分钟，verify 通过（作业 URL 带 `loadBalanceHosts`，连接会分到三台）。
- runner 的 precheck 要求 "3 台 term 相同"，所以 R2c 在 11:56 被误判 ABORT。

测试方案已改：用 n4 上新的 `alive`（经每台节点各自查一次 `ducklake_snapshots`，3 台都返回快照号才算可用）代替"term 相同"；只有 `alive` 连续 2 分钟报错才算卡住、才取 jstack。runner 的 precheck 也请照此改。

**降级超时的卡点找到了**：n12 11:17:25 `renewal overdue`，5 秒后 halt。halt 前打印的线程栈（`64793730` 的诊断）显示 `cluster-role` 停在 `DBInstance.stop` → `ducklake_rest_stop`，即**停主节点的 REST 服务**这一步超过 5 秒。同一时刻成员 n13 有一个 COPY 正经 REST 提交（`POST /v1/lake/transactions/commit`，随后报 `Failed to read connection`）。halt 后 n12 4 秒内重启、7 秒内重新加入 term 130，作业重启 1 次后继续，没有丢数据，属于设计上的兜底，不阻塞本轮测试。

更正与确认（2026-12-17）：`ducklake_rest_stop` 和 REST 服务是 **DuckLake 自带的**（moraine 打包的 DuckLake 固定在 `32721f5b`），不是 moraine 扩展的代码。它等进行中的请求做完再返回，是有意的优雅停止（已接受的请求照常完成、不在提交中途打断），**不是缺陷**；缺的是限定等待时间的办法。原因已在源码中确认并在本地复现：

- `DuckLakeRESTServer::Stop()` 先 `server->stop()` 关监听端口，再 join 监听线程；监听线程退出前 `task_queue->shutdown()` 要 join 所有 httplib 工作线程，工作线程会先做完**正在处理和已排队的请求**。所以只要有请求在处理（这次是成员经 REST 的提交，在等 SILO），停止就一直等到它返回。上游 main（`352896b`）相同。
- 本地复现（moraine 构建的 DuckDB + DuckLake，本机 DuckLake 目录）：一个提交请求在处理中时，`ducklake_rest_stop` 用了 **9.7 秒**，等那个请求做完才返回，而且那个请求在停止之后仍返回了 `200`；没有请求时 0.002 秒，只有空闲的 keep-alive 连接时 0.11 秒。
- 处理：作为**需求**向上游 DuckLake 提：`ducklake_rest_stop` 增加可选的 `timeout` 参数，默认行为不变；超时后中断仍在处理的请求、拒绝排队的请求再返回。上游支持后，slackerdb 降级时以小于 `demote_timeout_ms` 的 timeout 调用。在此之前维持现状：超时由 halt 兜底，本轮 7 秒内恢复、未丢数据。

**其他**：

- 旧 TaskManager 残留（`stop-cluster.sh` 没停掉）导致 R2a 前两次跑在旧 jar 上，测试人员的处理正确；测试方案第 1 步已加 `pkill` 和 `jps` 确认。
- 续约超时（SILO 慢）在第 4 轮仍出现了 1 次（11:17）。

## 第 3 轮缺行的根因（2026-12-17 查明）

第 3 轮 `C2r500000a`、`C3cp10000a` 各少 3、4 行，起因是 `Cannot open file "ducklake_inlined_data_*"`。根因已查明，是 moraine 和 DuckLake 两处缺陷叠加，**不是 sinker 的问题**：

1. **moraine：并发提交后，内联表登记的 schema 版本不对**（morainedb/moraine#667 的第 2 个原因）。moraine 把同时到达的提交合并成一批时，会给提交重新编 schema 版本号，但新表的内联数据表仍登记在事务开始时算出的版本上。几张同时创建的表因此登记在一个它们都没有变更过的版本上。
2. **DuckLake：按"表没变更过的版本"读表时，缓存了错误的 catalog**（duckdb/ducklake#2055）。这份缓存里缺了之后新建的表，同一进程里此后按这个版本找表都找不到：
   - 直接挂载（主节点）：把内联表当成文件打开，报 `Cannot open file`；
   - 经 REST（成员）：扫描接口跳过这批内联行，**少行且不报错**；
   - 刷新内联数据：报 `failed to find table entry for given schema version`。

sinker 每次 checkpoint 时各写入子任务同时建暂存表，正好触发：第一次提交报错；作业重启后重放，暂存表尾部的内联行被跳过，状态表却按 committable 记了全数。数据其实已经写入，新进程能读到。

**本地复现**（moraine v0.11.0 和本地开发版，本机目录作 catalog，不需要 S3）：

- 4 个连接同时 `CREATE TABLE`，100 张新表里 42–46 张在建表的连接上读不了；2 个连接也会出现（120 张里 5 张）。同样的程序在 DuckLake 本地元数据文件上 0 张，暂存 schema 关闭内联后也是 0 张。
- 坏表实际在 schema_version 4 提交，读时却找 `ducklake_inlined_data_4_1`（版本 1 是事务开始时的版本）。
- 静默少行在 #667 里由"提交端在 REST 成员上"的场景复现（10 轮里 3 轮），本地未单独复现。

**修复状态**（截至 2026-12-17）：

| 问题 | 修复 | 状态 |
|---|---|---|
| DuckLake 缓存错误的 catalog | duckdb/ducklake#2056 | 未合并 |
| 同上，移植进 moraine（补丁 `0018-fix-read-a-table-at-an-unchanged-schema-version`） | morainedb/moraine#668 | 未合并；PR 里的并发测试修复后 10 轮全过 |
| moraine 内联表登记的版本（#667 第 2 个原因） | morainedb/moraine#669 | 未合并；与 #668 互相独立，PR 里单独用它跑同一并发测试也是 10 轮全过 |

**对本测试的结论**：sinker 的修复（`df75454e`：暂存 schema 关闭内联，提交时核对行数）完全避开了这个问题，第 4 轮 R2a、R2b 已验证；即使再出现读不全，行数核对也会让提交失败而不是静默缺行。sinker 不需要再改。其他依赖内联、会并发建表的写入方式（如 dbsyncer），要等上面的修复进入部署的 moraine。

## 第 4 轮完成（2026-12-18 00:02）——10/10 PASS

主套件第 4 轮按第 4 版方案（含 `145aadd3` 的 `alive` 修订）全部跑完：**10 个用例全部 `RESULT PASS`**，
`ducklake_inlined_data` 日志计数全部为 0，没有 `Row count mismatch`，没有 ABORT。

| 用例 | 结果 | 耗时 (s) | commits | restarts | inlined 日志行 |
| --- | --- | --- | --- | --- | --- |
| R2a | PASS | 3130.5 | 105 | 0 | 0 |
| R2b | PASS | 3838.0 | 100 | 1 | 0 |
| R2c | PASS | 4381.7 | 110 | 0 | 0 |
| R3a | PASS | 3862.5 | 112 | 0 | 0 |
| R3b | PASS | 5206.3 | 112 | 0 | 0 |
| R3c | PASS | 5483.6 | 111 | 0 | 0 |
| C5a | PASS | 4527.9 | 112 | 0 | 0 |
| C5b | PASS | 5019.8 | 111 | 0 | 0 |
| C6a | PASS | 5609.1 | 111 | 0 | 0 |
| C6b | PASS | 5617.9 | 110 | 0 | 0 |

- R2 ×3（第 3 轮发生缺行的 `--max-rows 500000` 写法）与 R3 ×3（`--checkpoint 10000` 写法）全部通过：
  6 × 5000 万 = 3 亿行，verify 全项（行数、去重 id、各列和、逐行内容、无遗留暂存表、状态表）通过。
- C5 ×2（upsert 2000 万，`--keys 5000000`）通过：第 3 轮 C5 的失败只是 runner 漏参数；修正后有效结果在这里。
- C6 ×2（50M，走只连 n12 的 `URL1`）通过。
- `data_inlining_row_limit | 0 | SCHEMA | __dbflink` 由 sinker 自己设上（先设 100 当标记，新作业启动后变成 0）。
- R2b 有 1 次重启（11:17 的续约超时→halt→重启，见研发复核）；其余 restart 0。
- 14:02:47 watcher 在 R2c 完成后换上 `alive` 版 precheck 的 runner（PID 620542），R3a→C6b 全部用它跑完；
  `alive` 每次三次查询都返回快照号，期间没有误判、没有 ABORT。
- 数据：`poc/dbflink-sinker/results-pve-round4/`（`results4/` 10 个用例，含 `verify.txt / logs.txt / dur.json /
  exceptions.json / inlined-count.txt / cpu.log / iostat.log`、`results4.jsonl`、`run4.log`、`watcher4.log`、
  `round4-node-*.log`、`round4-journal-*.log`、`jstack-n11-*.txt`、`jstack-n13-*.txt`）。
- 备注：`journalctl -u slackerdb` 的条目到 11:17:30 为止（之后的条目 journald 没再保留），`node.log` 完整
  （每台约 230–275 KB）。第 4 轮总耗时约 14.2 小时（09:44–00:02，其中 R2a 的两次旧 TM 误跑与排查约 8 分钟）。

## 第 5 轮：换修复扩展时被 store format 阻塞（2026-12-18 00:30）

按第 5 版方案（`d1e616fd`）换用修复了内联缺陷的 moraine 扩展（`/root/moraine_fix`，zip sha256 `076b3784…`，
解压后 `6766d3108d180e4128424cfd4302777562da4b922ec3bf39b47bc9243f401eaf`）。
三台停掉、旧扩展备份为 `moraine.duckdb_extension.round4`、换新扩展（三台 sha 都是 `6766d310…`）后启动 n1，attach f3 失败：

```
Attaching term 147 failed; giving the term up.
Caused by: java.sql.SQLException: IO Error: Failed to attach DuckLake MetaData "__ducklake_metadata_lake"
at path + "moraine:s3://flink/f3/lake"migration required: store format 14 predates this binary's minimum (16);
migrate it up with Catalog::migrate ... Its SQL surface is moraine_migrate:
SELECT * FROM moraine_migrate('s3://flink/f3/lake')
```

f3 的 store 是第 4 轮的 `a00c87ed…` 写的 **format 14**，新扩展最低要 **16**；v5 文档没提需要迁移。
按 v5 第 4 步“出问题时换回旧扩展”回退了：恢复 `.round4`（三台 `a00c87ed…`），n1 主、n2/n3 成员（term 151），
`alive` 三台都是快照号 41677。**第 5 轮尚未跑任何用例**，等研发确认：用 `moraine_migrate` 迁 f3（迁后旧扩展读不了）、
或第 5 轮用新前缀 f4、或给能读 format 14 的扩展。证据：`poc/dbflink-sinker/results-pve-round5/blocker.txt`。

**研发结论（2026-12-18）**：第 5 轮改用新前缀 `f4`，`f3` 不迁移（迁移后第 4 轮的扩展打不开 `f3`，回退就没有退路了）。
原因是测试文档第 5 版漏写了一点：第 4 轮的扩展 `a00c87ed…` 早于 moraine v0.11.0，而修复扩展基于 v0.11.0，它要求 store format 至少是 16
（与第 1 轮 `f1` → `f2` 是同一类问题）。所以第 5 轮与第 4 轮的对比也包含 v0.11.0 本身的改动。测试文档第 6 版的第 5 轮已改：
换扩展时把 `node.conf` 与 `env.sh` 的前缀改成 `f4`，回退时连前缀一起换回 `f3`。

## 第 5 轮（f4 + 修复扩展）进行中：mr2a/mr2b/mr3a 通过，随后租约超时换主风暴，mr3b 前中止（2026-12-18 02:03）

按第 6 版方案（`c518686d`）执行：三台停机后换修复扩展 `6766d3108d180e4128424cfd4302777562da4b922ec3bf39b47bc9243f401eaf`，
`node.conf` 的 `f3` → `f4`（ducklake_meta、ducklake_path 各一处；备份 `node.conf.round4`），`env.sh` 的 `P=f4`；
**f3 未迁移、未动**；jar、Flink、租约参数不变。n1 主、n2/n3 成员（term 1），`alive` 三台都是快照号 0（新的 f4 catalog）。
00:44:18 启动 runner，第一个作业后检查通过：`data_inlining_row_limit | 0 | SCHEMA | __dbflink`。

| 用例 | 结果 | 耗时 (s) | commits | restarts | commit retries | failed to find entry |
| --- | --- | --- | --- | --- | --- | --- |
| mr2a | **PASS** | 257.7 | 26 | 0 | 0 | 0 |
| mr2b | **PASS** | 1323.9 | 28 | **15** | **4** | 0 |
| mr3a | **PASS** | 2482.3 | 26 | **25** | **17** | 0 |
| mr3b | 未跑：02:03:23 precheck 失败 | — | — | — | — | — |
| mb2、mb5、mb7、mc5 | 未跑 | — | — | — | — | — |

三个用例的 verify 全项通过，`ducklake_inlined_data` 和 `failed to find table entry` 计数都是 0。

**随后集群进入持续的租约超时换主循环**（00:44–09:36 的三台节点日志）：

| 节点 | `renewal overdue` | `Halting the process` | journal `ApiCallTimeoutException` |
| --- | --- | --- | --- |
| n1 | 171 | 132 | 212 |
| n2 | 159 | 122 | 193 |
| n3 | 158 | 124 | 194 |

- term 从 1 涨到 **401**（09:25）；09:25:46 n13 还 `leaves term 401`（`Server stopped`），**到 09:26 仍在换主**；
  09:24–09:25 三台都有重启并重新加入的记录。09:26 时 `alive` 还能返回 1326 ×3，但集群不可用。
- 与第 4 轮（旧扩展、f3）对比：第 4 轮 R2b 只重启 1 次、commit retry 1，R3 三个 0 重启/0 重试；这一轮 mr2b 15 次重启/4 次重试，
  mr3a 25 次/17 次，**明显变多**。三个用例本身 verify 仍 PASS、没有缺行，但换主风暴使 mr3b 的 precheck 失败。
- 02:03:23：mr3b 的 precheck 报 `cluster not available: need 1 primary (largest term) and alive()=3 snapshot numbers,
  twice 30s apart`，runner 写 ABORT 停止（02:03:24 `ROUND5 DONE`）；之后到 09:26 没有进行任何用例，节点未被人为重启。

现场在 `poc/dbflink-sinker/results-pve-round5/`：`results5/{mr2a,mr2b,mr3a,mr3b}`、`results5.jsonl`、`run5.log`、
`round5-node-{11,12,13}.log`（到 09:36）、`round5-journal-{11,12,13}.log`（自 00:40）、`round5-start.txt`、`blocker.txt`。

## 第 6 轮：腾出 304 GB 后空闲观察 5 分钟仍失败，按文档停下（2026-12-18 10:28–10:34）

按第 7 版方案（`6d435123`）做了第 0–2 步，第 2 步判定不满足，按文档停止；**第 3–5 步没有做**
（对照 x2a、新构建 5c99c6d7…、sr2a/sr3a/sr3b/sb2/sb5/sb7/sc5 都没开始）。

**第 0 步**：确认无作业（`jobs: []`）、runner 已停；n1–n3 `systemctl stop slackerdb`（systemd 状态 failed，进程已退）。
SILO 上启动整轮 iostat `nohup iostat -t -x 5 > /root/iostat-round6.log`（10:17:21 起）。
`silo-du-before.txt`：`df` 492G 总 / 486G 已用 / **5.1G 空闲（99%）**；f1 4,597,100,669；f2 25,402,387,672；
f3 194,164,890,481；**f4 152,153,387,410**（比第 5 轮 1.5 亿行的数据量大得多，说明空闲时有东西在不停写）。

**第 1 步（负责人腾空间）**：处理后 `df` 792G 总 / 488G 已用 / **304G 空闲（62%）**，f1–f4 都在、未迁移未删
（`silo-du-after.txt`）；≥150 GB 要求满足。

**第 2 步（第 5 轮扩展 6766d310… + f4，无作业）**：10:28:03 T0；node.conf 两处 f4、env P=f4、三台扩展 6766d310…；
先起 n1（term 433 主），再 n2/n3；`alive` 三台都是 1326。

| 时间 | f4 字节（`idle-f4-size.txt`） |
| --- | --- |
| 10:28:10 | 152,762,678,577 |
| 10:33:11 | **155,812,739,818**（5 分钟 +3.05 GB） |

- `idle-lease.txt`（journal since T0）：n11 **4 overdue / 2 halts**，n12 **6 / 3**，n13 **6 / 3**。
- `role`：T0 时 n13 主 term 433（n11 433、n12 432）→ 10:34 变成 n13 主 term 441（n11 441、n12 440）：5 分钟 8 个 term。
- SILO iostat（10:28–10:34，dm-0）平均 %util 25–46%，**每分钟最高约 100%**；w/s 18–36、wkB/s 7–23 MB/s —— 没有作业时
  SILO 一直很忙。
- **判定不满足**（有 `renewal overdue`、f4 持续变大）→ 按文档在第 2 步停下并把三台停掉（10:34），没有重启去“救”；
  未做第 3 步对照 x2a，也未换新构建、未跑第 5 步用例。
- 这说明空闲换主风暴**不是磁盘满造成的**（腾到 304 GB 空闲后 5 分钟仍然换主、写大 f4），第 5 轮复盘的“磁盘满导致”
  不成立/不完整，需要研发进一步看。

现场在 `poc/dbflink-sinker/results-pve-round6/`：`silo-du-before.txt`、`silo-du-after.txt`、`idle-start.txt`、
`idle-f4-size.txt`、`idle-lease.txt`、`iostat-round6.log`（10:17–10:34）、`round6-idle-journal-{11,12,13}.log`
（since T0）、`round6-node-{11,12,13}.log`、`round6-start.txt`、`round6-stop.txt`、`idle-obs.log`。

## 第 7 轮：关掉自动维护后空闲 30 分钟稳定 —— 确认换主风暴由自动维护引起（2026-12-18 10:48–11:18）

按第 8 版方案（`ddf16949`）只做观察。环境：第 5 轮扩展 `6766d3108d180e41`、前缀 `f4`，三台停机状态起步。

**第 1 步 f4 空间分布**（`round7/f4-breakdown.txt`）：`data` 155,687,653,962 B、`lake` 124,750,283 B、`lake_sys` 361,174 B、
`lake.lease.json` 3,163 B；`objects: 92001`。data 下最大的是 `ct/mr3a` 121,285,331,790、`ct/mr2b` 25,234,305,824、
`ct/mr2a` 1,967,801,216，另有大量 44–68 MB 的 `__dbflink/stg_mr*` 遗留暂存表文件。

**第 2 步 关维护 + 空闲 30 分钟**：三台 node.conf 追加 `lake.moraine.maintenance=false`（备份 `node.conf.round6`）；
按 n1 → n2/n3 启动（10:47，n1 主 term 442，三台 alive=1326）。10:47 的启动日志里**没有新的 `moraine attach options` 行**
（此前 10:30/10:33 的行都带 META_MAINTENANCE；改配置后不再出现）。T0=10:48:19。

| 时间 | f4 字节（`idle-f4-size.txt`） |
| --- | --- |
| 10:48:38 | 155,812,450,068 |
| 10:53:39 | 155,812,450,069 |
| 10:58:40 | 155,812,429,207 |
| 11:03:41 ~ 11:18:44（4 次） | 155,812,429,207（不变） |

- `idle-lease.txt`：三台 `renewal overdue` / `Halting the process` 都是 **0 / 0**。
- `idle-role.txt`：30 分钟里一直是 n1 primary term 442（n2、n3 member 442），没有换主。
- **判定：确认是自动维护引起的换主风暴**（关掉 routine maintenance 后空闲集群稳定、f4 不变）。

**第 3 步 维护记录和活文件**（n4 查主 n11）：

- `maint-status.txt`：最近 100 条（时间 02:10:00–02:16:24），**55 ran / 36 skipped / 9 failed**，失败的 9 条全是
  `merge_adjacent_files`：`HTTP Error: HTTP PUT error uploading ... HTTP 507 Insufficient Storage`（磁盘满时）。
  另有 `flush_inlined_data | ran | completed 6 table batches` 等记录。
- `live-files.txt`（catalog 里登记）：mr2a 104 files / 1,359,074,479 B，mr2b 112 / 1,354,936,408，mr3a 104 / 1,353,000,355，
  ckpt_mr2a/b、ckpt_mr3a 各 26–28 files（约 25 KB）；**合计约 4.07 GB**。
- `snapshots.txt`：`count(*)=1`，`max(snapshot_id)=1326`。
- 对比：`data` 155.69 GB − 活文件约 4.07 GB → **约 151.6 GB 是没人引用的遗留文件**（中断的维护写下的）。

**第 4 步 收尾**：三台 `slackerdb` 已停；`lake.moraine.maintenance=false` **保留**在 node.conf；SILO 的 iostat 已停；
未删任何 f4 文件、未做任何手工维护。本轮**没有跑用例**。

现场在 `poc/dbflink-sinker/results-pve-round7/round7/`：`f4-breakdown.txt`、`idle-start.txt`、`idle-f4-size.txt`、
`idle-lease.txt`、`idle-role.txt`、`maint-status.txt`、`live-files.txt`、`snapshots.txt`、`iostat-round7.log`、
`journal-{11,12,13}.log`、`node-{11,12,13}.log`、`queries.txt`、`idle-obs.log`。

## 第 8 轮：限合并量 10 文件 + 合并后的构建 5c99c6d7 仍失败 —— sr2a PASS，sr2a 后的空闲观察 25 分钟触发停止（2026-12-18 13:14–13:45）

按第 10 版方案（`0de78936`）：换合并后的构建 `5c99c6d7…`（zip `6353abf2…`），前缀 **f5**（node.conf 两处；env `P=f5`），
三台 node.conf 写 8 行 `lake.moraine.option.MAINTENANCE_*`（含 `MAINTENANCE_MERGE_ADJACENT_FILES_MAX_COMPACTED_FILES=10`，
备份 `node.conf.round7`，旧扩展备份 `.round5`）。13:12:28 启动：n1 主 term 1、n2/n3 成员，`alive` 三台 0（新 f5）；
attach options 里确认有 `META_MAINTENANCE_MERGE_ADJACENT_FILES_MAX_COMPACTED_FILES 10`；SILO 开了 `iostat-round8.log`。

| 用例 | 结果 | 耗时 (s) | commits | restarts | commit retries | 期间 renewal overdue |
| --- | --- | --- | --- | --- | --- | --- |
| sr2a | **PASS** | 327.4 | 33 | 0 | 0 | 0（三台） |

`sr2a` verify 全项通过，`ducklake_inlined_data` / `failed to find table entry` 都是 0；`size_before`=17,866 B。

**sr2a 之后的 25 分钟空闲观察（13:20:28 起）不通过**：

| 时间 | f5 字节（`idle-sr2a-size.txt`） |
| --- | --- |
| 13:20:28 | 2,934,966,693 |
| 13:25:29 | 3,544,379,386 |
| 13:30:31 | 5,365,881,651 |
| 13:35:31 | 8,325,763,542 |
| 13:40:31 | 9,879,639,163 |
| 13:45:32 | 9,879,644,902 |

- `idle-sr2a-lease.txt`：n11 **16 / 8**、n12 **12 / 6**、n13 **8 / 4**（`renewal overdue` / `Halting the process`）。
  第一次 overdue：n1 13:23:05、n2 13:23:49、n3 13:26:01。
- `idle-sr2a-role.txt`：n11 member term 19、n12 member 18、n13 primary term 19（开始时是 term 1）。
- 维护记录 `maint-sr2a-summary.txt`：`merge_adjacent_files | ran | 2`（**没有 failed**）；明细里是
  `CALL ducklake_merge_adjacent_files('lake', max_compacted_files => 10)`（05:12:58 / 05:36:28 UTC = 13:12:58 / 13:36:28 CST）。
  即**限制到 10 个文件的合并确实执行了（ran）**，但空闲观察里换主风暴仍然发生。
- `live-sr2a.txt`：sr2a 3 files / 1,553,630,749 B、ckpt_sr2a 1 file / 5,333 B（约 1.55 GB）；
  f5 9.88 GB > 2×live + 5 GB（约 8.1 GB），也超过判定上限。
- 13:45:36 runner 触发停止条件写 ABORT（`idle sr2a: overdue=… halting=… rising=3`），13:45:37 `ROUND8 DONE`。
  runner 当时只停了自己；16:20 看进度时按第 4 步补做了：三台 `systemctl stop slackerdb`，node.conf 删掉 8 行
  `lake.moraine.option.*`、改为 `lake.moraine.maintenance=false`，停掉 SILO 的 iostat，未再启动。
- **sr3a、sr3b、sb2、sb5、sb7、sc5 都没跑**。结论：把每次合并限制为 10 个文件仍挡不住自动维护引起的换主风暴
  （合并 ran、无 failed，但空闲时 f5 仍涨到 9.88 GB、三台共 36 次 overdue / 18 次 halt）；需研发再看。

现场在 `poc/dbflink-sinker/results-pve-round8/`：`results8/sr2a`、`results8.jsonl`、`run8.log`、`round8/`
（`maintenance.conf`、`idle-sr2a-*`、`maint-sr2a*.txt`、`live-sr2a.txt`、`iostat-round8.log`、
`journal-{11,12,13}.log` 自 13:14 起、`node-{11,12,13}.log`、`stopped.txt`）、`round8-start.txt`。

**研发结论（第 8 轮）**：

- **`MAX_COMPACTED_FILES` 限不住合并**：DuckLake 合并规划（`ducklake_compaction_functions.cpp`）里，`max_compacted_files` 数的是合并组也就是**产出**的文件，
  每组一直并到接近 `target_file_size`（默认 512 MB）为止，所以 `=10` 最多可以重写约 5 GB。`sr2a`（约 130 个文件、1.55 GB）每次都整表重写成 3 个文件，
  和不设这个参数一样。方案里"10 个文件约 130 MB"是研发看错了这个参数，不是测试的问题。已在 morainedb/moraine#686 上更正。
- **换主的直接原因是 SILO 的 sda 写延迟**（`iostat-round8.log`，按每个 5 秒采样看，平均值会掩盖它）：

  | 阶段 | 写入 MB/s 平均 / 最大 | `w_await` p90 / 最大 | `w_await` > 500 ms 的采样 |
  | --- | --- | --- | --- |
  | sr2a 写入 13:14–13:20 | 9.2 / 17.9 | 25 / 32 ms | 0 / 72 |
  | 风暴 13:23–13:36 | 14.5 / 54.8 | 618 / 1292 ms | 34 / 156 |
  | 风暴之后 13:38–13:46 | 0.1 / 1.1 | 4 / 19 ms | 0 / 96 |

  合并以 40–55 MB/s 写，sda 的写延迟升到 0.6–1.3 秒、队列 40–60。续约是一次 PUT（MinIO 要落盘），单次超时 3 秒、6 秒没续上就降级：
  13:22:58 第一次合并开始，13:23:05 丢租约。之后 18 届主节点都是上任约 30 秒后开始合并、几秒后丢租约；第 19 届（n3，13:35:58）的合并做完了，此后再没有 overdue。
  维护记录里只有两次 `ran`，因为被 halt 打断的合并什么也不记录（#686）；`f5` 多出来的约 7 GB 就是这 18 次没提交的重写。
- 结论：问题不只在维护，任何一次全速大写入都可能让主节点丢租约；第 9 轮放宽租约时序（3 / 20 / 30 / 10 秒），维护恢复默认。

## 第 9 轮：放宽租约时序（3/20/30/10 s）+ 默认维护 + 新前缀 f6 —— 7/7 PASS，空闲观察通过（2026-12-18 16:55–20:27）

按第 11 版方案（`11274fd3`）。删掉 f4、f5（`/data/silo/flink` 只剩 f1、f2、f3；SILO 437 GB 空闲）。扩展仍 `5c99c6d7…`；
`node.conf` 删掉全部 `lake.moraine.*`（维护恢复默认），前缀 f5→f6（两处）；租约改为
**renew 3000 / demote 20000 / ttl 30000 / request 10000 ms**（启动日志：leaseTtl=PT30S、leaseRenewInterval=PT3S、
leaseDemoteAfter=PT20S、leaseRequestTimeout=PT10S）；attach options 含 `META_MAINTENANCE_MERGE_ADJACENT_FILES true`、
无 `MAX_COMPACTED_FILES`。n1 主（term 1）、n2/n3 成员；`alive` 三台 0。

| 用例 | 结果 | 耗时 (s) | commits | restarts | commit retries | renewal overdue |
| --- | --- | --- | --- | --- | --- | --- |
| tr2a | **PASS** | 246.2 | 25 | 0 | 0 | 0 |
| tr3a | **PASS** | 318.3 | 32 | 0 | 0 | 0 |
| tr3b | **PASS** | 1447.2 | 112 | 0 | 0 | 0 |
| tb2 | **PASS** | 577.8 | 34 | 0 | 8 | 0 |
| tb5 | **PASS** | 2767.5 | 77 | 10 | 6 | 0 |
| tb7 | **PASS** | 3694.2 | 302 | 10 | 6 | 0 |
| tc5 | **PASS** | 180.6 | 10 | 0 | 0 | 0 |

- 7 个用例 verify 全项 PASS；`ducklake_inlined_data`、`failed to find table entry` 都是 0。
- 无 chaos 的 tr2a、tr3a、tr3b 期间三台 `renewal overdue` 都是 0。
- **tb2 换主耗时**（杀主 → 新主 `is primary`）：**32.4 / 32.5 / 29.8 秒**（预期 30–40）；期间提交重试 8 次，作业最终 PASS。
- tc5（C5，upsert 20M，keys 5000000）180.6 s，比第 4 轮的 4527.9 s 快得多（没有变慢）。
- 整轮结束（20:27:36）没有触发停止条件；集群保持运行（结束时 n1 主 term 8，chaos 杀主造成）。

**两次 25 分钟空闲观察（默认维护开着）**

| 观察 | f6（字节） | lease (overdue / halt) | 主节点 | w_await>500ms 累计 | merge |
| --- | --- | --- | --- | --- | --- |
| tr2a 后（17:00:41 起） | 2,906,513,810 → 4,445,051,473 → 4,445,051,473 → 4,410,129,707 → 4,410,129,707 → 4,371,490,098 | 三台 0 / 0 | n1 主 term 1，不变 | 3 | ran 4 |
| tr3a 后（17:32:03 起） | 7,368,458,691 → 8,918,512,864 → 8,918,512,864 → 8,838,621,413 → 8,838,621,413 → 8,764,334,121 | 三台 0 / 0 | n1 主 term 1，不变 | 7（本次 +4） | ran 6 |

- `maint-tr2a-summary.txt` / `maint-tr3a-summary.txt`：`merge_adjacent_files` 都是 **ran**，没有 failed；其他步骤正常。
- w_await（`iostat` 里 sda `w_await >500 ms` 的采样数，整轮累计）：tr2a 观察结束 3、tr3a 观察结束 7（期间 +4），
  21:47 读到 27。合并期间 >500 ms 的采样出现了，但 **lease 一直没有丢**。
- f6 大小：tr3a 观察末 8.76 GB ≤ 2×live（tr3a 1.55 GB + tr2a 1.54 GB ≈ 3.09 GB）+ 5 GB = 11.2 GB ✓；整轮结束 13.06 GB。
- **结论：3/20/30/10 s 的租约时序让主节点扛住了合并期间的 sda 写延迟（出现了 w_await>500 ms 的采样，
  renewal overdue / halt 仍为 0），默认维护在有数据的湖上能完成；7 个用例全部 PASS，第 8 轮没跑成的
  tr3a/tr3b/tb2/tb5/tb7/tc5 这一轮都跑完了。**

现场在 `poc/dbflink-sinker/results-pve-round9/`：`results9/{tr2a,tr3a,tr3b,tb2,tb5,tb7,tc5}`、`results9.jsonl`、`run9.log`、
`round9/`（`idle-tr2a-*`、`idle-tr3a-*`（含 wawait）、`maint-tr2a*.txt`、`maint-tr3a*.txt`、`live-tr2a.txt`、`live-tr3a.txt`、
`iostat-round9.log`、`journal-{11,12,13}.log`、`node-{11,12,13}.log`、`node.conf-{11,12,13}`）、`round9-start.txt`。

**研发结论（第 9 轮）**：结论成立，研发另外核对了：

- **租约**：`round9-node-*.log` 从 12 月 16 日起累积，只看 16:50 以后：三台 `renewal overdue`、`Halting the process` 都是 0。
  日志停在 19:27–19:35，是 tb7 最后一次杀节点（`chaos-tb7.log` 19:35:04）之后集群稳定、不再打日志；tb7、tc5 期间 runner 的计数也是 0。
- **压力确实出现了**：整轮 sda `w_await` > 500 ms 的采样 27 个，最大 854 ms，当时写入 23–59 MB/s（多数在 40 MB/s 以上），与第 8 轮丢租约时同一水平；租约扛住了。
- **tc5 与第 4 轮 C5a 可比**：参数相同（upsert 2000 万行、500 万 key、4 个 writer）。staged rows 5,047,127 对 13,272,461，
  是因为这次只有 10 个 checkpoint（第 4 轮 112 个），同一 key 在一个 checkpoint 内先合并；耗时 180.6 s 对 4527.9 s 是新扩展写得快。
- **结论**：dbflink-sinker 在新扩展上的正确性、故障切换和 exactly-once 都通过，集群测试结束。维护保持 slackerdb 默认；
  租约默认值不改（换主快），手册第 17 章"租约时序"写了单盘对象存储上实测可用的 3 / 20 / 30 / 10 秒，"自动维护"写明 `MAX_COMPACTED_FILES` 限不住合并量。
  只剩一项：请在整轮结束 1 小时以后记一次 `f6` 的大小，确认 `cleanup_old_files` 回收了合并留下的旧文件（整轮结束时 13.06 GB）。
