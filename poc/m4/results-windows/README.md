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
