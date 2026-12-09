# M4 run m4-1796806308

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| standby-crash | 7 | 否 | 0 | 128 / 218 / 218 | 329 |  |
| primary-s3-blackhole | 13 | 是 | 13 | 8938 / 10840 / 10840 | 10859 |  |
| crash-stay-down | 16 | 是 | 16 | 7689 / 16696 / 16696 | 16792 |  |
| crash | 13 | 是 | 13 | 7288 / 17682 / 17682 | 17754 |  |
| slow-attach | 13 | 是 | 13 | 8174 / 8786 / 8786 | 8831 |  |
| primary-partition | 12 | 否 | 0 | 160 / 240 / 240 | 316 |  |
| s3-outage-30s | 15 | 是 | 15 | 33930 / 38658 / 38658 | 38760 |  |
| attach-crash | 10 | 是 | 10 | 13749 / 16349 / 16349 | 16414 |  |
| pause | 9 | 是 | 9 | 9161 / 9203 / 9203 | 9335 |  |
| standby-restart-wiped | 9 | 否 | 0 | 140 / 224 / 224 | 321 |  |

提交延迟：p50 52 ms，p99 118 ms，max 9141 ms（334826 个成功事务）

挂载耗时：p50 2751 ms，p99 4370 ms，max 4370 ms（90 次）

看门狗结束进程：{attaching term N took longer than N ms=2, detaching term N took longer than N ms=28}

reconcile: txns ok=334826 fail=24707 unknown=383 (present 113); rows=1674695; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=334941 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
