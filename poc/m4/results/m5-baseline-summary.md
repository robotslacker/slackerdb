# M4 run m4-1796659748

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 经 dbproxy 写入恢复 p50 / p99 / max (ms) | 经 dbproxy 客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| crash | 10 | 是 | 10 | 5964 / 6846 / 6846 | 6901 | 5964 / 6626 / 6626 | 6663 |  |
| pause | 10 | 是 | 10 | 9086 / 9252 / 9252 | 9351 | 9148 / 9208 / 9208 | 9351 |  |
| primary-s3-blackhole | 10 | 是 | 10 | 6742 / 6920 / 6920 | 7057 | 6766 / 6856 / 6856 | 6956 |  |
| attach-crash | 10 | 是 | 10 | 11506 / 12452 / 12452 | 12537 | 11507 / 12501 / 12501 | 12524 |  |

提交延迟：p50 21 ms，p99 115 ms，max 126 ms（17335 个成功事务）

挂载耗时：p50 753 ms，p99 1409 ms，max 1409 ms（41 次）

看门狗结束进程：{detaching term N took longer than N ms=10}

reconcile: txns ok=17335 fail=5256 unknown=166 (present 58); rows=86965; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=17395 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
