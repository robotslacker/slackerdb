# M4 run m4-1796660347

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 经 dbproxy 写入恢复 p50 / p99 / max (ms) | 经 dbproxy 客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| crash-stay-down | 10 | 是 | 10 | 5639 / 6358 / 6358 | 6417 | 5685 / 6294 / 6294 | 6682 |  |

提交延迟：p50 22 ms，p99 119 ms，max 200 ms（17345 个成功事务）

挂载耗时：p50 785 ms，p99 868 ms，max 868 ms（11 次）

看门狗结束进程：无

reconcile: txns ok=17345 fail=4104 unknown=37 (present 0); rows=86725; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=17347 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
