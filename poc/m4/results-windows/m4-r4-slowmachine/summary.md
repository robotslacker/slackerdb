# M4 run m4-1796806086

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| slow-machine | 3 | 是 | 3 | 43398 / 60783 / 60783 | 60862 |  |

提交延迟：p50 61 ms，p99 539 ms，max 541 ms（1409 个成功事务）

挂载耗时：p50 11608 ms，p99 15594 ms，max 15594 ms（4 次）

看门狗结束进程：{attaching term N took longer than N ms=7}

reconcile: txns ok=1409 fail=6479 unknown=8 (present 1); rows=7050; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=1412 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
