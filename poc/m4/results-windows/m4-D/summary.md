# M4 run m4-1796727696

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 经 dbproxy 写入恢复 p50 / p99 / max (ms) | 经 dbproxy 客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| crash | 10 | 是 | 10 | 6961 / 7830 / 7830 | 7950 | 7049 / 8066 / 8066 | 8042 |  |
| pause | 10 | 是 | 10 | 9134 / 9186 / 9186 | 9419 | 9103 / 9212 / 9212 | 9342 |  |

提交延迟：p50 44 ms，p99 112 ms，max 178 ms（7805 个成功事务）

挂载耗时：p50 1760 ms，p99 2835 ms，max 2835 ms（21 次）

看门狗结束进程：无

reconcile: txns ok=7805 fail=2499 unknown=96 (present 11); rows=39080; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=7818 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
