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

第三轮的两个已经提交到仓库：`poc/m4/results-windows/m4-r3-E/dumps/`（附 README，第二轮的两个仍在本地）。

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

## 7. 复核（Mac，2026-12-09）

### 7.1 C 轮的 halt 循环：整机变慢，加上 4 秒硬上限

- 挂载各阶段是**一起**变慢的，包括不经过 moraine 的 `duckdb_start`（新建 DuckDB 实例、加载扩展）和 `rest`（确认任期、开监听）：

  | 轮次 | attach p50 | duckdb_start | lake_mount | rest |
  | --- | --- | --- | --- | --- |
  | 第二轮冒烟 | 1960 | 752 | 763 | 293 |
  | 第三轮冒烟 | 2044 | 870 | 644 | 369 |
  | 第二轮 C | 1839 | 668 | 712 | 283 |
  | 第三轮 C | 2706 | 983 | 1066 | 457 |

  冒烟两轮几乎相同，所以新扩展本身没有把挂载变慢多少。第三轮 C 里各阶段随时间一起上涨（`duckdb_start` 750 → 1145，`rest` 276 → 595），这是机器整体变慢，原因从日志里看不出来。
- 13:12:52 起是 21 次连续的 `attaching term N took longer than 4000 ms`：
  - 每次 `duckdb_start` 约 2 秒、`lake_mount` 约 1.8 秒，正好越过 4 秒；
  - 每 9 秒有一个节点上任、被 halt、再重启，重启 JVM、加载 92 MB 扩展又让机器更忙；
  - 集群一直没有主，停不下来。
- **这暴露的是设计问题**：
  - 挂载看门狗的初衷是抓「挂载卡死不返回」（凭据错误时的无限重试）；
  - 挂载期间租约线程照常续约，`confirmPrimary` 也会复读确认，所以「`attach_timeout` 必须小于租约 TTL」并不是安全上的要求；
  - 4 秒的硬上限把「健康但稍慢」的挂载也杀掉了，机器一慢就从「换主稍慢」变成「永远没有主」。
- **已修复：挂载上限按需加倍**（`poc/cluster` `c08bb10d`）。
  - 机制：
    - 租约记录里增加 `confirmed`（本任期的持有者已确认成为主）和 `attach_limit_ms`（本任期允许的挂载时间）；
    - 赢得新任期时，如果上一任没能确认（挂载超时被结束、挂载中崩溃），本任期的上限是上一任的两倍，封顶 `cluster.attach_timeout_max_ms`（默认 60 秒）；
    - 有一任确认成为主之后，回到 `cluster.attach_timeout_ms`（默认 4 秒）。
  - 计数存在租约对象里，所以被结束的进程不需要再写任何东西，重启也不会丢。挂载期间租约照常续约、确认时会复读租约，所以上限超过租约 TTL 不影响安全；原来「attach 上限必须小于 TTL」的规则已经去掉。
  - 效果：机器多慢都总有一次挂载能完成。正常情况下（挂载 < 4 秒）行为不变。
  - **Mac 验证**：ChaosRunner 新增专项场景 `slow-machine`，给所有节点的 S3 加 250 ms 延迟后杀掉主节点，延迟持续 60 秒。

    | 对照 | 结果 |
    | --- | --- |
    | 关掉加倍（`ATTACH_TIMEOUT_MAX_MS=4000`，等同旧行为） | term 2–7 每次都在 4 秒处被 halt，60 秒内一直没有主，撤掉延迟后才恢复（62 秒）。与 Windows C 轮一致 |
    | 加倍（默认） | 3 次都按 4 → 8 → 16 秒加倍，第三任在 12.9–15.9 秒内完成挂载，写入 42–44 秒恢复，延迟期间就有了主 |
    | 之后的 crash ×3 | 上限回到 4 秒，5.2–6.1 秒恢复，与以前相同 |
    | attach-crash ×3 / slow-attach ×3 | 11.0–11.3 秒 / 6.0–6.2 秒，与以前相同 |

    全部零写错。
  - 单元测试：加倍与封顶、确认后复位、旧格式租约（没有这两个字段）按「未确认」处理。
- 「为什么 Windows 会整体变慢」仍然没查清，下次跑 C 轮时请用 `typeperf` 记录各进程的 CPU 与磁盘。

### 7.2 快照过期：持续高频写入下，大批量过期仍然落不了地（上游问题，Mac 已复现）

Windows E 轮 `expire_snapshots` 16 次失败 15 次（`lost the head race 10 times`）。在 Mac + SILO 上用同一扩展（`7297573` 的代码）复现：
- 先用一个写入线程持续写入（4 行一次的内联 INSERT，与 ChaosRunner 相同）；
- 积累出一个有大量快照的湖；
- 再在另一个连接上一边写入一边 `ducklake_expire_snapshots(older_than => now())`。

| 积压 | 写入速度 | 结果 |
| --- | --- | --- |
| 3 万快照 | 82 次/秒 | 成功，299 ms |
| 17.3 万快照 | 82 次/秒 | **失败**：1.8–2.7 秒内输掉 10 次（与 Windows 报错相同）；去掉 8MB 设置照样失败 |
| 17.3 万快照 | 21 次/秒 | 成功，1.3 秒，期间来了 33 次提交（计划确实被复用了） |

- 上游合并的 #595 让失败后的重试不必重新扫描，但每次尝试（校验持有的计划并提交）的耗时随计划大小增长。只要写入间隔比这个耗时短，每次都会被抢先，最多 10 次后放弃。
- 积压一旦失败，下一次维护要过期的更多，越滚越大：Windows E 轮唯一成功的一次也只回收了一半。
- 不是 8MB 设置引起的，也不是内联数据导致计划无法复用（只有 INSERT 时不产生内联 key 的写）。
- **SlackerDB 侧的缓解**（待验证）：让每次维护的选择小一些。默认是每 10 分钟或每 2 万个快照一次、过期 1 小时以前的快照，Windows 上每秒约 50 次提交时，每次要过期 2–3 万个快照。可以试 `lake.moraine.option.MAINTENANCE_AFTER_SNAPSHOTS=2000`（同时设 `MAINTENANCE_KIND`）。
- **moraine 侧**：需要上游让维护提交在持续写入下也能落地，例如在同一进程的提交队列里给准备好的维护批次让路，而不是靠乐观重试去和写入者抢。已提上游 issue [#609](https://github.com/morainedb/moraine/issues/609)（2026-12-09）。

### 7.3 静默崩溃 `0xC0000409`

- 本轮的两次（11:01:16 节点 c、11:34:06 节点 a）都是 pause 恢复后被 fence（`writer fenced`）、实例停止（`Server stopped`）约 6 秒后退出。第二轮是 S3 恢复后。共同点是：维护开启，且刚降级的旧主在关闭实例。
- 没有任何输出、没有 `hs_err`，这符合 MSVC 发布版里 `abort()`/`std::terminate` 的表现，比如后台线程有 C++ 异常没被捕获。
  - 一个可疑点是 moraine 的维护线程 `MaintenanceScheduler::Loop()`：它只捕获 `std::exception`，而且 catch 块里还会再调用 `WriteMoraineLog(db_, …)`。实例在关闭时如果这里再抛异常，就会逃出线程。
  - 这只是推测，要有转储才能确认。（转储分析见 7.4：推测的位置不对，但方向对，问题确实在维护线程。）
- Mac 上维护开启跑了 pause / blackhole / s3-outage-30s 各 8 次，没有复现：没有 134 退出，16 次都是正常的看门狗 halt；对账零写错。
- Windows 正在开着转储重跑。
- 2026-12-09 追加：WER 事件日志给出了故障模块——两次都是 `moraine.duckdb_extension+0x4319a5d`、`0xC0000409`；Windows 之前已经把四次崩溃的 minidump 收集在 `%LOCALAPPDATA%\CrashDumps`，转储设置也已验证（详见第 6 节）。

## 8. 原始数据

`C:\Work\slackerdb\poc-runs\m4-r3-smoke`、`m4-r3-E`、`m4-r3-C`、`m4-r3-dump`（转储复现尝试）。

### 7.4 转储分析：维护线程 join 了自己

用 Python 标准库直接解析了两个 minidump，再对照同一个 CI artifact（sha256 `f841a704…`）的反汇编和 `.pdata` 定位函数。两个转储的结论完全相同。

1. **退出方式**：异常参数是 `0x7`（`FAST_FAIL_FATAL_APP_EXIT`），即 `abort()`。不是栈溢出，也不是内存越界。
2. **崩溃前在传播的 C++ 异常**（从栈上 `0xE06D7363` 异常记录里的 ThrowInfo 读出类型）：
   - 先有一个 `duckdb::Exception`：维护 pass 的提交失败（栈上有 `"Failed to commit"`；节点已被 fence），被捕获了；
   - 然后是 **`std::system_error`，错误码 36 = `resource_deadlock_would_occur`**。MSVC 的 `std::thread::join()` 只在「线程 join 自己」时抛出这个错误码。
3. **所在线程**：栈底是 moraine 的 `MaintenanceScheduler::Loop()`（引用 `"scheduled"`），往上是：
   - `RunPass()`（引用 `"maintenance pass ( ) completed"`）；
   - `RunDuckLakeStep()`（`expire_snapshots`、重试）；
   - `ResolveLakeName()`（`duckdb_databases()`）。

   抛出 `system_error` 的函数和 `MaintenanceScheduler::Stop()` 的结构一致（加锁 → 设置 `stopping_` → `notify_all` → 比较线程 id → `_Thrd_join`）。
4. **过程**（moraine `crates/moraine-duckdb/cpp/maintenance.cpp`）：
   - `~MaintenanceScheduler()` 调用 `Stop()`，`Stop()` 会 `thread_.join()`。
   - 这次析构发生在维护线程自己身上，于是 join 自己，抛出 `system_error`。析构函数不允许抛异常，所以触发 `std::terminate`，最终 `abort()`。
   - 为什么析构在维护线程上：
     - 维护 pass 用自己的 `duckdb::Connection` 持有数据库；
     - SlackerDB 降级时关掉了所有连接，pass 的连接成了 `DatabaseInstance` 的最后一个持有者；
     - pass 结束（被 fence 的提交重试完）时，数据库就在维护线程上析构，连带析构了调度器。
   - 这解释了为什么崩溃总在降级后 3–8 秒，并且只在维护开启时出现。
5. **moraine 本来有防护**（`MaintenanceLifecycle::OnConnectionClosed`）：最后一个非维护连接关闭时，在关闭它的线程上先 `Stop()`。但它在两种情况下会跳过：
   - 关闭时还看得到另一个活着的非维护连接。多个连接在不同线程上**同时**关闭时，每个都看到对方还活着，结果谁都不处理。SlackerDB 降级时就是多个线程并发关闭连接，日志里有成串的「Rollback before reuse failed … Connection will be retired」。
   - 期间有新的非维护连接打开过。

   这两种情况都可能让防护失效，具体是哪一种还没定。
6. **Mac 上没有复现**：在 17 万快照的湖上开着维护、保持写入，再在 3 个线程上同时关闭全部连接，试了 3 次，进程都正常存活。另外 24 次维护开启的故障注入也没有出现 abort。
   - 这个问题在 libc++/libstdc++ 下同样会 terminate（SIGABRT，134），只是时序更难碰上。
7. **影响**：崩溃的是已经降级的节点，服务管理器会把它重启成 StandBy，对换主和数据都没有影响（两轮 E 都零写错）。这是 moraine 的缺陷，已提上游 issue [#610](https://github.com/morainedb/moraine/issues/610)（2026-12-09）：在调度器自己的线程上析构时不能 join，并且要保证 `Loop()` 之后不再访问已释放的对象。

### 7.5 后续（2026-12-09）：#610 根因更正与修复

- **根因更正**：不是「多个连接同时关闭」，DuckDB 的连接关闭是串行的。真正的原因是 DuckLake 的内部连接：
  - DuckLake 给每个事务开一个内部连接，维护 pass 的这个连接常在 DuckDB 工作线程上打开，moraine 把它误当成主机连接；
  - 它在事务结束时于维护线程上关闭。主机已经关闭全部连接时，这次关闭被当成「最后一个主机连接关闭」，于是在维护线程上停止调度器、join 自己，进程中止。
- **Mac 上已稳定复现**：修复前 3 次中 3 次中止，报错与 Windows 转储一致（`thread::join failed: Resource deadlock`）。
- **修复**：上游 PR [#612](https://github.com/morainedb/moraine/pull/612)，上游 e2e 全过。已 cherry-pick 到 fork 的 `poc-slackerdb`（`7a0560e`，`check.sh` 全过）。
- **当前测试轮次**：用的扩展不含这个修复，降级节点偶尔的 `0xC0000409` 仍按已知问题记录次数。
- **#609**：设计（维护连输几次后独占一次进程内提交闸门）已贴到 issue 征求维护者意见，未实现。
