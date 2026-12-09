# M4 run m4-1796782376

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| pause | 17 | 是 | 17 | 9196 / 9269 / 9269 | 9542 |  |
| s3-outage-30s | 9 | 是 | 9 | 33579 / 38442 / 38442 | 38607 |  |
| primary-s3-blackhole | 17 | 是 | 17 | 8557 / 9639 / 9639 | 9648 |  |
| attach-crash | 3 | 是 | 3 | 12675 / 13106 / 13106 | 13276 |  |
| standby-crash | 18 | 否 | 0 | 157 / 236 / 236 | 273 |  |
| crash | 15 | 是 | 15 | 7285 / 16551 / 16551 | 16577 |  |
| primary-partition | 19 | 否 | 0 | 146 / 220 / 220 | 1103 |  |
| slow-attach | 9 | 是 | 9 | 7666 / 26431 / 26431 | 26491 |  |
| standby-restart-wiped | 11 | 否 | 0 | 156 / 289 / 289 | 311 |  |
| crash-stay-down | 6 | 是 | 6 | 7703 / 8383 / 8383 | 8410 |  |

提交延迟：p50 51 ms，p99 116 ms，max 1065 ms（354530 个成功事务）

挂载耗时：p50 2372 ms，p99 3493 ms，max 3493 ms（77 次）

看门狗结束进程：{attaching term N took longer than N ms=3, detaching term N took longer than N ms=26}

reconcile: txns ok=354530 fail=18645 unknown=354 (present 161); rows=1773455; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=175077 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
