# 第四轮 Windows 复测：挂载上限按需加倍 + #610 修复的扩展（2026-12-09）

按测试说明 7.8 节之后的更新（2026-12-09）复测。这一轮有两个变化：

1. **SlackerDB `c08bb10d`**：挂载上限按需加倍（上一任没完成挂载时 4 → 8 → 16 …，封顶
   `cluster.attach_timeout_max_ms` 默认 60 秒；有一任完成后回到 4 秒），解决第三轮 C 轮的 halt 循环。
2. **moraine 扩展换成含 #610 修复的 CI 构建**（run 48257145461，artifact 16262458159）：
   维护线程在降级后 join 自己导致的 `0xC0000409` 应该消失。

## 1. 版本与环境

| 项 | 值 |
| --- | --- |
| SlackerDB | `poc/cluster` `cd2bb393`（含 `471642cd` 8MB、`d264c76c` 续约修复、`c08bb10d` 挂载上限加倍），重新编译 63 秒 |
| moraine 扩展 | run 48257145461 的 `moraine-v2.0.1-extension-windows_amd64.zip`，`moraine.duckdb_extension` sha256 `d73b79135a70a3139bcaab12cbddc84dbd9a84fae219086d3bb3823f9b9f4ecf`（88.4 MB，已核对） |
| 其余 | Windows 11 26H2（build 26300.9974）、SILO RELEASE.2026-12-07T07-00-00Z、Toxiproxy 2.13.0、JDK 21.0.10 |

- `ChaosRunner` 用上一轮合并后的版本（含 `slow-machine` 场景、`ATTACH_TIMEOUT_MAX_MS`、`PG_BASE`），
  以及 Windows 适配（FFM 暂停、路径写 `/`、对账连接 `socketTimeout=600`）。
- 前几轮留在 `%LOCALAPPDATA%\CrashDumps` 的 minidump 已定位到 `moraine.duckdb_extension+0x4319a5d`；
  WER 的完整转储设置仍然开着（`C:\Work\dumps`）。

## 2. 冒烟：crash ×25（直连，默认线程）

| 项 | 结果 |
| --- | --- |
| 换主 | 25/25 |
| 对账 | `ok=6436 fail=5681 unknown=77 (present 6) rows=32210 lost=0 phantom=0 torn=0 duplicate=0 stray=0`，快照 6444 递增无空洞 |
| 写入恢复 | 6684–8899 ms |
| 挂载 lake | n=26，min 492 / p50 891 / max 1503 ms |
| attach 总耗时 | p50 2512 / max 3779 ms |
| 异常 | 0 次 attaching halt、0 次 `lease taken: 412`、0 次 `0xC0000409` |

## 3. 专项 `slow-machine` ×3（验证挂载上限加倍）

给三个节点的 S3 各加 250 ms 延迟后杀掉主节点，延迟持续 60 秒：

| 次 | 写入恢复 | 加倍日志 |
| --- | --- | --- |
| 1 | **43.1 s** | term 3 上限 8000 ms、term 4 上限 16000 ms |
| 2 | **43.4 s** | term 6 上限 8000 ms、term 7 上限 16000 ms |
| 3 | **60.8 s** | term 9 上限 8000 ms、term 10 上限 16000 ms、term 11 上限 32000 ms |

- 零写错（`ok=1409 fail=6479 unknown=8 rows=7050`，其余全 0）。
- 3 次都在延迟窗口内选出了主（第一次 43 秒、第二次 43 秒、第三次在 60 秒延迟撤掉时恢复）；
  与 Mac 的 42–44 秒一致。7 次 halt 都是旧主在 8 s / 16 s / 32 s 的加倍窗口内完成的，没有无限循环。

## 4. 轮次 C：随机混沌 120 分钟（直连）

- 120 分钟、**117 次注入全部完成**；零写错：
  `ok=334826 fail=24707 unknown=383 (present 113) rows=1674695 lost=0 phantom=0 torn=0 duplicate=0
  stray=0 snapshots=334941 increasing=true gaps=0 ERRORS=0`。
- **`lease taken: 412` = 0**，**`0xC0000409` = 0**（维护关闭）。
- attach 总耗时 p50 2751 / p99 4370 / max 4370 ms（90 次）；**attaching halt 只有 2 次**（第三轮同轮是 22 次、
  直接进入循环），`never finished attaching` 12 次，加倍封顶值只用到 **8000 ms**（没有升到 16 s）。
- 写入恢复 p50 / p99 / max（ms）：

| 场景 | 次数 | 换主 | 写入恢复 | 客户端最大间隔 |
| --- | --- | --- | --- | --- |
| crash | 13 | 13 | 7288 / 17682 / 17682 | 7402 / 17754 |
| crash-stay-down | 16 | 16 | 7689 / 16696 / 16696 | 7802 / 16792 |
| pause | 9 | 9 | 9161 / 9203 / 9203 | 9261 / 9335 |
| primary-s3-blackhole | 13 | 13 | 8938 / 10840 / 10840 | 9004 / 10859 |
| primary-partition | 12 | 0 | 160 / 240 / 240 | 224 / 316 |
| slow-attach | 13 | 13 | 8174 / 8786 / 8786 | 8238 / 8831 |
| attach-crash | 10 | 10 | 13749 / 16349 / 16349 | 13816 / 16414 |
| s3-outage-30s | 15 | 15 | 33930 / 38658 / 38658 | 34070 / 38760 |
| standby-crash | 7 | 0 | 128 / 218 / 218 | 206 / 329 |
| standby-restart-wiped | 9 | 0 | 140 / 224 / 224 | 217 / 321 |

  - 超过 10 秒的都是「加倍后的那一次换主」（`crash`、`crash-stay-down`、`attach-crash` 的 p99），
    设计上接受：不陷入循环，但单次会超过 10 秒。`attach-crash` 本身是两次连续故障，单独记录。
- **资源占用**（`typeperf` 每 5 秒，`C:\Work\perf-C.csv`，1480 个采样）：
  - java 进程合计 `% Processor Time` 平均 **29.5%**、最大 194.7%（8 核机器的百分比）；
  - silo 平均 3.2%、最大 29.7%；
  - `\PhysicalDisk(_Total)\% Disk Time` 全为 0（计数器没取到有效值或磁盘确实空闲，记录时注明）。

## 5. 轮次 E：维护中换主 120 分钟（`LAKE_MAINTENANCE=true`）

- 120 分钟、**121 次注入**；零写错：
  `ok=348685 fail=23038 unknown=368 (present 137) rows=1744110 lost=0 phantom=0 torn=0 duplicate=0
  stray=0 snapshots=177948 increasing=true gaps=0 ERRORS=0`。
- **`0xC0000409` = 0**（第三轮同样的 E 轮是 2 次，分别在 pause #51、#83 之后；这一轮这两个点都安全通过）。
  这是本次换扩展要验证的核心项。
- `lease taken: 412` = 0；attaching halt 2 次（都在加倍窗口内完成，没有循环）；`never finished attaching` 12 次，
  封顶值只用到 8000 ms。
- 写入恢复 p50 / p99 / max（ms）：

| 场景 | 次数 | 换主 | 写入恢复 | 客户端最大间隔 |
| --- | --- | --- | --- | --- |
| pause | 14 | 14 | 9163 / 9303 / 9303 | 9266 / 9359 |
| primary-s3-blackhole | 11 | 11 | 8883 / 9795 / 9795 | 8936 / 9843 |
| crash | 10 | 10 | 8307 / 16973 / 16973 | 8360 / 17122 |
| crash-stay-down | 15 | 15 | 7402 / 8178 / 8178 | 7507 / 8312 |
| attach-crash | 10 | 10 | 13449 / 15403 / 15403 | 13572 / 15440 |
| slow-attach | 9 | 9 | 8083 / 14085 / 14085 | 8168 / 14174 |
| s3-outage-30s | 12 | 12 | 33531 / 39398 / 39398 | 33680 / 39457 |
| primary-partition | 13 | 0 | 143 / 174 / 174 | 288 / 417 |
| standby-crash | 17 | 0 | 140 / 349 / 349 | 222 / 600 |
| standby-restart-wiped | 10 | 0 | 142 / 211 / 211 | 213 / 311 |

- attach 总耗时 p50 2567 / p99 4382 / max 4382 ms（82 次）。
- **维护检查**（跑完停节点，单独 ATTACH 湖，`e-check.out`）：
    - 16 个维护周期：`expire_snapshots` **ran 1 次、failed 15 次**，失败信息仍是
      `commit conflict: a concurrent commit moved the head on every attempt; the commit lost the head race 10 times`
      ——上游 #609 还没修，符合预期。
    - 那 1 次成功把快照从约 34.9 万降到 **177,948**（min 170,893 / max 348,840），约为提交数的一半。
    - `sweep_*` 各 ran 16 次；`merge_adjacent_files` / `flush_inlined_data` / `cleanup_old_files` 各 ran 1 次。

## 6. 结论

| 第四轮要确认的事 | 结果 |
| --- | --- |
| 挂载上限加倍，C 不再进 halt 循环 | **通过**：C 117 次注入全部完成，attaching halt 2 次（第三轮 22 次并循环）；`slow-machine` ×3 在 43.1 / 43.4 / 60.8 秒恢复，日志确认 8→16→32 秒加倍 |
| `lease taken: 412` | **保持为 0**（C、E、冒烟） |
| `0xC0000409` 静默崩溃 | **消失**：E 轮 0 次（第三轮同轮 2 次，均在 pause+降级后）；C 轮 0 次 |
| 快照回收（#609） | **仍未解决**：E 的 `expire_snapshots` 16 次里 15 次 `commit conflict`，只回收了一半；这是 moraine 上游问题，本版没修 |
| 2 小时混沌（闸口 3） | **C 完成 120 分钟、117 次注入，零写错**；单一故障绝大多数 <10 秒，加倍后的那一次会超过 10 秒（设计上接受，不陷入循环） |

- 版本：`poc/cluster` `cd2bb393` + moraine 扩展 run 48257145461（sha256 `d73b7913…3f9ecf`）。
- 仍待办：快照回收（#609），以及 Linux AARCH64 上用同一版本重跑 C/E/G。

## 7. 原始数据

`C:\Work\slackerdb\poc-runs\m4-r4-smoke`、`m4-r4-slowmachine`、`m4-r4-C`、`m4-r4-E`；
`C:\Work\perf-C.csv`。
