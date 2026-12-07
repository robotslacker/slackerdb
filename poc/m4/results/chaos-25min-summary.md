# M4 run m4-1796655230

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| pause | 3 | 是 | 3 | 9089 / 9226 / 9226 | 9328 |  |
| s3-outage-30s | 4 | 是 | 4 | 31178 / 31656 / 31656 | 31757 |  |
| standby-crash | 3 | 否 | 0 | 203 / 212 / 212 | 301 |  |
| attach-crash | 5 | 是 | 5 | 11220 / 11627 / 11627 | 11657 |  |
| standby-restart-wiped | 3 | 否 | 0 | 138 / 203 / 203 | 305 |  |
| slow-attach | 2 | 是 | 2 | 5402 / 5850 / 5850 | 6037 |  |
| primary-partition | 2 | 否 | 0 | 25 / 216 / 216 | 265 |  |
| crash | 3 | 是 | 3 | 6282 / 6946 / 6946 | 7075 |  |

提交延迟：p50 48 ms，p99 132 ms，max 228 ms（71001 个成功事务）

挂载耗时：p50 846 ms，p99 1050 ms，max 1050 ms（19 次）

看门狗结束进程：{detaching term N took longer than N ms=4}

reconcile: txns ok=71001 fail=2118 unknown=85 (present 20); rows=355105; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=71023 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
