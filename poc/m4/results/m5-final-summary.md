# M4 run m4-1796662637

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 经 dbproxy 写入恢复 p50 / p99 / max (ms) | 经 dbproxy 客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| crash-stay-down | 10 | 是 | 10 | 5929 / 6451 / 6451 | 6486 | 5999 / 6451 / 6451 | 6486 |  |
| crash | 10 | 是 | 10 | 6031 / 6805 / 6805 | 6765 | 6031 / 6682 / 6682 | 6888 |  |
| primary-s3-blackhole | 10 | 是 | 10 | 6826 / 6984 / 6984 | 7091 | 6826 / 6984 / 6984 | 7091 |  |
| attach-crash | 10 | 是 | 10 | 11241 / 12029 / 12029 | 12238 | 11241 / 12074 / 12074 | 12111 |  |

提交延迟：p50 27 ms，p99 122 ms，max 204 ms（31763 个成功事务）

挂载耗时：p50 788 ms，p99 927 ms，max 927 ms（41 次）

看门狗结束进程：{detaching term N took longer than N ms=10}

reconcile: txns ok=31763 fail=8666 unknown=192 (present 49); rows=159060; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=31814 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
