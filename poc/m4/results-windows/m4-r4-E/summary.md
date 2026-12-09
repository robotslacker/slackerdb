# M4 run m4-1796813742

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| crash-stay-down | 15 | 是 | 15 | 7402 / 8178 / 8178 | 8312 |  |
| standby-crash | 17 | 否 | 0 | 140 / 349 / 349 | 600 |  |
| crash | 10 | 是 | 10 | 8307 / 16973 / 16973 | 17122 |  |
| standby-restart-wiped | 10 | 否 | 0 | 142 / 211 / 211 | 311 |  |
| pause | 14 | 是 | 14 | 9163 / 9303 / 9303 | 9359 |  |
| primary-partition | 13 | 否 | 0 | 143 / 174 / 174 | 417 |  |
| s3-outage-30s | 12 | 是 | 12 | 33531 / 39398 / 39398 | 39457 |  |
| primary-s3-blackhole | 11 | 是 | 11 | 8883 / 9795 / 9795 | 9843 |  |
| attach-crash | 10 | 是 | 10 | 13449 / 15403 / 15403 | 15440 |  |
| slow-attach | 9 | 是 | 9 | 8083 / 14085 / 14085 | 14174 |  |

提交延迟：p50 55 ms，p99 118 ms，max 805 ms（348685 个成功事务）

挂载耗时：p50 2567 ms，p99 4382 ms，max 4382 ms（82 次）

看门狗结束进程：{attaching term N took longer than N ms=2, detaching term N took longer than N ms=23}

reconcile: txns ok=348685 fail=23038 unknown=368 (present 137); rows=1744110; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=177948 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
