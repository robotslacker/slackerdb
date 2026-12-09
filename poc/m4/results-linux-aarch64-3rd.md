# Linux AARCH64 第三轮复测结果（SILO · 2026-12-09）

按 [CLUSTER-POC-TEST-GUIDE.md](CLUSTER-POC-TEST-GUIDE.md) 第 7.8 节执行：`poc/cluster` `5ac32722`
（含 `d264c76c` 租约续约修复），moraine `7297573` 的 linux_arm64 CI 构建
（artifact 16238951346，sha256 `989facf9b34617c90bb9fd5eb4f85c6bca4142bd9c4c6f7c2e47a4d5d9fb340b`）。
机器 `node41`（Rocky Linux 9.5，aarch64，64 vCPU / 251 GiB）。

## 结论

- **闸口 3 的「连续 2 小时」在 Linux AARCH64 上达成**：C（直连混沌 120 分钟）和 M5-G（经 dbproxy
  混沌 120 分钟）都跑满 2 小时，零写错；E（维护中换主 120 分钟）也跑满。
- **8MB WAL 修复有效**：五轮合计约 604 万行、约 121 万次成功提交，挂载 2.0–2.8 秒，没有一次
  `attaching ... longer than 4000 ms`；`lake_mount` 0.33–1.07 秒，首尾均值仅 +50–160 ms。
- **租约续约 412 修复有效**：E/C/M5-F/M5-G 全部 0 次 `lease taken: 412`。
- **dbproxy 与直连一致**：M5-F、M5-G 的写入恢复、客户端间隔、失败 SQLSTATE 分布都相同。
- **仍未解决**：
  1. `expire_snapshots` 在持续写入下失败：E 轮 1 小时后 15 个周期全部 `commit conflict ... lost the head
     race 10 times`，只有 12:25 混沌停止后成功一次（`expired 180105 snapshots`）。上游
     [#609](https://github.com/morainedb/moraine/issues/609) 跟踪；Windows 第三轮同样复现。
  2. StandBy 僵尸复现：M5-G 第 90 分钟节点 b 监听仍在但 jstack 无 PG 线程、进程不退出；按 7.8 节
     取两份 jstack + 监听状态后 kill，恢复。

## 关键数字

| 轮次 | 结果 |
| --- | --- |
| 构建 / 单测 | 41 秒；738 运行 / 0 失败 / 0 错误 / 3 跳过 |
| M1 | 2 个通过，切换 4195 ms |
| 冒烟 crash×25 | 零写错（rows=33200）；attach p50 2012 ms；`lake_mount` 0.33–0.52 s 无增长；`l0_ssts=4`、`store_wal_bytes≈5.7 MB`；0 halt、0 lease 412 |
| E（维护 120 min） | 零写错（ok=357569，rows=1,788,755）；crash 7277/8338、pause 9173/9276、blackhole 8439/9042；attach-crash 13.0–14.0 s；挂载 p50 2312 / p99 2626 ms；0 attaching halt；0 lease 412；**expire 在线仍失败** |
| C（混沌 120 min） | 零写错（ok=345354，rows=1,727,635）；crash 7338/7830、pause 9153/9226；attach-crash 13.0–14.1 s；挂载 p50 2243 / p99 2587 ms；0 attaching halt；0 lease 412 |
| M5-F（dbproxy 四场景×10） | 零写错（rows=155,815）；直连与 dbproxy 完全相同（crash 7275/7582、pause 9157/9306 vs 9156/9269、blackhole 8326/9199 vs 8326/9198、crash-stay-down 7323/8120 两边相同）；0 lease 412 |
| M5-G（dbproxy 混沌 120 min） | 零写错（ok=467131，rows=2,336,805）；dbproxy 与直连一致；挂载 p50 2234 / p99 2799 ms；0 attaching halt；0 lease 412；1 次 StandBy 僵尸（已捕获并恢复） |

## attach 稳定性

| 轮次 | 任期数 | `lake_mount` 首 10 次均值 → 后 10 次均值 | attach p99 / max |
| --- | --- | --- | --- |
| 冒烟 | 26 | 397 → 444 ms | 2392 ms |
| E | 80 | 522 → 578 ms | 2626 ms |
| C | 86 | 474 → 570 ms | 2587 ms |
| M5-F | 41 | 362 → 470 ms | 2353 ms |
| M5-G | 84 | 517 → 624 ms | 2799 ms |

修复前基线（`c407fe58` + `b20c405`）C/E 的挂载 p99 是 3994 / 3932 ms，并在 60–70 分钟后进入
attaching halt 循环；本轮没有一次 attaching halt。

## 快照过期（E 轮）

- 1 小时后 15 个维护周期全部失败：`commit conflict: a concurrent commit moved the head on every attempt;
  the commit lost the head race 10 times`。
- 12:25（混沌停止、对账阶段）成功一次：`expired 180105 snapshots`；结束时快照 177,668（min 180,105 /
  max 357,772），成功事务 357,569 —— 快照约为提交数一半，但不是在线回收的结果。
- `flush_inlined_data`、`merge_adjacent_files`、`sweep_*`、`cleanup_old_files` 正常执行；
  `rewrite_data_files`、`compact_store`、`delete_orphaned_files` 按默认配置 skipped。

## StandBy 僵尸（M5-G）

- 16:19:52 节点 b 重启后 15433 仍在 LISTEN，`jstack` 94 个线程中没有 PG/Postgres 线程，主线程在
  `Sleeper` 中 TIMED_WAITING，日志停在 16:19:52；同时它占着租约。
- 按文档取两份 jstack、`ss -ltnp` 后 kill -9；服务管理器拉起，16:27–16:28 恢复，混沌继续。
- 影响 2 条 `not steady`，其余注入正常。

## 原始数据

工作站 `poc-runs/linux-aarch64-round3/results/`：`work/m4r3-*/`（summary、results.csv、reconcile.txt、
events.log、节点日志、`attach-phases.csv`）、`logs/`（构建、单测、console、attach-diagnose、
maint-history、zombie jstack 等）、`m4r3-*.tar.gz`。完整报告：
`poc-runs/linux-aarch64-round3/LINUX-AARCH64-RETEST3-REPORT.md`（不在本仓库）。

## 建议

1. 闸口 3 的 Linux AARCH64 2 小时条件可标记为通过。
2. 继续反馈 `expire_snapshots` 的持续写入竞争；工程化阶段可用「维护时短暂暂停写入」规避。
3. 继续定位 StandBy 僵尸，并给服务管理器加主动健康检查。
