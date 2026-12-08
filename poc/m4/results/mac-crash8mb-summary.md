# M4 run m4-1796736347

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| crash | 25 | 是 | 25 | 6027 / 6665 / 6665 | 6734 |  |

提交延迟：p50 16 ms，p99 108 ms，max 130 ms（6238 个成功事务）

挂载耗时：p50 728 ms，p99 1018 ms，max 1018 ms（26 次）

看门狗结束进程：无

reconcile: txns ok=6238 fail=2555 unknown=57 (present 5); rows=31215; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=6245 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
