# M4 Windows 轮次原始输出（2026-12-08）

每个目录是一次 M4 运行，来自 `ChaosRunner`：

- `summary.md`：按场景汇总的写入恢复、客户端最大间隔、经 dbproxy 的对应值；
- `results.csv`：每次注入一行；
- `reconcile.txt`：对账结论与问题明细；
- `events.log`：注入、恢复、进程启停；
- `a.log` / `b.log` / `c.log`：三个节点的日志（含 `Node X is primary for term N (attach M ms)`）；
- `a.out` / `b.out` / `c.out`：节点进程的标准输出；
- `a.conf` / `b.conf` / `c.conf`：节点配置（凭据来自环境变量，不在文件里）；
- `attach-phases.csv`：用 `poc/m4/attach-phases.awk` 把每次换主的 attach 拆成
  `file,term,attach,duckdb_start,lake_mount,sys_mount,rest`（毫秒），按 term 排序。

`txns.log`（每个事务一行，最大 4.8 MB）没有提交，需要时用同样的参数重跑或向作者索取。

| 目录 | 内容 |
| --- | --- |
| `m4-smoke3` | 全部 10 类场景 ×1，默认线程，带 dbproxy |
| `m4-smoke4` | 全部 10 类场景 ×1，`THREADS=4`，带 dbproxy |
| `m4-B` | `s3-outage-120s` ×1 |
| `m4-D` | `THREADS=4`，`crash,pause` ×10（栈溢出检查） |
| `m4-E-short` | `LAKE_MAINTENANCE=true` 的 12 分钟混沌 |
| `m4-A-default-threads-aborted` | 30 次矩阵第一次，56 次注入后因 attach 超时中止 |
| `m4-A-proxymode-t4-aborted` | 30 次矩阵第二次（`THREADS=4`），43 条后中止 |
| `m4-A-direct` | 30 次矩阵直连补跑，44 条后中止；`attach.csv` 是每次换主的 attach 耗时序列 |
| `attach-diagnose/` | 对 `m4-A-direct` 留下的 lake 单独 ATTACH 的四次输出（9000 直连 / 19100 代理各两次），见测试说明 7.6 节第 2 步 |

`attach-diagnose/` 里的 `.out` 依次是：ATTACH 的 `Run Time`、按对象种类分组的 S3 GET 请求数、
moraine 的 info 日志（`writer_open_ms` / `elapsed_ms` / `warmed=`）和每个子空间的 `l0_ssts` / `sorted_runs`。
第一次（9000 run1）读 484 个 `wal/*` 对象、耗时 1.84 s；WAL 排干后降到 0.4 s，说明积压的是 WAL 而不是
L0 / sorted run（详见报告 4.2 节）。

结论和 attach 时间增长的证据见 `docs/CLUSTER-POC-WINDOWS-RESULTS.md`。

## 第二轮（8MB `moraine_store_memory` 修复后）

修复是 `poc/cluster` `471642cd`；本目录的 `m4-fix-*` 都是在这个修复之后跑的：

| 目录 | 内容 |
| --- | --- |
| `m4-fix-smoke` | 冒烟 `crash` ×25，默认线程；挂载 lake 466–1086 ms，不随任期增长 |
| `m4-fix-D` | `THREADS=4`，`crash,pause` ×10；0 次 halt，无栈溢出 |
| `m4-fix-A` | 全部场景 ×30，直连，默认线程；300 次注入全部完成，零写错；`attach-phases.csv` 是 211 次挂载的分段 |
| `m4-fix-C` | 随机混沌 120 分钟，127 次注入，零写错 |
| `m4-fix-E` | 维护开启的 120 分钟混沌；`e-check.out` 是跑完后对湖的维护状态/快照检查 |
| `m4-fix-M5F` | 经 dbproxy 的 `crash,pause,blackhole,crash-stay-down` ×10，零写错 |

- `m4-fix-*-analysis.md` 是 `analyze.py` 输出，`m4-fix-M5F-proxy-errors.md` 是 `proxy_errors.py` 输出。
- `m4-fix-A` 的 `txns.log`、`rows.csv`、`snapshots.csv` 没有提交（分别为 21 MB / 9.5 MB / 0.85 MB）；
  程序内对账在 68 万行时读超时，`reconcile.txt` 是用这三个文件 + `reconcile_post.py` 复算的。
- `m4-fix-E/e-check.out`：16 个维护周期里 `sweep_*` 都 ran，**`expire_snapshots` 16 次全部 failed**
  （`commit conflict`，#595 的签名），快照 36.2 万个没有回收——本轮扩展 `b20c4052` 早于 #595。

结论见 `docs/CLUSTER-POC-WINDOWS-RETEST2.md`。

## 第三轮（moraine `7297573` + 租约续约修复 `d264c76c`）

| 目录 | 内容 |
| --- | --- |
| `m4-r3-smoke` | 冒烟 `crash` ×25；挂载 lake p50 632 / max 1409 ms，无增长；0 次 412、0 次静默崩溃 |
| `m4-r3-E` | 维护开启的 120 分钟混沌；`e-check.out` 里 `expire_snapshots` ran 1 / failed 15，快照 17.5 万；2 次 `0xC0000409`（暂停恢复后降级） |
| `m4-r3-C` | 随机混沌，59 分钟后进入 attaching halt 循环中止；0 次 `lease taken: 412`；`m4-r3-C/rows.csv` 等未提交，`reconcile.txt` 是导出后复算的 |

- 第三轮的问题和结论见 `docs/CLUSTER-POC-WINDOWS-RETEST3.md`。
## 第四轮（`c08bb10d` 挂载上限加倍 + 含 #610 修复的扩展）

| 目录/文件 | 内容 |
| --- | --- |
| `m4-r4-smoke` | 冒烟 `crash` ×25；lake p50 891 / max 1503 ms；0 次 412、0 次 0xC0000409 |
| `m4-r4-slowmachine` | `slow-machine` ×3，验证挂载上限 8→16→32 秒加倍；写入恢复 43.1 / 43.4 / 60.8 秒 |
| `m4-r4-C` | 混沌 120 分钟、117 次注入，零写错；attaching halt 2 次（第三轮 22 次）；412=0、0xC0000409=0 |
| `m4-r4-E` | 维护 120 分钟、121 次注入，零写错；**0xC0000409 = 0**（第三轮 2 次）；`e-check.out` 里 expire_snapshots ran 1 / failed 15（#609 未修） |
| `perf-C.csv` | C 轮 `typeperf` 采样（java / silo CPU、磁盘） |

结论见 `docs/CLUSTER-POC-WINDOWS-RETEST4.md`。