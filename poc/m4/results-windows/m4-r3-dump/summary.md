# M4 run m4-1796794924

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| s3-outage-30s | 5 | 是 | 5 | 33036 / 33726 / 33726 | 33801 |  |
| standby-restart-wiped | 4 | 否 | 0 | 145 / 180 / 180 | 341 |  |
| primary-partition | 2 | 否 | 0 | 124 / 227 / 227 | 336 |  |
| crash | 5 | 是 | 5 | 6916 / 8621 / 8621 | 8655 |  |
| pause | 4 | 是 | 4 | 9178 / 9181 / 9181 | 9342 |  |
| standby-crash | 5 | 否 | 0 | 139 / 504 / 504 | 557 |  |
| attach-crash | 3 | 是 | 3 | 12797 / 13429 / 13429 | 13498 | {no write within 60 s=1} |
| slow-attach | 7 | 是 | 7 | 7696 / 8401 / 8401 | 8491 |  |
| crash-stay-down | 3 | 是 | 3 | 8310 / 8522 / 8522 | 8589 |  |
| primary-s3-blackhole | 2 | 是 | 2 | 8613 / 9217 / 9217 | 9285 |  |

提交延迟：p50 50 ms，p99 119 ms，max 713 ms（103106 个成功事务）

挂载耗时：p50 2498 ms，p99 3153 ms，max 3153 ms（30 次）

看门狗结束进程：{attaching term N took longer than N ms=21, detaching term N took longer than N ms=7}

reconcile: txns ok=103106 fail=12901 unknown=114 (present 33); rows=515695; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=103150 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
