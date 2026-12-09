# M4 结果（Linux AARCH64 · SILO · 2026-12-09，8MB 修复前基线）

`node41`（Rocky Linux 9.5，aarch64，64 vCPU / 251 GiB），SILO `RELEASE.2026-12-07T07-00-00Z`
（`linux_arm64`）单节点、Toxiproxy 2.13.0、三个 dbserver 节点都在本机。moraine 扩展用 GitHub
Actions artifact `moraine-v2.0.1-extension-linux_arm64`（run 48040312253 / artifact 16158822321，
head `b20c4052`，sha256 `57fba76c…a9690d`）。

**版本定位**：SlackerDB 是 `c407fe58`，**早于** `471642cd`（集群模式
`moraine_store_memory = '8MB'`）；moraine 是 `b20c405`，早于当前要求的 `0b36664`。所以这份是
**修复前基线**：它给出 Linux AARCH64 的数据正确性、M0–M3、A/B/D、M5-F 结论，并复现 C/E/G 的
attach 超时墙；C/E/G 的「连续 2 小时」不能作为修复后的判据，需要在 `471642cd` + `0b36664` 上重跑。

## 结论

- **零写错**：所有轮次（A/B/C/D/E/M5-F/M5-G）的 lost / phantom / torn / duplicate / stray 全 0，
  快照号严格递增无空洞；合计约 470 万行逐事务对账。
- **单一故障换主 ≤ 10 秒**：A 轮最差 pause 写入恢复 p99 9333 ms；`attach-crash`（连续故障）
  13.3–13.9 秒，按决定单独记录。B 轮 S3 中断 120 秒恢复 122.8 秒（含中断）。D 轮 `THREADS=4`、
  显式 `COMMIT` 无栈溢出（10 个 137、3 个 143，无 139/134）。
- **8MB 修复前的 attach 墙在 Linux AARCH64 上复现**：挂载从 1.9 秒涨到 3.99 秒，轮次 C 在 62 分钟、
  轮次 E 在 70 分钟、M5-G 在 58 分钟后触发
  `Halting the process: attaching term N took longer than 4000 ms`，候选主节点反复 halt/重启，
  集群间歇性无主。根因与 Windows 第一轮相同（新主回放上次写 L0 以来的 WAL，回放量随写入增长），
  不是 AARCH64 特有的新缺陷。修复后的 Windows 第二轮（`67d7cd64`）挂载稳定在 p50 1870 ms、不再增长；
  Linux AARCH64 的挂载起点更高（约 1.9 秒），修复后余量更小，**必须重跑 C/E/G 确认**。
- **M5 经 dbproxy 与直连一致**：F 轮四个场景各 10 次，经 dbproxy 的写入恢复与直连几乎相同；
  `crash-stay-down` 经 dbproxy 的「恢复后仍失败」为 0。
- **维护与快照过期**：E 轮维护记录可查（11 步/周期，`moraine_maintenance_status('lake')`），换主后继续；
  运行满 1 小时后 `expire_snapshots` 每次 `commit conflict`（`b20c405` 早于 #595），快照不回收——
  与 Windows 第二轮相同，需在 `0b36664` 上重测。
- **新观察：StandBy 僵尸**（M5-G，01:59–02:13）：节点 b 重启后以 StandBy 打开监听，但 PG/集群监听
  线程不再服务，连接返回 `08001`，进程仍存活且不退出（服务管理器不会重启）。人工 `kill -9` 后恢复。
  需要单独跟踪。

## 关键数字

| 轮次 | 结果 |
| --- | --- |
| M0 | S3 一致性 13 PASS + 1 INFO；moraine 挂载 p50 161 ms、单行提交 p50 20 ms；fencing 生效 |
| M1 | `S3LeaseStoreIT` 2 个通过；真实切换 4235 ms |
| M2 / M3 | 通过；M3 三个写者 ok=368/427/422，errors=0，最大成功间隔 8.1–13.3 秒 |
| A：全部场景 ×30 | 300 次注入，零写错（ok=133215 fail=58600 unknown=1022，rows=668265，snapshots=133655）；pause p99 9333 ms；attach p50 2411 / max 3302 ms |
| B：`s3-outage-120s` ×1 | 零写错；写入恢复 122757 ms（含 120 秒中断） |
| D：`THREADS=4`，crash,pause ×10 | 零写错；crash 7288–7519 ms、pause 9149–9424 ms；无栈溢出 |
| C：混沌 120 分钟 | 90 次注入；62 分钟后 attach 越线，18 条 not steady/no write；零写错（rows=1033765，snapshots=206755）；attach p50 2900 / p99 3994 ms；345 行 attaching halt |
| E：维护中换主 120 分钟 | 95 次注入；70 分钟后同样越线；零写错（rows=1103895，snapshots=220796）；attach p50 2704 / p99 3932 ms；1 小时后 expire 全部失败 |
| M5-F：dbproxy + 4 场景 ×10 | 零写错（rows=148685）；crash 7245/7914（直连=经 dbproxy），pause 9165/9243 vs 9137/9198，blackhole 8579/9250 vs 8600/9365，crash-stay-down 7780/8281 两边相同；经 dbproxy「恢复后仍失败」0 |
| M5-G：经 dbproxy 混沌 120 分钟 | 72 条记录、26 条 not steady；零写错（rows=1051350，snapshots=210272）；58 分钟后 attach 越线；期间一次 StandBy 僵尸（人工恢复） |

## attach 增长的证据（轮次 C）

| 时刻 | 挂载耗时最大值 |
| --- | --- |
| 21:14（开跑） | 1903 ms |
| 21:42 | 3808 ms |
| 22:12 | 3801 ms |
| 22:19–22:33 | 3849 / 3953 / 3994 ms |

22:16:48 起出现 `Halting the process: attaching term N took longer than 4000 ms`。运行结束后用
DuckDB CLI 只读挂载同一个湖，moraine 报 `elapsed_ms=5219`，直接坐实挂载超过 4 秒上限。

## 后续

1. **重跑 C/E/G**：在 Linux AARCH64 上用 `471642cd` + moraine `0b36664`（或同一 fork `main` 的
   linux_arm64 构建；b20c405 的 CI 有 arm64 artifact，0b36664 需要确认）重跑 120 分钟混沌、维护轮次
   和 M5，按测试说明 7.6 节交回 `attach-phases.csv`，确认「挂载 lake」不随任期增长。
2. **快照回收**：在 `0b36664` 上重测轮次 E 的 `expire_snapshots`。
3. **StandBy 僵尸**：记录 jstack/日志，排查「监听线程消失但进程不退出」的路径；服务管理器至少应有
   主动健康检查。
4. 如果 Linux 的 attach 起点确实比 Windows 高，修复后仍接近 4 秒，再评估 attach 超时与租约 TTL 的
   重新标定（`cluster.attach_timeout_ms` 必须小于 5 秒 TTL）。

## 原始数据

本次复测的原始数据交付在工作站的 `poc-runs/linux-aarch64/`：`results/logs/`（构建、单元测试、
M0–M5 每轮 console/analysis/proxy-errors、维护记录）、`results/work/m4-*`、`results/work/m5-*`
（`summary.md`、`results.csv`、`reconcile.txt`、`events.log`、节点日志与 `.out`、dbproxy 日志）、
按轮次打包的 `results/m4-*.tar.gz`、`results/m5-*.tar.gz`。完整报告：
`poc-runs/linux-aarch64/LINUX-AARCH64-RETEST-REPORT.md`（不在本仓库）。
