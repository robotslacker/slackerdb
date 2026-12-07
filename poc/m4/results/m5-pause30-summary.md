# M4 run m4-1796662227

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 经 dbproxy 写入恢复 p50 / p99 / max (ms) | 经 dbproxy 客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| pause | 30 | 是 | 30 | 5751 / 9148 / 9148 | 22510 | 9083 / 9293 / 9293 | 9352 |  |

提交延迟：p50 20 ms，p99 113 ms，max 9124 ms（11575 个成功事务）

挂载耗时：p50 236 ms，p99 727 ms，max 727 ms（31 次）

看门狗结束进程：无

reconcile: txns ok=11575 fail=218 unknown=86 (present 2); rows=57885; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=11579 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
