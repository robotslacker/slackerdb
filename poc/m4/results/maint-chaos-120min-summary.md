# M4 run m4-1796718622

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| primary-partition | 12 | 否 | 0 | 119 / 214 / 214 | 306 |  |
| standby-crash | 21 | 否 | 0 | 139 / 214 / 214 | 308 |  |
| crash | 13 | 是 | 13 | 5977 / 6744 / 6744 | 6752 |  |
| crash-stay-down | 10 | 是 | 10 | 5721 / 6561 / 6561 | 6562 |  |
| standby-restart-wiped | 15 | 否 | 0 | 136 / 333 / 333 | 430 |  |
| pause | 12 | 是 | 12 | 9127 / 9289 / 9289 | 9348 |  |
| slow-attach | 11 | 是 | 11 | 6051 / 6811 / 6811 | 6912 |  |
| s3-outage-30s | 11 | 是 | 11 | 31686 / 36893 / 36893 | 36899 |  |
| attach-crash | 7 | 是 | 7 | 11451 / 11779 / 11779 | 11961 |  |
| primary-s3-blackhole | 13 | 是 | 13 | 6823 / 8777 / 8777 | 8839 |  |

提交延迟：p50 13 ms，p99 109 ms，max 206 ms（360972 个成功事务）

挂载耗时：p50 952 ms，p99 2551 ms，max 2551 ms（78 次）

看门狗结束进程：{detaching term N took longer than N ms=24}

reconcile: txns ok=360972 fail=12701 unknown=299 (present 110); rows=1805410; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=361101 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
