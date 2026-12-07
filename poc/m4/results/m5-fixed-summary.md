# M4 run m4-1796661011

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 经 dbproxy 写入恢复 p50 / p99 / max (ms) | 经 dbproxy 客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| crash-stay-down | 10 | 是 | 10 | 5752 / 6357 / 6357 | 6463 | 5752 / 6254 / 6254 | 6462 |  |
| crash | 10 | 是 | 10 | 6035 / 6369 / 6369 | 6370 | 6035 / 6369 / 6369 | 6370 |  |
| pause | 10 | 是 | 10 | 9093 / 9303 / 9303 | 19540 | 9116 / 9249 / 9249 | 9287 |  |
| primary-s3-blackhole | 10 | 是 | 10 | 6769 / 6854 / 6854 | 6984 | 6753 / 6831 / 6831 | 6985 |  |
| attach-crash | 10 | 是 | 10 | 11481 / 11651 / 11651 | 11726 | 11502 / 11692 / 11692 | 11770 |  |

提交延迟：p50 29 ms，p99 122 ms，max 207 ms（35934 个成功事务）

挂载耗时：p50 814 ms，p99 940 ms，max 940 ms（52 次）

看门狗结束进程：{detaching term N took longer than N ms=10}

reconcile: txns ok=35934 fail=8544 unknown=260 (present 40); rows=179880; lost=0 phantom=2 torn=0 duplicate=0 stray=0; snapshots=35978 increasing=true gaps=0 ; ERRORS=2

结果：**有写错，见 reconcile.txt**
