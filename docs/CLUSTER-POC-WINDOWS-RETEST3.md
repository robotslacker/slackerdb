# 第三轮 Windows 复测（2026-12-09）

按测试说明 7.8 节，在 `poc/cluster` ≥ `d264c76c` + moraine fork `main` `7297573`（上游已合并 #581/#593/#595/#596）
上重跑 Windows：确认 **快照回收**、**`lease taken: 412` 消失**、**是否还有 `0xC0000409` 静默崩溃**。

## 1. 版本与环境

| 项 | 值 |
| --- | --- |
| SlackerDB | `poc/cluster` `5ac32722`（含 `471642cd` 的 8MB 设置、`d264c76c` 的租约续约修复），重新编译 52 秒 |
| moraine 扩展 | fork `main` `7297573` 的 Windows CI artifact（run 48204535872，artifact 16238523756），`moraine.duckdb_extension` sha256 `f841a704070bb762389a905632b4a5823e029cd4ec934e6a93759cbafb36783a`（已核对） |
| 其余 | Windows 11 26H2（build 26300.9974）、SILO RELEASE.2026-12-07T07-00-00Z、Toxiproxy 2.13.0、JDK 21.0.10 |

- `ChaosRunner` 的 Windows 适配沿用前两轮（FFM 暂停、路径写 `/`、对账连接 `socketTimeout=600`）。
- **WER 本地转储没能打开**：写 `HKLM\...\LocalDumps\java.exe` 需要管理员，当前会话没有权限
  （`访问被拒绝`）。如果本轮再出现 `0xC0000409`，只能从 `events.log` 的退出码和节点日志判断，抓不到 `.dmp`。

## 2. 冒烟：crash ×25（直连，默认线程）

| 项 | 结果 |
| --- | --- |
| 换主 | 25/25 |
| 对账 | `ok=6780 fail=5410 unknown=86 (present 3) rows=33915 lost=0 phantom=0 torn=0 duplicate=0 stray=0`，快照 6785 递增无空洞 |
| 写入恢复 | 5894–9027 ms |
| 挂载 lake | n=26，min 469 / p50 632 / max 1409 ms；前 5 次均值约 640，后 5 次约 919，**无增长趋势** |
| 异常 | 0 次 attaching halt、0 次 `lease taken: 412`、0 次 `exited with -1073740791` |

## 3. 轮次 E：维护中换主 120 分钟（`LAKE_MAINTENANCE=true`）

- 120 分钟、124 次注入；零写错：`ok=354530 fail=18645 unknown=354 (present 161) rows=1773455
  lost=0 phantom=0 torn=0 duplicate=0 stray=0 snapshots=175077 increasing=true gaps=0 ERRORS=0`。
- 写入恢复 p50 / p99 / max（ms）：pause 9196 / 9269 / 9269；blackhole 8557 / 9639 / 9639；
  crash 7285 / 16551 / 16551（1 次异常）；slow-attach 7666 / 26431 / 26431（1 次异常）；
  attach-crash 12675 / 13106 / 13106；s3-outage-30s 33579 / 38442 / 38442；
  partition 146 / 220 / 220；standby 157 / 236 / 236；crash-stay-down 7703 / 8383 / 8383。
- attach 总耗时 p50 2372 / p99 3493 / max 3493 ms（77 次）；其中 `duckdb_start` p50 910、
  **挂载 lake p50 949 / p99 1717 / max 1717**（前 5 次均值约 627、后 5 次约 740，无增长）、sys 99、其余约 400。
- **3 次 attaching halt**（总 attach >4 秒，都是两个节点同时在重启的时刻）：
  term 62 / 63（11:43，对应 slow-attach #92 的 26.4 秒）与 term 66（11:48，对应 crash #97 的 16.6 秒）。
- **维护检查**（跑完停节点，单独 ATTACH 湖，`e-check.out`）：
    - 16 个维护周期里 `sweep_*` 各 ran 16 次；`compact_store`、`delete_orphaned_files`、
      `rewrite_data_files` 各 skipped 16 次。
    - `expire_snapshots`：**ran 1 次、failed 15 次**。失败信息从「commit conflict」变成
      `commit conflict: a concurrent commit moved the head on every attempt; the commit lost the head race 10 times`。
    - 那 1 次成功的回收把快照从约 35.5 万降到 **175,077**（min 179,635 / max 354,711），
      比提交数（37.3 万）少一半，说明 #595 的机制在 Windows 上**能跑通但多数周期仍冲突**。
    - 同周期 `merge_adjacent_files` / `flush_inlined_data` / `cleanup_old_files` 各 ran 1 次。
- **2 次静默崩溃 `0xC0000409`（退出码 -1073740791）**，都是「主节点被暂停 9 秒 → 恢复 → 已经被新主取代（降级）
  → 约 4–5 秒后退出」，维护开启时：
    - 11:01:16，节点 c（pause #51 之后；11:01:09 恢复，11:01:12 降级）
    - 11:34:06，节点 a（pause #83 之后；11:34:01 恢复，11:34:04 降级）
    - `.out` 里只有 `lost term: writer fenced` 的 WARN，没有 hs_err、没有 panic 输出；服务管理器 1 秒后重启。
    - 第一轮/第二轮的静默崩溃发生在「S3 恢复后」，这一轮改为发生在「暂停恢复后」，都和「旧主降级」有关。
    - **没能抓到转储**：WER `LocalDumps` 写在 HKLM 需要管理员，当前会话没有权限；HKCU 的同一路径设置没有生效，
      `C:\Work\dumps` 里没有 `.dmp`。

## 4. 轮次 C：随机混沌 120 分钟（直连）

- 跑了 61 次注入（约 59 分钟）后进入 **attaching halt 循环**，人工中止。零写错（用 duckdb CLI 导出后复算）：
  `ok=169590 fail=19058 unknown=165 (present 70) rows=848300 lost=0 phantom=0 torn=0 duplicate=0
  stray=0 snapshots=169662 increasing=true gaps=0 ERRORS=0`。
- 写入恢复 p50 / p99 / max（ms）：blackhole 8555 / 8788 / 8788；crash-stay-down 8313 / 9355 / 9355；
  crash 7784 / 8419 / 8419；pause 9155 / 9223 / 9223；slow-attach 7957 / 9275 / 9275；
  attach-crash 13575 / 30310 / 30310（1 次 30.3 秒，四次连续故障）；partition 133 / 216 / 216；
  standby 151–161 / 186–214 / 214；s3-outage-30s 33647（只跑到 1 次）。
- attach 总耗时 p50 2706 / p99 3901 ms（39 次）：`duckdb_start` p50 983、**挂载 lake p50 1066 / max 1571**、
  sys 118、其余约 500。**挂载 lake 不随任期增长**（前 5 次均值约 800，后 5 次约 1250，波动但无趋势）。
- **13:11 slow-attach #61 时总 attach 越过 4 秒**，之后 term 48→55，22 次 attaching halt 的循环；
  每次重启的 attach 都在 2.2–3.9 秒（贴着上限），重启重叠时超过 4 秒。
- **0 次 `lease taken: 412`**（`grep -h "lease taken" <WORK>/*.log` 为空）：`d264c76c` 的续约修复有效。
- **0 次 `0xC0000409`**（维护关闭，本轮没出现静默崩溃）。

## 5. 结论

| 第三轮要确认的事 | 结果 |
| --- | --- |
| 冒烟 `lake_mount` 不增长 | 通过：26 次挂载 min 469 / p50 632 / max 1409 ms，无增长趋势 |
| `lease taken: 412` 消失 | 通过：冒烟、E、C 都是 0 次 |
| 快照回收 | **部分通过**：16 个维护周期里 `expire_snapshots` ran 1 次、failed 15 次（`lost the head race 10 times`）；那 1 次把快照从约 35.5 万降到 17.5 万，仍有一半没回收 |
| 静默崩溃 `0xC0000409` | **仍然存在**：E 轮 2 次（节点 c 11:01:16、节点 a 11:34:06），都在「暂停 9 秒 → 恢复 → 降级」之后约 4–5 秒；WER 事件显示 faulting module 都是 `moraine.duckdb_extension+0x4319a5d`（与第二轮同一偏移），转储和定位见第 6 节 |
| 2 小时混沌（闸口 3） | **未通过**：C 在 59 分钟、slow-attach 场景处进入 attaching halt 循环 |

**与第二轮的对比**：第二轮用的 `b20c4052` + 8MB，C 跑满 120 分钟、attach p50 1835 ms、没有 attach halt 循环；
这一轮的 `7297573` 在 Windows 上 attach 总耗时升到 p50 2706 ms（挂载 lake 从约 0.73 秒升到约 1.07 秒，
`duckdb_start` 也从约 0.9 秒升到约 1.0 秒）。第二轮 C 里 slow-attach 的 attach 约 1.8 + 1.5（注入延迟）< 4 秒，
这一轮约 2.7 + 1.5 > 4 秒，于是同一个场景触发 halt。**WAL 回放已经不再增长（`lake_mount` 平稳），
但新扩展把固定开销抬高，4 秒余量又不够了。**

**没能做的**：A（全部场景 ×30，7.8 节标为可选）没跑；C 只跑了 59 分钟，不满足 2 小时条件；
WER 转储需要管理员，静默崩溃仍缺 `.dmp`。


## 6. 静默崩溃的转储与定位（2026-12-09 追加）

打开转储设置时发现：Windows 之前已经把这些崩溃的 minidump 写到了
`C:\Users\crzx_\AppData\Local\CrashDumps`，四个都在：

| 文件 | 时间 | 对应 |
| --- | --- | --- |
| `java.exe.8212.dmp`（9.3 MB） | 11:01:16 | 第三轮 E，节点 c |
| `java.exe.9004.dmp`（9.6 MB） | 11:34:06 | 第三轮 E，节点 a |
| `java.exe.21436.dmp`（9.4 MB） | 02:50:20 | 第二轮 E |
| `java.exe.16620.dmp`（9.6 MB） | 03:26:11 | 第二轮 E |

**WER 事件日志（Application，Event ID 1000）给出故障模块**：

```
Faulting application name: java.exe, version: 21.0.10.0
Faulting module name: moraine.duckdb_extension, version: 0.0.0.0
Exception code: 0xc0000409
Fault offset: 0x0000000004319a5d
```

两次（11:01:13 和 11:34:03）的 **faulting module 和 fault offset 完全相同**（都是
`moraine.duckdb_extension+0x4319a5d`），说明是同一个确定性路径，不是随机的内存破坏。
崩溃都发生在「旧主降级后 3–5 秒、维护开启」，指向 moraine 在 store 关闭/降级后仍在跑的后台任务。

**新的转储设置已经验证生效**：在 `HKLM\...\LocalDumps\java.exe` 配好 `DumpFolder=C:\Work\dumps`、
`DumpType=2`（完整转储）之后，用一个故意 `Environment.FailFast` 的 `java.exe` 试了一次，
`C:\Work\dumps\java.exe.11456.dmp` 正常生成。下一次 0xC0000409 会写完整转储（约 2–4 GB），
可以直接交给 moraine 侧分析。注意这台机器没有装 cdb/windbg，现有 minidump 只能用 WER 事件里的
模块+偏移定位，要栈还需要装调试器或用完整转储。

**复现尝试**：配置好之后又跑了一轮维护开启的 40 分钟混沌（`m4-r3-dump`，40 次注入，零写错）。
这次没有再触发 `0xC0000409`（`C:\Work\dumps` 里没有新转储），但在第 27 次注入（attach-crash）时又进入了
attaching halt 循环（21 次 halt，term 20→43，60 秒无成功写入），之后自行恢复。说明：

- attach 4 秒余量的问题在维护开启时同样会出现；
- `0xC0000409` 不是每次 pause+降级都会触发（E 轮 17 次 pause 里 2 次，这轮 4 次 pause 里 0 次），
  要拿完整转储可能得多跑几轮。
## 7. 原始数据

`C:\Work\slackerdb\poc-runs\m4-r3-smoke`、`m4-r3-E`、`m4-r3-C`。
