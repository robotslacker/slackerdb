# 第二轮 Windows 复测：8MB `moraine_store_memory` 修复后（2026-12-09）

第一轮的 attach 超时根因和修复见 [CLUSTER-POC-WINDOWS-RESULTS.md](CLUSTER-POC-WINDOWS-RESULTS.md) 4.2/4.3 节：
新主挂载要回放上次写 L0 以来的全部 WAL，moraine 默认 1GB 内存表要到 64 MiB 才写 L0，回放量随写入增长。
修复是 `poc/cluster` 的 `471642cd`：集群模式在 ATTACH 前执行 `SET GLOBAL moraine_store_memory = '8MB'`
（可用 `cluster.moraine_store_memory` 调整），让 L0 每 4 MiB 写一次。

**结论**：修复有效。300 次矩阵跑完、零写错，attach 不再随换主增长；随机混沌 2 小时和 dbproxy 轮次零写错。维护轮次也零写错，但 `expire_snapshots` 仍因 #595 的 commit conflict 失败（本轮扩展早于 #595），快照回收要在 `0b36664` 上重测。

## 1. 环境与构建

| 项 | 值 |
| --- | --- |
| SlackerDB | `poc/cluster` `67d7cd64`（含修复 `471642cd`），重新编译 |
| moraine 扩展 | 仍是 `b20c4052` 的 Windows artifact。fork `0b36664` 的 Windows CI 只上传了 `windows-msvc-build-log`，没有扩展 artifact；测试说明 7.6 明确「旧构建 + 8MB 设置也能绕开问题」 |
| 其余 | Windows 11 26H2（build 26300.9974）、SILO `RELEASE.2026-12-07T07-00-00Z`、Toxiproxy 2.13.0、JDK 21.0.10 |

- 编译 `mvn -pl cluster,dbserver,dbproxy -am install -DskipTests`：55 秒；`ClusterUnitTest` 9 个通过（新增 `moraine_store_memory` 校验）。
- `ChaosRunner` 的 Windows 适配沿用第一轮（FFM 暂停、路径写 `/`），另外新增 `reconcileUrl()`：
  对账连接 `socketTimeout=15` 在 A 轮 68 万行时读超时，改成 600 秒；只影响对账连接。

## 2. 冒烟：crash ×25（直连，默认线程）

| 项 | 结果 |
| --- | --- |
| 换主 | 25/25 |
| 对账 | `ok=6566 fail=5241 unknown=93 (present 37) rows=33015 lost=0 phantom=0 torn=0 duplicate=0 stray=0`，快照 6605 递增无空洞 |
| 写入恢复 | p50 7091 / p99 7975 / max 7975 ms |
| 挂载 lake | **466–1086 ms，不随任期增长**（修复前 461 → 2454 ms） |
| 异常 | 1 次 `attaching term 1` 冷启动 halt（>4 秒），之后 25 次全部正常 |

## 3. 轮次 A：全部场景 ×30（直连，默认线程）

- 300 次注入全部完成（第一轮在 43–56 次中止），零写错。
- 程序内对账在 686,620 行时超时，用 duckdb CLI 导出后按同一套规则复算（`reconcile_post.py`）：
  `ok=137016 fail=55196 unknown=869 (present 308) rows=686620 lost=0 phantom=0 torn=0 duplicate=0
  stray=0 snapshots=137326 increasing=true gaps=0 ERRORS=0`。
- 写入恢复 p50 / p99 / max（ms）：

| 场景 | 次数 | 换主 | 写入恢复 | 客户端最大间隔 |
| --- | --- | --- | --- | --- |
| crash | 30 | 30 | 6979 / 7394 / 7394 | 7106 / 7474 |
| crash-stay-down | 30 | 30 | 6948 / 7735 / 7735 | 6985 / 7843 |
| pause | 30 | 30 | 9149 / 9344 / 9344 | 9263 / 9422 |
| primary-s3-blackhole | 30 | 30 | 7981 / 8696 / 8696 | 8063 / 8766 |
| primary-partition | 30 | 0 | 129 / 222 / 222 | 206 / 306 |
| s3-outage-30s | 30 | 30 | 32705 / 38189 / 38189 | 32695 / 38288 |
| attach-crash | 30 | 30 | 12375 / 12881 / 12881 | 12438 / 12982 |
| slow-attach | 30 | 30 | 7176 / 7941 / 7941 | 7287 / 8114 |
| standby-crash | 30 | 0 | 116 / 186 / 186 | 202 / 307 |
| standby-restart-wiped | 30 | 0 | 140 / 219 / 219 | 200 / 304 |

- **单一故障全部在 10 秒内**；`attach-crash`（两次连续故障）单独记录，12.4–12.9 秒。
- 挂载：总 attach p50 1870 / p99 2508 / max 2569 ms（211 次）；
  「挂载 lake」min 279 / p50 730 / p99 1083 / max 1116 ms，前 10 次均值 595、后 10 次 682，**无增长**。
- halt 51 次，全部是 `detaching`（blackhole / s3-outage-30s 中被隔离的旧主），**没有 attaching halt**。

## 4. 轮次 C：随机混沌 120 分钟（直连）

- 120 分钟、127 次注入；对账 `ok=373380 fail=20066 unknown=403 (present 168) rows=1867740
  lost=0 phantom=0 torn=0 duplicate=0 stray=0 snapshots=373550 increasing=true gaps=0 ERRORS=0`。
- 写入恢复 p50 / p99 / max（ms）：pause 9145 / 9248 / 9248；blackhole 7437 / 8518 / 8518；
  crash 6622 / 7355 / 7355；crash-stay-down 7013 / 7302 / 7302；slow-attach 6723 / 7667 / 7667；
  attach-crash 11860 / 21046 / 21046；partition 104 / 222 / 222；standby-crash 117 / 172 / 172；
  standby-restart-wiped 128 / 190 / 190；s3-outage-30s 32542 / 33479 / 33479。
- 挂载总耗时 p50 1835 / p99 2454 ms（94 次）；1 次 attaching halt（attach-crash 场景里被杀的挂载）。

## 5. 轮次 D：crash,pause ×10，`THREADS=4`（直连）

零写错（`ok=5956 fail=2155 unknown=49 (present 6) rows=29810`，其余全 0）；crash 5915–7992 ms、
pause 9028–9281 ms；0 次 halt；没有 `has overflowed its stack` / `STATUS_STACK_OVERFLOW` / `0xC00000FD`。

## 6. M5：dbproxy 轮次（crash,pause,primary-s3-blackhole,crash-stay-down ×10）

- 零写错：`ok=31815 fail=7801 unknown=181 (present 90) rows=159525`，其余全 0。
- 写入恢复 p50 / p99 / max（ms）：crash 7023 / 7541 / 7541；pause 9138 / 9189 / 9189；
  blackhole 7701 / 8325 / 8325；crash-stay-down 6642 / 6921 / 6921；全部 10 秒内。
- `proxy_errors.py`：经 dbproxy 的探针每次注入失败 1–3 次（直连探针 28–42 次，直连每次换主会经历
  `57P03`/`08001`），「恢复后仍失败」0–1 次。

## 7. 轮次 E：维护中换主 120 分钟（`LAKE_MAINTENANCE=true`）

- 120 分钟、123 次注入；零写错：`ok=362283 fail=20933 unknown=370 (present 151) rows=1812170
  lost=0 phantom=0 torn=0 duplicate=0 stray=0 snapshots=362005 increasing=true gaps=0 ERRORS=0`。
- 写入恢复 p50 / p99 / max（ms）：pause 9125 / 9205 / 9205；crash 7048 / 7535 / 7535；
  crash-stay-down 6807 / 8229 / 8229；blackhole 7930 / 16604 / 16604（1 次 16.6 秒）；
  attach-crash 12106 / 13134 / 13134；slow-attach 6755 / 7208 / 7208；s3-outage-30s 32569 / 33751 / 33751；
  partition 129 / 192 / 192；standby 135 / 220 / 220。
- 挂载 p50 1891 / p99 2709 ms（83 次），0 次 attaching halt。
- 维护检查（跑完后停节点，单独 ATTACH 湖，`poc-runs/m4-fix-E/e-check.out`）：
    - 16 个维护周期；`sweep_file_stats` / `sweep_indexes` / `sweep_inline_tables` / `sweep_row_summaries`
      各 ran 16 次；`compact_store`、`merge_adjacent_files`、`flush_inlined_data`、`cleanup_old_files`、
      `delete_orphaned_files`、`rewrite_data_files` 各 skipped 16 次。
    - **`expire_snapshots` 16 次全部 failed**：`processed 0 selected snapshots in 0 batches; expiry batch
      beginning at snapshot 0 failed: ... commit conflict: a concurrent commit moved the head ...`。
    - 快照 362,005 个（min 448 / max 362,452），**没有被回收**。
- 判断：这正是测试说明 7.6/E 节写的「仍出现 commit conflict 说明构建不含 #595」。本轮用的
  `b20c4052` 早于 `e50d89f`（#595），所以 E 的快照回收检查**不能算通过**，需要在 `0b36664`（#596）
  的构建上重跑。fork `0b36664` 的 Windows CI 只上传了 build log，没有扩展 artifact；要完成这一项需要按
  第 4 节从源码编译 Windows 扩展。（2026-12-09 更新：上游已合并 #595/#596，fork `main` `7297573` 的
  「Fork Windows x86-64」workflow 会产出扩展 artifact，见测试说明第 2 节。）

## 8. 原始数据

`C:\Work\slackerdb\poc-runs\m4-fix-smoke`、`m4-fix-D`、`m4-fix-A`、`m4-fix-C`、`m4-fix-E`、`m4-fix-M5F`；
每个目录含 `summary.md`/`results.csv`/`reconcile.txt`/`events.log`/节点日志/`attach-phases.csv`，
`m4-fix-*-analysis.md` 是 `analyze.py` 输出，`m4-fix-M5F-proxy-errors.md` 是 `proxy_errors.py` 输出。
`m4-fix-A` 另含 `rows.csv`/`snapshots.csv`（对账复算的输入）。

## 9. 复核（Mac，2026-12-09）

逐条核对了第二轮的原始数据，结论不变（零写错、attach 不再增长），另有三点：

**9.1 两次超长换主都是「多换了一次主」，其中一类是 SlackerDB 的 bug，已修。**

| 注入 | 写入恢复 | 经过 | 原因 |
| --- | --- | --- | --- |
| E `primary-s3-blackhole` #71 | 16.6 秒 | a 被隔离 → c 拿到 term 56、02:50:12.8 成为主 → **1.1 秒后 c 以 `lease taken: 412 PreconditionFailed` 退位** → 等租约过期，b 拿 term 57 | 租约续约竞态（下面） |
| C `attach-crash` #26 | 21.0 秒 | c 被杀 → a 挂载中被杀 → b 拿 term 21，但 `duckdb_start` 用了 3.5 秒（两个节点同时在重启），超过 4 秒 halt → c 拿 term 22 | 三次连续故障；单独记录，不算单一故障 |

另两次 412（C 的 s3-outage-30s #63、attach-crash #95）发生在本来就长的场景里，没有单独显出来。
三次 412 的时间线完全一样：赢得任期 → 约 2 秒后确认为主 → 约 1 秒后第一次续约得到 412。

**根因**（`LeaseManager`）：
- 挂载完成后，cluster-role 线程调用 `confirmPrimary()`，把 ATTACHING 推进为 PRIMARY，同时让代数 `generation` 加一。
- 租约线程的 `renew()` 如果正好有一次续约在写 S3，写入其实已经生效。但它回来时看到代数变了，就把这次结果当作过时的丢掉，节点手里留的还是旧 ETag。
- 下一次续约拿旧 ETag 做 If-Match，S3 返回 412。节点以为租约被别人抢了，就自己退位。

这不影响正确性：退位是保守的，fencing 照常生效。但它会多出一次完整的换主，约 7–10 秒。Windows 上 S3 写入慢，两件事撞上的概率更高，所以只在 Windows 上出现过（8 行日志，4 次）。

**修复**：`poc/cluster` `d264c76c`。
- `renew()` 不再比较代数，改为检查「仍持有本次续约所基于的那条记录」。
- 新增单元测试 `a_renewal_that_lands_while_the_attach_is_confirmed_keeps_the_lease`：在续约写入途中确认挂载。修复前这个测试复现了 412 退位，修复后通过。
- `cluster` 模块全部测试通过，包括随机故障下「最多一个节点接受写入」的模拟。

**9.2 E 轮两次静默崩溃（`0xC0000409`）**

| 时间 | 经过 |
| --- | --- |
| 02:50:20（blackhole #71） | a 被隔离，以 renewal overdue 降级、停掉实例，回到 StandBy。S3 恢复（02:50:16.6）后约 4 秒，进程以 `-1073740791` 退出 |
| 03:26:11（s3-outage-30s #108） | 同样是降级后的旧主，在 S3 恢复后约 8 秒退出 |

- `a.out` 是追加写入的，但没有 panic 信息，也没有 JVM 的 `hs_err`。这像是原生代码调用了 abort（MSVC 的 `abort()`/`std::terminate` 就是这种退出码）。
- 只在维护开启的 E 轮出现，A、C 两轮同样的场景没有。
- 怀疑是旧实例关闭后，后台的维护任务或 moraine 运行时在 S3 恢复时出错。上游在 #592（存储失败统一重试）、`maintenance.cpp` 都有改动，新扩展上可能已经不同。
- 对换主没有影响：崩溃的是已经降级的节点，服务管理器会把它重启。
- 下一轮按测试说明 7.8 节打开 WER 本地转储，抓到一次就能定位。

**9.3 下一轮**

按测试说明 7.8 节：`poc/cluster` ≥ `d264c76c` + moraine fork `main` ≥ `7297573`（上游已合并 #581/#593/#595/#596，`Fork Windows x86-64` workflow 有现成 artifact），重跑冒烟、E、C（A 可选），确认快照回收、412 消失、是否还有 `0xC0000409`。
