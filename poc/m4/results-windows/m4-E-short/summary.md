# M4 run m4-1796731946

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| pause | 3 | 是 | 3 | 9232 / 9874 / 9874 | 9942 |  |
| slow-attach | 1 | 是 | 1 | 5973 / 5973 / 5973 | 6063 |  |
| standby-restart-wiped | 2 | 否 | 0 | 126 / 169 / 169 | 303 |  |
| s3-outage-30s | 2 | 是 | 2 | 32691 / 34792 / 34792 | 34944 |  |
| primary-s3-blackhole | 1 | 是 | 1 | 10467 / 10467 / 10467 | 10656 |  |
| attach-crash | 2 | 是 | 2 | 12335 / 12440 / 12440 | 12570 |  |
| primary-partition | 1 | 否 | 0 | 201 / 201 / 201 | 315 |  |

提交延迟：p50 61 ms，p99 140 ms，max 590 ms（35196 个成功事务）

挂载耗时：p50 2330 ms，p99 3859 ms，max 3859 ms（10 次）

看门狗结束进程：{detaching term N took longer than N ms=3}

reconcile: txns ok=35196 fail=1745 unknown=44 (present 13); rows=176045; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=35214 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
