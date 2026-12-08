# M4 run m4-1796718324

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| crash | 10 | 是 | 10 | 5896 / 6528 / 6528 | 6583 |  |
| pause | 10 | 是 | 10 | 9042 / 9258 / 9258 | 20345 |  |

提交延迟：p50 10 ms，p99 106 ms，max 111 ms（5464 个成功事务）

挂载耗时：p50 682 ms，p99 829 ms，max 829 ms（21 次）

看门狗结束进程：无

reconcile: txns ok=5464 fail=1018 unknown=40 (present 2); rows=27330; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=5468 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
