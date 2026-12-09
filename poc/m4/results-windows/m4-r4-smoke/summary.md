# M4 run m4-1796805754

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| crash | 25 | 是 | 25 | 7669 / 8899 / 8899 | 8987 |  |

提交延迟：p50 52 ms，p99 112 ms，max 142 ms（6436 个成功事务）

挂载耗时：p50 2512 ms，p99 3779 ms，max 3779 ms（26 次）

看门狗结束进程：无

reconcile: txns ok=6436 fail=5681 unknown=77 (present 6); rows=32210; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=6444 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
