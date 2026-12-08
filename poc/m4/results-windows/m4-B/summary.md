# M4 run m4-1796727530

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 经 dbproxy 写入恢复 p50 / p99 / max (ms) | 经 dbproxy 客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s3-outage-120s | 1 | 是 | 1 | 127598 / 127598 / 127598 | 127739 | 127694 / 127694 / 127694 | 127738 |  |

提交延迟：p50 53 ms，p99 139 ms，max 222 ms（1101 个成功事务）

挂载耗时：p50 1646 ms，p99 1864 ms，max 1864 ms（2 次）

看门狗结束进程：{detaching term N took longer than N ms=1}

reconcile: txns ok=1101 fail=152 unknown=8 (present 0); rows=5505; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=1103 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
