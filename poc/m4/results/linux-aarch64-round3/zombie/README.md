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
