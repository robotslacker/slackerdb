# M4 run m4-1796737602

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| crash | 25 | 是 | 25 | 7091 / 7975 / 7975 | 8140 |  |

提交延迟：p50 47 ms，p99 121 ms，max 318 ms（6566 个成功事务）

挂载耗时：p50 1920 ms，p99 2628 ms，max 2628 ms（26 次）

看门狗结束进程：{attaching term N took longer than N ms=1}

reconcile: txns ok=6566 fail=5241 unknown=93 (present 37); rows=33015; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=6605 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
