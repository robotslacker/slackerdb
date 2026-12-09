# Linux AARCH64：StandBy 僵尸专项测试（2026-12-09）

按 `poc/cluster` 测试说明 7.8 节执行：`poc/cluster` `a0fd3a76`（含 `1eab3285` 的租约存储失败日志 /
S3 客户端重建 / 静默 300 秒退出），moraine 扩展不变（`7297573` artifact 16238951346，sha256
`989facf9…`）。构建 40.7 秒；`mvn -pl cluster test` 24 个通过。

## 命令与时长

```bash
WORK=<目录Z> java --enable-preview --source 21 -cp "$CP" ChaosRunner.java scenarios primary-s3-blackhole 100
```

17:59:34 开始，18:27:17 结束，约 **28 分钟**（100 次，每次约 16 秒）。

## 结果

| 判据 | 结果 |
| --- | --- |
| 零写错 | **通过**：`ok=43714 fail=19521 unknown=600 (present 499); rows=221065; lost=0 phantom=0 torn=0 duplicate=0 stray=0; ERRORS=0`（退出码 0） |
| 没有卡住的 StandBy | **通过**：`events.log` 中 `not steady` **0 条** |
| 租约恢复 | `reaches the lease store again` **96 次**，每次约 1.25–1.41 秒；`rebuilds its lease store client` **0**；`has not answered` **0** |
| 原因（只记录） | `cannot reach the lease store` 共 **196 行**（a 62 / b 67 / c 67），全部是 1 秒 `ApiCallTimeoutException`，随后 1.3 秒左右恢复 |
| 换主 | 100/100；写入恢复 p50 **8388** / p99 **9693** / max **9738 ms**（全部 < 10 秒） |
| 挂载 | p50 2138 / p99 2530 / max 2688 ms；`lake_mount` 340–861 ms，首 10 次均值 408、后 10 次 468 ms，**无增长** |
| halt | detaching 100（每次 blackhole 旧主降级超时，设计内），**attaching 0** |
| `lease taken: 412` | **0** |

## 结论

- **专项判据全部通过**：100 次 primary-s3-blackhole 零写错、没有 `not steady`、没有 `has not answered`；
  租约存储的短暂不可达都在 1.3 秒左右自愈，没有触发客户端重建（30 秒阈值）。
- **本轮没有碰到 StandBy 僵尸**。文档估计这种重启约 1/45 概率，100 次约有九成机会碰到一次；
  碰不到不算失败。现场守护脚本只在 18:27:41 之后（ChaosRunner 已停机、三个节点都已退出）误报 3 次
  capture，没有 jstack（监听进程已不存在），不是僵尸。
- 按测试说明，专项通过后可以继续跑全量的冒烟、E、C、M5-F、M5-G；本轮按要求只做约 30 分钟的专项。

## 原始数据

`poc-runs/linux-aarch64-zombie/results/`：`summary.md`、`results.csv`、`reconcile.txt`、`events.log`、
`a/b/c.log`、`a/b/c.out`、`attach-phases.csv`、`m4z-blackhole-console.log`、`m4z-blackhole-analysis.md`、
`m4z-blackhole-watch.log`（端口守护记录）。
