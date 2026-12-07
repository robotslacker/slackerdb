# M4 run m4-1796644494

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| crash | 30 | 是 | 30 | 6122 / 7095 / 7095 | 7205 |  |
| pause | 30 | 是 | 28 | 9117 / 9195 / 9195 | 9453 | {not steady=2} |
| primary-s3-blackhole | 30 | 是 | 30 | 7592 / 8064 / 8064 | 8229 |  |
| primary-partition | 30 | 否 | 0 | 227 / 396 / 396 | 341 |  |
| s3-outage-30s | 30 | 是 | 30 | 36739 / 37697 / 37697 | 37862 |  |
| attach-crash | 30 | 是 | 30 | 11723 / 12338 / 12338 | 12559 |  |
| slow-attach | 30 | 是 | 30 | 6551 / 7368 / 7368 | 7598 |  |
| standby-crash | 30 | 否 | 0 | 304 / 418 / 418 | 689 |  |
| standby-restart-wiped | 30 | 否 | 0 | 314 / 433 / 433 | 455 |  |

提交延迟：p50 125 ms，p99 270 ms，max 580 ms（285369 个成功事务）

挂载耗时：p50 834 ms，p99 1150 ms，max 1163 ms（180 次）

看门狗结束进程：{detaching term N took longer than N ms=60}

reconcile: txns ok=285369 fail=19859 unknown=839 (present 124); rows=1427465; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=285495 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
