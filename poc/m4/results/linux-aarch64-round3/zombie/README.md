# Linux AARCH64 第三轮 M5-G：StandBy 僵尸现场（2026-12-09）

`poc/cluster` `5ac32722` + moraine `7297573` 的 M5-G（经 dbproxy 混沌 120 分钟）进行到第 90 分钟时，
节点 b 出现「活着但不服务、也不退出」：

- 16:19:52 节点 b 重启后，15433 端口仍然 `LISTEN`（见 `m4r3-M5G-zombie-ss.txt`，pid 249328）；
- 间隔 5 秒的两份 `jstack`（`m4r3-M5G-zombie-1.jstack`、`m4r3-M5G-zombie-2.jstack`）都是 94 个线程，
  **没有任何 PG/Postgres 线程**，主线程停在 `Sleeper.sleep` 的 `TIMED_WAITING`；
- 节点日志停在 16:19:52 的 `Standby listener opened`，之后不再写；进程不退出，服务管理器不会重启它；
- 当时它还是租约持有者，dbproxy 报 `primary b at 127.0.0.1:25433 is unreachable (Connection reset)`。

按测试说明 7.8 节的要求：先取两份 jstack、`ss -ltnp`，然后在 16:27 `kill -9`；服务管理器拉起后
16:27–16:28 集群恢复，混沌继续。影响为 2 条 `not steady`，其余注入正常；M5-G 仍跑满 120 分钟、零写错。

背景与完整结果：`poc/m4/results-linux-aarch64-3rd.md`。原始日志在工作站的
`poc-runs/linux-aarch64-round3/results/logs/`。

## 分析（2026-12-09，依据同目录上一级的 `m4r3-M5G/events.log`、`b.log` 与本目录 jstack）

- **集群没有停写，b 也不是租约持有者**。时间线：16:19:41 `primary-s3-blackhole #93` 给主节点 b（t71）
  的 S3 加黑洞 → 16:19:49 b 降级超过 5 秒自行 halt（`exited with 3`）→ 16:19:51 重启（pid 249328），
  **此时黑洞还在** → 16:19:54 撤掉黑洞 → 16:19:56 a 接任 t72，之后 c 接任 t73，写入正常。
  受影响的只是「经 b 的探测」：`probe via b: 08001 Connection 尝试逾时` 连续 4 分半，#95、#96 两次 `not steady`。
  dbproxy 的 `primary b ... unreachable` 是 #93 换主那几秒里的旧视图。
- jstack 里 b 是一个各线程都正常的 StandBy：`lease-b` 在两次 tick 之间空闲（CPU 3 秒，说明一直在跑），
  `cluster-role` 队列为空，`cluster-standby-15433` 在 `accept()`。日志在 `Standby listener opened` 之后没有
  任何 `[LEASE]` 行，即从未竞选。
- 由此推断：**这个进程读租约一直失败**（读失败只记 DEBUG，所以日志为空）。`leader()` 因此为空，StandBy 对每条连接
  最多等 `forward_wait_ms`（10 秒），探测的 `loginTimeout=3` 先到，表现为 `08001` 超时；租约过期后它也不会竞选。
  16:27 重启后同一个 toxiproxy 端口立即正常（随后 16:27:45 赢得 t74），问题在旧进程内的 S3 客户端，而不是链路。
- 三轮里「主节点在 S3 黑洞期间重启」约 45 次，只有这一次卡住：是一个低概率的竞态，具体卡在 S3 客户端的哪一步，
  现有日志无法确定。

## 专项复测（2026-12-09 晚）

在 `a0fd3a76`（含 `1eab3285` 的租约存储失败日志/客户端重建/静默 300 秒退出）上按 7.8 节跑了
100 次 `primary-s3-blackhole`（约 28 分钟）：零写错、`not steady` 0 次、`has not answered` 0 次，
租约短暂失败都在约 1.3 秒内自愈，**没有复现这个僵尸**。详见 [TARGETED-RETEST.md](TARGETED-RETEST.md)。
