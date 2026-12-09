# M4 run m4-1796782054

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| crash | 25 | 是 | 25 | 7023 / 9027 / 9027 | 9120 |  |

提交延迟：p50 41 ms，p99 107 ms，max 185 ms（6780 个成功事务）

挂载耗时：p50 2041 ms，p99 3681 ms，max 3681 ms（26 次）

看门狗结束进程：无

reconcile: txns ok=6780 fail=5410 unknown=86 (present 3); rows=33915; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=6785 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
