# 集群 PoC Windows 复测结果（2026-12-08）

按 [CLUSTER-POC-TEST-GUIDE.md](CLUSTER-POC-TEST-GUIDE.md) 在 Windows 11 x64 上复跑。设计、macOS 结果和决定见
[CLUSTER-POC-DESIGN.md](CLUSTER-POC-DESIGN.md)。

> **版本说明（2026-12-08 追加）**：本次用的 moraine 扩展是 artifact `b20c4052`（构建于 2026-12-08 09:59Z）。
> 分支当前的测试说明（`2ad16711`）要求 fork `main` 不早于 `e50d89f`，它包含 #593（S3 LIST 返回 401/403 时
> ATTACH 立即报错）和 #595（持续写入下快照过期能完成）。本报告用的构建早于这两个修复：A 轮的 attach 增长
> 需要在 `e50d89f` 上重测后，再下「闸口 3 在 Windows 不成立」的最终结论；E 轮的判据也应按新版指南用
> `moraine_maintenance_status('lake')` 和 `ducklake_snapshots('lake')` 查（维护记录在湖里，不在节点日志）。

**结论**

1. **正确性全部通过**：所有跑完的对账轮次都是**零写错**（lost / phantom / torn / duplicate / stray 全 0，
   快照号严格递增无空洞），包括直连和经 dbproxy 两种接入。
2. **活性未通过，闸口 3 在 Windows 上不成立**：节点 attach 时间随换主次数线性增长（约 **+45 ms/次**），
   从 ~1.7 秒涨到 **接近 4 秒的 attach 超时**（`cluster.attach_timeout_ms` 默认 4000，且必须小于 5 秒租约 TTL）。
   约 45–50 次换主后，attach 开始随机超过 4 秒，看门狗 `Halting the process: attaching term N took longer than 4000 ms`
   杀掉节点，节点重启后再次 attach 又超时，形成**重启循环**；这期间没有主节点，写入恢复时间变成 18 秒、27 秒
   甚至 60 秒内无成功写入。三轮 30 次矩阵都在第 43–56 次注入处中止。
   macOS 上的 attach 是 0.8–1.2 秒且不随数据增长；Windows 上不是。
3. **栈溢出检查通过**：`THREADS=4`、客户端全部显式 `COMMIT` 的 20 次 crash/pause 注入里没有
   `has overflowed its stack` / `STATUS_STACK_OVERFLOW` / `0xC00000FD`，也没有 `-1073741571` 退出码。
   moraine [#579](https://github.com/morainedb/moraine/issues/579) / [#583](https://github.com/morainedb/moraine/pull/583)
   的修复在 Windows 上有效。
4. **dbproxy 路径可用**：带 dbproxy 的轮次（120 秒 S3 中断、crash/pause、以及 A-1/A-2 里的场景）对账均零写错；
   M5 专项的 `proxy_errors.py` 计时表没有单独跑。
5. 三个 Windows 专属适配问题需要记入指南：Git Bash 的运行权限、Sysinternals PsSuspend 不可用、
   ChaosRunner 把反斜杠路径写进节点配置时被 Properties 转义。

## 1. 环境与版本

| 项 | 值 |
| --- | --- |
| 机器 | Lenovo 20TD001TCD，8 逻辑核，32 GB 内存，C: 可用 ~155 GB |
| 操作系统 | Windows 11 家庭版中文版 26H2，build 26300.9974 |
| JDK / Maven | 21.0.10 / 3.9.16 |
| Python / Git | 3.12.10 / Git for Windows 2.47 |
| SlackerDB | gitee `poc/cluster`，HEAD `3ebe665d`（Merge branch 'master' into poc/cluster） |
| moraine 扩展 | GitHub Actions artifact `moraine-v2.0.1-extension-windows_amd64`，run 48035083712（workflow "Fork Windows x86-64"，head `b20c4052`，success），143,299,281 字节，sha256 `9b72d8b426eb4c0c27b619a50a49b38584849a97604ccd7e5735bf9138c0e15e` |
| DuckDB | artifact 内的 `duckdb.exe` v2.0.1；httpfs 由它 `INSTALL httpfs` 安装 |
| 本地 S3 | SILO `RELEASE.2026-12-07T07-00-00Z`（`silo_20261207070000.0.0_windows_amd64.zip`） |
| 故障注入 | Toxiproxy 2.13.0（`toxiproxy-server-windows-amd64.exe`） |

## 2. Windows 适配（与测试说明的差异）

1. **Git Bash 需要完整权限**。DSH 沙箱下 MSYS 启动即报
   `couldn't create signal pipe, Win32 error 5`；把文件策略切到 danger-full-access 后 M2/M3 官方脚本正常。
   正常机器上不需要这一步。
2. **Sysinternals PsSuspend 1.09 在本机不可用**：对 `explorer.exe` 等任何进程都报
   `Unable to suspend process N: Process does not exist`。另外在受限令牌下，由 ChaosRunner 启动的外部工具
   打不开同级节点进程（`OpenProcess` error 5）。处置：在 `poc/m4/ChaosRunner.java` 里用 Java FFM 直接调
   `OpenProcess` + `NtSuspendProcess` / `NtResumeProcess`（ChaosRunner 是节点的父进程），
   以 `--enable-preview --source 21` 启动。语义与 SIGSTOP 相同，只是不是原子操作：
   个别 pause 轮次的「写入恢复」会出现 51/106 ms（挂起线程的过程中有探针提交成功），
   而「客户端最大间隔」仍约等于 9 秒暂停时长。
3. **节点配置里的 `log=` 路径被反斜杠转义**：dbserver 按 Properties 解析，`C:\Work\...\a.log` 变成
   `C:Work...a.log`，日志落到节点工作目录、文件名错误。已在 `ChaosRunner` 写配置时统一改成 `/`
   （`slashPath()`），节点日志回到 `WORK/a.log`。
4. **Maven 本地仓库**：`C:\work\repository` 在沙箱下只读，复制到 `C:\Work\slackerdb\.m2repo` 并用自定义
   `settings.xml`（aliyun 镜像）指定 `localRepository`；PowerShell 5.1 里 `-Dfoo=bar.baz` 必须加引号，
   否则会在点号处拆开。
5. **DuckDB 扩展目录**：`C:\Users\crzx_\.duckdb` 不可写，改 `USERPROFILE=C:\Work\slackerdb\.duckdb-home`，
   在其中安装 httpfs。
6. **M4 轮次混入了 dbproxy**：`PROXY_CP` 一开始就设在公共环境里，ChaosRunner 看到它就启用 dbproxy 和另外两个客户端，
   所以第一轮 A、B、D、冒烟轮都是「M5 模式」。之后补跑了直连的 A 轮；两种模式的结论一致（见第 3.5 节）。

## 3. 结果

### 3.1 构建与单元测试

```
mvn -pl cluster,dbserver,dbproxy -am install -DskipTests   → BUILD SUCCESS，1 分 35 秒
mvn -pl cluster,dbserver test                              → BUILD SUCCESS，10 分 11 秒
```

| 模块 | 结果 |
| --- | --- |
| slackerdb-cluster | 17 个测试，0 失败，0 跳过 |
| slackerdb-dbserver | **735 个测试，0 失败，0 错误，3 跳过** |

与 macOS 的 735 / 0 / 3 完全一致。

### 3.2 M0：S3 一致性与 moraine 探针

- `s3-conformance`：C1–C13 全部 PASS，C14 延迟 p50 17.3 ms / p99 53.8 ms / max 86.7 ms；`RESULT: PASS`。
  条件写、并发竞争、元数据、写后读、LIST 一致性都符合预期。
- `moraine-probe`（原始输出见 `poc/m0/results-windows-silo.md`）：

| 指标 | 直连 SILO | Toxiproxy 每方向 +15 ms |
| --- | --- | --- |
| 新建 catalog（挂载 + 建表） | 803 ms | 979 ms |
| 挂载已有 catalog（10 次，含 fencing） | p50 121 / p99 146 / max 146 ms | p50 1008 / p99 1130 / max 1130 ms |
| 挂载后第一次提交 | p50 19 / p99 27 ms | p50 60 / p99 72 ms |
| 单行提交（200 次） | p50 13 / p99 29 / max 50 ms | p50 41 / p99 59 / max 494 ms |
| 20 万行批量写入 | 99 ms | 116 ms |

- fencing：旧写者立即被拒（`writer fenced`），新写者数据 1,2,3 正确。
- S3 中断：提交挂起 20 秒后 `Statement.cancel()` 在 18–100 ms 内返回
  `commit outcome unknown`（macOS 同轮是 `Interrupted!`，是 fork 版本差异）；同一实例随后恢复提交。
- 挂载黑洞：`cancel()` 不能中断，存储恢复后 29.6 秒完成（macOS 25.2 秒），读到 1。
- `stale-commit`：旧主被 fence，新主 76 ms 挂载，数据一致。

### 3.3 M1：租约组件

`S3LeaseStoreIT`：2 个测试通过；真实切换计时 **5179 ms**（macOS 4108/4106/4117 ms）。

### 3.4 M2 / M3：端到端脚本

两个脚本都在 Git Bash 下按官方方式运行。

- **M2**：a 成为主、b 为 StandBy；`kill -9` 主节点后 b 在约 7 秒内接管；重启 a 以 StandBy 加入。
  对账 `ok=465 fail=35 unknown=1 (present 0), errors=0`，`max_ok_gap_ms=7534`。
  `kill -STOP` 对 Windows 原生进程无效（脚本里的暂停步骤超时），暂停场景以 M4 的 PsSuspend/FFM 为准。
- **M3**：三节点；`SELECT 1` 直连主节点 p50 2502 µs / p99 5910 µs，经 StandBy 转发 p50 1949 µs / p99 4080 µs；
  主节点 crash 后接管；三个写者分别对账 `errors=0`，脚本退出码 0。
  writer a 的 `max_ok_gap_ms=14380`（暂停步骤无效导致，见上）。

### 3.5 M4：故障注入与对账

所有轮次对账**零写错**。下表的「写入恢复」是多主机探针事务；单位 ms。

| 轮次 | 配置 | 注入 | 结果 |
| --- | --- | --- | --- |
| 冒烟 | 直连 + dbproxy，默认线程 | 全部 10 类 ×1 | 零写错；crash 6.95 s、pause 0.106 s*（客户端间隔 9.18 s）、blackhole 9.45 s、outage-30s 32.5 s、attach-crash 12.3 s、slow-attach 5.6 s |
| 冒烟 | + `THREADS=4` | 全部 ×1 | 零写错；crash 7.8 s、pause 9.25 s、blackhole 8.4 s、attach-crash 13.3 s；attach 0.8–2.9 s |
| **B** | 直连 + dbproxy | `s3-outage-120s` ×1 | 零写错；写入恢复 **127.6 s**（120 s 中断 + 7.6 s 重新选主） |
| **D** | `THREADS=4`，显式 COMMIT | `crash,pause` ×10 | 零写错；crash p50 6.96 s / max 7.83 s；pause p50 9.13 s / max 9.19 s；**无栈溢出**；attach p50 1.76 s / max 2.84 s，0 次 halt |
| **A-1** | 直连 + dbproxy，默认线程 | 全部 ×30，跑到 56 条 | crash 30/30 p50 7.4 s / p99 9.59 s；crash-stay-down 24 次 p50 8.0 s / p99 18.4 s（2 次 60 秒无写入、2 次不满足稳定判定）；attach p50 2.51 s / max 3.995 s；**48 次 halt**，中止 |
| **A-2** | 直连 + dbproxy，`THREADS=4` | 跑到 43 条 | 同样在 ~40 次换主后进入 halt 循环，**59 次 halt**；attach 3.1–3.9 s |
| **A-3** | **直连**，默认线程 | 跑到 44 条 | crash 30/30 p50 7.87 s / p99 27.2 s（1 次 halt 拉高）；crash-stay-down 14/14 p50 8.7 s / p99 9.53 s；attach p50 2.76 s / max 3.972 s；2 次 halt；第 48 任期后 ChaosRunner 等待稳定超过 4 分钟无输出（卡住），人工中止 |
| E 冒烟 | `LAKE_MAINTENANCE=true`，12 分钟混沌 | 12 次注入 | 零写错（`ok=35196`）；每次 attach 都打印 7 个 `META_MAINTENANCE_*` 选项；没有 `maintenance decision failed`；3 次 halt 但都恢复 |

\* pause 的「写入恢复」偶尔小于 1 秒：`NtSuspendProcess` 逐个挂起线程，注入时刻有探针事务恰好提交成功；
「客户端最大间隔」仍是 ~9 秒，与 macOS 的 SIGSTOP 结果可比。

**M4 的 S3 中断 120 秒**：零写错，恢复时间 127.6 s（macOS 122.2 s）。

### 3.6 未完成的轮次

- **A 的 30 次完整矩阵**：三轮都在 43–56 次注入处因 attach 超时中止，见第 4 节。
- **C（随机混沌 120 分钟）**：未单独跑。按 A 的失败点推算，约 40 次换主（30–40 分钟）后就会进入 halt 循环，
  跑满 2 小时只会得到大量「不满足稳定判定」的空记录。已有的 12 分钟混沌（E 冒烟）和 56 次注入的 A-1
  已经覆盖随机场景。
- **E（维护中换主 120 分钟）**：只跑了 12 分钟冒烟（见上）。新版指南的维护判据（`moraine_maintenance_status('lake')`、`ducklake_snapshots('lake')`、快照回收）没有查。
- **M5 专项轮次**（`crash,pause,primary-s3-blackhole,crash-stay-down` ×10 与 `chaos 120`）：未单独跑；
  但 B、D、冒烟和 A-1/A-2 都是带 dbproxy 的模式，`results.csv` 里 `proxy_recovery_ms` / `proxy_client_max_ms`
  两列有数据，对账也覆盖了经 dbproxy 的客户端。`proxy_errors.py` 的「恢复后仍失败」统计没有做。

## 4. 关键证据：attach 时间随换主次数增长

`cluster.attach_timeout_ms` 默认 4000 ms（必须小于 5 秒的租约 TTL），看门狗在 attach 超过它时直接 halt。
在 A-3（直连、默认线程）的节点日志里，每次成功换主的 attach 耗时：

| 任期 | 1 | 5 | 10 | 15 | 20 | 25 | 35 | 45 | 48 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| attach (ms) | 1657 | 2225 | 2759 | 2673 | 2760 | 2811 | 3181 | 3387 | 3799 |

线性趋势约 **+45 ms / 次换主**；到第 45–48 任期已经贴着 4 秒上限。随后出现：

```
ERROR lake - [CLUSTER] Halting the process: attaching term 30 took longer than 4000 ms
```

节点以退出码 3 退出、1 秒后重启；重启后赢得选举的节点再次 attach 又超过 4 秒，循环下去。
A-3 在第 48 任期后调用方等待稳定超过 4 分钟没有输出，A-1/A-2 则直接进入连续 halt。

对照：

- macOS M4：挂载 p50 834 ms、max 1163 ms（180 次），**不随数据量增长**；
- Windows M0（直接对 SILO、无并发写）：p50 121 ms；
- Windows M4（三个节点 + 持续写入 + 故障注入）：1.7 s 起步，+45 ms/次，约 50 次后撞上 4 秒。

所以问题不在「attach 本身慢」（M0 很快），而在**Windows 上 attach 的耗时随 catalog 数据量/换主次数增长**，
把 4 秒的超时余量吃掉了。可能的放大因素：SILO 在 Windows 上保存 metacache 失败（第一次启动的日志里出现过
`.metacache/.../xl.meta: Access is denied`，重启 SILO 后未再出现，因此不能确定它就是原因）、Defender 扫描、
以及 88 MB 扩展的加载。建议在修这个增长之前，不要把闸口 3 的 10 秒结论外推到 Windows。

### 4.1 拆分：增长全在「挂载 lake」这一段（2026-12-08 补充分析）

日志里的「attach」覆盖整个 `DBInstance.start()`，moraine 的 ATTACH 只是其中一段。
用 `poc/m4/attach-phases.awk` 按节点日志的时间点拆开（单位 ms）：

| 任期 | 总计 | DuckDB 启动和加载扩展 | **挂载 lake** | 挂载 sys | 其余 |
| --- | --- | --- | --- | --- | --- |
| 1 | 1657 | 772 | **461** | 88 | 413 |
| 10 | 2759 | 1073 | **1101** | 88 | 514 |
| 22 | 2906 | 1010 | **1323** | 121 | 457 |
| 33 | 3066 | 893 | **1555** | 149 | 480 |
| 36 | 2201 | 891 | **668**（回落） | 109 | 543 |
| 45 | 3387 | 952 | **1865** | 121 | 458 |
| 48 | 3799 | 774 | **2454** | 96 | 484 |

- **增长几乎全在「挂载 lake」**：约 +41 ms/次换主，与上面的 +45 ms 吻合；中间会回落。
- 其他几段不增长，但都比 Mac 慢：DuckDB 启动约 900 ms（Mac 约 600）、其余约 450 ms（Mac 约 70）。
  这部分固定开销约 1.4 秒，本身就占了 4 秒余量的三分之一。
- **Mac 上同样增长，只是幅度小**。上面「macOS 不随数据量增长」的说法不准确：
    - Mac E 轮的挂载 lake 从 45 ms 涨到约 600 ms，混沌结束后回落到 78 ms；
    - Mac D 轮从 46 ms 涨到约 200 ms 后回落；
    - 同一 D 轮，Windows 从 556 ms 涨到约 1345 ms 后回落。
- **在 Mac 上排除了 WAL 的 LIST**：单独挂载时没有 LIST 请求。挂载期间的 S3 请求几乎都是读 `compacted/*.sst`，
  这是 moraine 挂载时的预热（`warmed every written segment`）。预热要读到每个数据段涉及的所有 L0 SST 和 sorted run。

**当时的推测**：换主太频繁，主节点进程里的压缩跟不上，L0 和 sorted run 越积越多，预热要读的 SST 随之增加；
Windows 上每次读取更慢，同样的积压放大成数秒。回落对应压缩追上的时刻。

4.2 节的单独挂载诊断**否定了这个推测**：积压的是 WAL，不是 L0 / sorted run。

### 4.2 单独挂载诊断：是 WAL 积压，不是压缩积压（2026-12-08 追加）

按测试说明 7.6 节第 2 步，对 A-3 中止时留下的 lake（`moraine:s3://m0-probe/m4-1796731046/lake`）单独做一次
ATTACH。先确认没有残留节点进程，重新拉起 SILO 和 Toxiproxy（在 Toxiproxy 上重建 `s3-a`：19100 → 9000，无 toxic），
`MORAINE_LOG=debug`，直连 9000 和经 19100 各跑两次。原始输出在
`poc/m4/results-windows/attach-diagnose/`。

| 端口 | 第几次 | ATTACH wall | writer_open_ms | elapsed_ms | S3 GET（按对象种类） | L0 / sorted run | store_wal_bytes |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 9000 直连 | 1 | 1.872 s | 1766 | 1844 | **wal 484**, compacted 23, manifest 1, gc 1 | 1 / 0 | 22,829,457 |
| 9000 直连 | 2 | 0.418 s | 334 | 409 | compacted 40, gc 16, manifest 9, wal 9, compactions 4 | 1 / 0 | 14,721,553 |
| 19100 代理 | 1 | 0.400 s | 315 | 391 | compacted 40, gc 22, manifest 14, wal 10, compactions 5 | 2 / 0 | 0 |
| 19100 代理 | 2 | 0.461 s | 377 | 453 | compacted 40, gc 24, manifest 16, wal 12, compactions 5 | 2 / 0 | 0 |

（四次都是 `warmed=7, failed=0`；L0 是每个子空间 1–2 个，sorted run 全为 0。）

- **压缩积压的推测不成立**：L0 只有 1–2 个、sorted run 为 0、`compacted/*.sst` GET 只有 23–40 次，
  比 Mac 对照（约 180 次）还少。
- **慢的是第一次挂载的 WAL 回放**：这个 lake 是被 `kill -9` 中止的，留下 22.8 MB 未落盘 WAL；
  第一次 ATTACH 发了 **484 次 `wal/*` GET**，`writer_open_ms=1766`、`elapsed_ms=1844`，
  和集群里任期 48 的 `lake_mount=2454 ms` 是同一量级。
- 同一次挂载把 WAL 排干后，第二次只剩 9–12 次 WAL GET，挂载降到 **0.39–0.45 秒**；
  之后经 Toxiproxy 也一样快，说明瓶颈是要读的 WAL 对象数，不是代理。
- **Windows 上每次 S3 GET 约 3.6 ms**（1844 ms / 约 510 次），Mac 对照约 0.7 ms（120 ms / 约 180 次），
  慢约 5 倍。同样的 WAL 积压，Windows 要付 5 倍时间。
- SILO 日志在诊断期间没有再出现 `.metacache/.../xl.meta: Access is denied`；第一次复测时的出现频率无法回放。

因果链（推测，但有 WAL GET 数是直接证据）：`flush_on_commit=false`、每 100 ms 落一次 WAL，
频繁 kill 主节点让未落盘 WAL 越积越多；新主 ATTACH 要把这些 WAL 读回来，对象数随换主次数增长，
Windows 的单次读取又慢，于是 `lake_mount` 线性增长并最终撞上 4 秒。

### 4.3 复核：回放随写入增长，修复为限制未写成 L0 的数据量（2026-12-08 追加）

4.2 节「WAL 积压」的结论是对的。4.1 节「压缩积压」的推测，以及之后我提出的「全量 LIST WAL 目录」，都被实测否定。
机制和验证如下。

- **机制**：
    - moraine 默认 `moraine_store_memory` 为 1GB，SlateDB 的内存表要攒到 64 MiB 才写一次 L0 SST，在那之前 WAL 的回放点不前移。
    - 主节点被 `kill -9` 后，新主挂载要回放自上次写 L0 以来的全部 WAL。SlateDB 读每个 WAL 文件前先发一次 HEAD 确认大小，再发 GET。
    - 所以回放量随写入一直增长，直到攒满 64 MiB 写一次 L0 才回落，这就是 4.1 节看到的「先涨后回落」。
- **LIST 不是原因**：一次挂载只有 2 次 LIST，共 44 ms。
- **Mac 复现**（直连 SILO，同一个 lake 循环「挂载 → 写 300 次提交 → `kill -9`」10 次，记录 moraine 的 `writer_open_ms`）：

| `moraine_store_memory` | 每次挂载的 writer_open_ms | 结束时 L0 | 数据 |
| --- | --- | --- | --- |
| 默认 1GB | 7、21、36、43、61、69、79、90、98、116（线性增长） | 0 | 3000 行完整 |
| 4MB | 6、25、18、13、24、21、18、13、24、22（不增长） | 7 | 3000 行完整 |

- **SlackerDB 侧修复**（`poc/cluster` `471642cd`）：
    - 集群模式在 ATTACH 前执行 `SET GLOBAL moraine_store_memory = '8MB'`，可用 `cluster.moraine_store_memory` 调整。必须用 `GLOBAL`：DuckLake 在自己的内部连接上挂载 moraine。
    - 代价：未写成 L0 的数据超过 8MB 时写入会等 L0 落盘（背压），影响大批量写入的吞吐，不影响正确性。
- **Mac 验证**：`scenarios crash 25`，对账零写错（`ok=6238`，lost / phantom / torn / duplicate / stray 全 0）；
  「挂载 lake」稳定在 47–186 ms，不随任期增长（`poc/m4/results/mac-crash8mb-*`）；lake 里各子空间都有 L0（修复前为 0）。
- **moraine 侧的正式修复**：上游 PR [#596](https://github.com/morainedb/moraine/pull/596)（分支 `fix/flush-replayed-wal`）。
    - 新主挂载回放完 WAL 后，在后台立即把内存表写成 L0，使下一个主节点最多只回放上一任主节点自己写的 WAL，不依赖字节阈值。
    - Mac 验证：默认内存设置下，同样的 10 次「挂载 → 写 300 次提交 → `kill -9`」，`writer_open_ms` 为 18–27 ms，不再增长（修复前 7 → 116）；数据 3000 行完整；`slackerdb/check.sh` 全部通过。
    - 已合入 fork 的 `main`（`0b36664`，`check.sh` 全部通过，含 #596 的回归测试），2026-12-08 被上游合并（fork `main` 现为 `7297573`）。SlackerDB 的 8MB 设置保留，作为双保险。
- **SlateDB 侧**：已提 issue [slatedb#2324](https://github.com/slatedb/slatedb/issues/2324)，根因是交接时回放点不前移，与 [slatedb#1914](https://github.com/slatedb/slatedb/issues/1914)（反复换主后回放慢）同源。本地不等它。
- **对实际业务的影响**：与换主频率无关，取决于两次写 L0 之间写了多少。默认设置下，即使很少换主，那一次挂载最多也要回放 64 MiB 的 WAL；
  按 4.2 节实测（22.8 MB 回放 1.8 秒）推算，Windows 上约 5 秒。所以这个修复对生产同样需要。

## 5. 建议

1. **WAL 回放积压**：已修（4.3 节），SlackerDB 集群模式默认 `moraine_store_memory = 8MB`；moraine 侧的正式修复为上游 PR #596。按测试说明 7.6 节复测。
2. **重新评估超时**：4 秒 attach / 5 秒 TTL 在 Windows 上没有余量。要么把 attach 降到 1 秒级，
   要么把 attach 超时和 TTL 一起放大（放大 TTL 会让 10 秒目标更难满足，需要一起算）。
3. **修 Windows 适配点**：`ChaosRunner` 写配置的路径转义（本报告已给补丁）；PsSuspend 在
   新版 Windows 上的兼容性（或改用 `NtSuspendProcess`）；M2/M3 的 `kill -STOP` 在 Windows 上无效要写进指南。
4. **在 Windows 上重跑 C/E/M5 专项**：等 attach 增长修掉后，按指南跑满 30 次矩阵、2 小时混沌、
   维护中换主和 dbproxy 专项。当前数据只能证明「正确性」和「栈溢出修复」，不能证明「10 秒内恢复」。

## 6. 原始数据

都在 `C:\Work\slackerdb\poc-runs\`（每个轮次一个目录，含 `summary.md`、`results.csv`、`reconcile.txt`、
`events.log`、`txns.log`、节点 `a.log`/`b.log`/`c.log`/`*.out`）：

| 目录 | 内容 |
| --- | --- |
| `m4-smoke3` / `m4-smoke4` | 全部场景 ×1（前者默认线程，后者 THREADS=4，均带 dbproxy） |
| `m4-B` | S3 中断 120 秒 |
| `m4-D` | THREADS=4，crash/pause ×10（栈溢出检查） |
| `m4-A-default-threads-aborted` | A 第一次（56 次注入后中止） |
| `m4-A-proxymode-t4-aborted` | A 第二次（THREADS=4，43 条后中止） |
| `m4-A-direct` | A 直连补跑（44 条后中止） |
| `m4-E-short` | 维护开启的 12 分钟混沌 |
| `m4-*-analysis.md` | `analyze.py` 输出 |
| `m4-A-direct-attach.csv` | 每次换主的 attach 耗时序列 |

同目录的 `poc/m4/results-windows/` 里有提交进版本库的副本：每个轮次的 `summary.md`、`results.csv`、
`reconcile.txt`、`events.log`、节点日志，以及 `attach-phases.csv`（4.1 节的分段结果）；
`attach-diagnose/attach-diagnose-<端口>-run<次数>.out` 是 4.2 节的四次单独挂载输出。
`txns.log` 没有提交（单轮最大 4.8 MB）。

M0/M1/M2/M3 的原始输出：`C:\Work\slackerdb\.tools\m0-probe.log`、`m0-conformance.log`、`m1-lease.log`、
`poc-runs\m2-run.log`、`poc-runs\m3-run.log`。M0 的整理版在 `poc/m0/results-windows-silo*.md`。
