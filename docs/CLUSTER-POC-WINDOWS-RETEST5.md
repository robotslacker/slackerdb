# 第五轮 Windows 复测（2026-12-10）

按 [CLUSTER-POC-TEST-GUIDE.md](CLUSTER-POC-TEST-GUIDE.md) 7.11 节，在 Windows x64 上把两个分支各跑一套：
`poc/cluster`（主备转发模式）和 `poc-restapi`（REST 模式）。这一轮要确认三件事：

1. `poc/cluster` 第四轮之后新增的修改不影响换主和零写错（StandBy 转发原因、`72000`、`cluster.moraine_cache_memory`）；
2. 新 moraine 构建（`fc54755`，含 #625、#628）让 E 轮的 `expire_snapshots` 真正回收快照——这一项现在算失败项；
3. `poc-restapi` 的 REST 模式混沌在 Windows 上复现 Mac 的结果。

## 1. 版本与机器

| 项 | 值 |
| --- | --- |
| SlackerDB（转发） | `poc/cluster` `29b909aa`（不早于 `545a0c14`） |
| SlackerDB（REST） | `poc-restapi` `6e545b83`（不早于 `5d21ad3c`） |
| moraine（转发） | Windows artifact run 48465938646 / artifact 16365113729，`moraine.duckdb_extension` sha256 `dae04cfed2a3fb52555dabde75875f0e9fcd7e339052eb018a422375ae80cdb2`（已核对） |
| moraine（REST） | Windows artifact run 48465918265 / artifact 16365305376，sha256 `4dacc672f657266acf48a43b4a4eea499c309bc231c5d9c01ac38749647facc8`（已核对） |
| 机器 | Windows 11 26H2 build 26300.9974，8 逻辑核，32 GB 内存 |
| 其他 | JDK 21.0.10、SILO RELEASE.2026-12-07T07-00-00Z、Toxiproxy 2.13.0 |

- 两个分支各一个 worktree，只 `mvn package`、不 `install`。
- **classpath 注意**：模块重组后 `dbserver.deps` 里既没有 `slackerdb-dbmoraine`，也没有它的 AWS SDK。
  处理：classpath 前置本目录全部模块的 `target/classes`，并复用旧的 `awssdk 2.60.0` 32 个 jar。
  结果两个分支都能用同一份 `poc/m4` 的 ChaosRunner 编译通过。

## 2. 结果总表

| 分支 | 轮次 | 运行时长 | 注入 | 对账 |
| --- | --- | --- | --- | --- |
| `poc/cluster` | unit | 9:47 | — | dbmoraine **45 通过**；dbserver **728 通过 / 0 失败 / 3 跳过** |
| `poc/cluster` | smoke | 5 分钟 | 25 | 零写错（`ok=6762 fail=6030 unknown=78 rows=33870`） |
| `poc/cluster` | C | 120 分钟 | 120 | 零写错（`ok=330723 fail=27731 unknown=408 rows=1654340 snapshots=330870`） |
| `poc/cluster` | E | 120 分钟 | 120 | 零写错（`ok=338980 fail=31273 unknown=390 rows=1695485 snapshots=173301`） |
| `poc-restapi` | unit | 11:38 | — | dbmoraine **59 通过**；dbserver **734 通过 / 0 失败 / 3 跳过** |
| `poc-restapi` | smoke | 5 分钟 | 25 | 零写错（`ok=7040 fail=8868 unknown=144 rows=35455`，`counter v=1389 ok=1380 consistent`） |
| `poc-restapi` | all3 | 10 分钟 | 30 | 零写错（`ok=15588 fail=8649 unknown=138 rows=78320`，`counter v=2925 ok=2916 consistent`） |
| `poc-restapi` | C | 120 分钟 | 122 | 零写错（`ok=359599 fail=29469 unknown=458 rows=1799160`，`counter v=27300 ok=27280 consistent`） |
| `poc-restapi` | E | 120 分钟 | 112 | 零写错（`ok=312246 fail=48655 unknown=535 rows=1562395 snapshots=151998`，`counter v=22878 ok=22869 consistent`） |

## 3. #625 快照回收（`poc/cluster` E 的 65/115 分钟检查）

`MaintCheck` 在 `poc/cluster` E 上运行两次（`poc/m4/results/windows-x64-run5/cluster/E/maintenance-65min.txt`、`-115min.txt`）：

| 时间点 | 快照数 | min_id | `expire_snapshots` |
| --- | --- | --- | --- |
| 65 分钟 | 184,425 | 4,378 | ran 9/9；最近一次 `expired 4378 snapshots` |
| 115 分钟 | 177,374 | 144,699 | ran 15/15；最近三次 `expired 19591 / 25830 / 29331 snapshots` |

- **不再出现 `commit conflict: a concurrent commit moved the head on every attempt`**，失败表为空。\n- REST 模式（`poc-restapi` E）的 #625 结果见 4.1 节，同样通过。
- `min_id` 从 4,378 推进到 144,699、快照数稳定在 17.7 万，说明持续写入下过期真的落地了——#625 在 Windows 上验证通过。

## 4. REST 模式的检查（`poc-restapi`）

| 项 | 结果 |
| --- | --- |
| build mismatch（`Not joining primary`） | 0（C 轮：三个节点用同一份扩展） |
| joined / join failures | C 轮 a 39 / 6、b 34 / 7、c 43 / 3（换主期间少量失败，属正常） |
| REST restarts（`REST service at ... is not reachable`） | 0 |
| `cluster not steady` | 0（两个分支所有轮次） |
| StandBy 转发拒绝 | 只记录（见各轮 `checks.txt`），没有出现「只拒绝、不恢复」的僵尸 |
| `lease taken: 412` | 0（两个分支所有轮次） |
| `0xC0000409` | 0（两个分支所有轮次；#610 修复在本版扩展里） |

### 4.1 REST 模式的 E 轮（维护开启）

- 112 次注入，零写错：`ok=312246 fail=48655 unknown=535 (present 233) rows=1562395 snapshots=151998`，
  `counter v=22878 ok=22869 conflict=20305 fail=37607 unknown=318 consistent`。
- **#625 在 REST 模式下也通过**：`expire_snapshots` **ran 16/16**，最后几次 `expired 4436 / 4693 / 1858 / 4833 / 2775`
  （停节点后直接挂载湖检查，`e-check.out`）。65 分钟的 `MaintCheck` 也看到 ran 16/16、`expired 2822 / 2414 / 3307`。
- **115 分钟的 `MaintCheck` 失败**：正好落在最后一小时连续加倍换主的窗口里，多主机 JDBC 连上的成员 REST 中继反复断开；
  8 次重试都失败。改为停节点后直接 `ATTACH` 湖检查（`e-check.out`），得到上面的数据。这是检查时机的问题，不是集群问题。
- **新观察：`flush_inlined_data` 16 次里 15 次失败**，原因是热表 `main.c` 被三个节点持续更新，
  维护端的 flush 重试 3 次仍 `commit conflict: snapshot ... changed state`。`expire_snapshots` 不受影响；
  作为维护健壮性问题记录（与 #625 的判定无关，但值得上游关注）。
- 最后一小时机器变慢、挂载超过 4 秒，加倍生效：每个故障要经过 4 s → 8 s → 16 s 才挂载成功，
  写入恢复 20–37 秒（`checks.txt` 的「failovers over 10 s」逐条列出），没有 halt 循环。

## 5. 超过 10 秒的换主

- `poc/cluster` C：超过 10 秒的按场景是 `s3-outage-30s` 16 次（最长 57.6 秒）、`attach-crash` 12 次（16.0 秒，两次连续故障）、
  `primary-s3-blackhole` 5 次（20.5 秒）、`crash-stay-down` 3 次（18.6 秒）、`pause` 1 次（19.2 秒）。
- `poc/cluster` E：`s3-outage-30s` 17 次（48.8 秒）、`attach-crash` 8 次（15.2 秒）、`crash` 4 次（20.1 秒）、
  `pause` 4 次（21.7 秒）、`primary-s3-blackhole` 3 次（20.3 秒）、`crash-stay-down` 3 次（20.5 秒）、`slow-attach` 1 次（19.1 秒）。
  这些都是「挂载上限加倍后的那一次」：一次 30 秒的 S3 中断叠加上一次 8–16 秒的挂载，或者单次故障正好落进加倍窗口。
- 逐条明细在各轮 `checks.txt` 的「failovers over 10 s」里。
- `poc-restapi` C：远程节点已经有 DuckDB 实例，挂载很快，**没有出现加倍导致的 >10 秒**；
  只有 attach-crash 9 次（13.0 秒，两次连续故障）和 s3-outage-30s 7 次（37.2 秒，30 秒中断）超过 10 秒。
- `poc-restapi` E（维护开启、第二小时机器变慢）：`s3-outage-30s` 17 次（44.7 秒）、`attach-crash` 11 次（32.5 秒）、
  `slow-attach` 5 次（20.5 秒）、`primary-s3-blackhole` 4 次（36.7 秒）、`pause` 3 次（36.4 秒）、
  `crash` 2 次（33.7 秒）、`crash-stay-down` 2 次（35.3 秒），都是 4 s → 8 s → 16 s 逐级加倍的那几次。

## 6. 判定（7.11 节）

| 看什么 | 通过 | 结果 |
| --- | --- | --- |
| 快照回收（#625） | `expire_snapshots` 有 ran、`expired N > 0`、`min_id > 0`、无 commit conflict | **通过**（见第 3 节） |
| StandBy 僵尸 | `cluster not steady` = 0 | **通过**（0 次） |
| StandBy 转发不了 | 只记录 | 已记录到各轮 `checks.txt` |
| REST 构建不一致 | 0 | **通过**（0） |
| REST 成员加入 / 加入失败 | 只记录 | 已记录 |
| REST 服务重启 | 只记录 | 0 |
| 单元测试 | 失败项逐条列出 | 两个分支都 0 失败 |
| 2 小时混沌 | C/E ≥ 2 小时 | **通过**（两个分支 C、E 都跑满 120 分钟） |

## 7. 原始数据

`poc/m4/results/windows-x64-run5/`：

- `cluster/{unit-summary.txt, smoke/, C/, E/}`、`restapi/{unit-summary.txt, smoke/, all3/, C/, E/}`；
- 每轮含 `summary.md`、`results.csv`、`reconcile.txt`、`events.log`、节点日志、`attach-phases.csv`、`checks.txt`、分析文件；
- `perf5-C.csv`：C 轮的 `typeperf` 资源采样；
- E 轮的 `maintenance-65min.txt` / `maintenance-115min.txt`。

本地完整目录：`C:\Work\slackerdb\poc-runs\run5\`（含 `txns.log`、A 轮的 `rows.csv` 等大文件，未提交）。
