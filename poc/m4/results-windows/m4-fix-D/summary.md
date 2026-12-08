# M4 run m4-1796737969

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| crash | 10 | 是 | 10 | 6764 / 7992 / 7992 | 8093 |  |
| pause | 10 | 是 | 10 | 9141 / 9281 / 9281 | 9340 |  |

提交延迟：p50 38 ms，p99 110 ms，max 9159 ms（5956 个成功事务）

挂载耗时：p50 1560 ms，p99 3249 ms，max 3249 ms（21 次）

看门狗结束进程：无

reconcile: txns ok=5956 fail=2155 unknown=49 (present 6); rows=29810; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=5964 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
