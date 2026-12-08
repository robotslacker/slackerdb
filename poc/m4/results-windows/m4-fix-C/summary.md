# M4 run m4-1796743503

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| pause | 17 | 是 | 17 | 9145 / 9248 / 9248 | 9368 |  |
| primary-s3-blackhole | 17 | 是 | 17 | 7437 / 8518 / 8518 | 8557 |  |
| standby-restart-wiped | 11 | 否 | 0 | 128 / 190 / 190 | 307 |  |
| slow-attach | 15 | 是 | 15 | 6723 / 7667 / 7667 | 7836 |  |
| crash | 18 | 是 | 18 | 6622 / 7355 / 7355 | 7517 |  |
| attach-crash | 9 | 是 | 9 | 11860 / 21046 / 21046 | 21113 |  |
| crash-stay-down | 11 | 是 | 11 | 7013 / 7302 / 7302 | 7352 |  |
| primary-partition | 13 | 否 | 0 | 104 / 222 / 222 | 310 |  |
| standby-crash | 12 | 否 | 0 | 117 / 172 / 172 | 304 |  |
| s3-outage-30s | 4 | 是 | 4 | 32542 / 33479 / 33479 | 33489 |  |

提交延迟：p50 50 ms，p99 107 ms，max 9068 ms（373380 个成功事务）

挂载耗时：p50 1835 ms，p99 2454 ms，max 2454 ms（94 次）

看门狗结束进程：{attaching term N took longer than N ms=1, detaching term N took longer than N ms=21}

reconcile: txns ok=373380 fail=20066 unknown=403 (present 168); rows=1867740; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=373550 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
