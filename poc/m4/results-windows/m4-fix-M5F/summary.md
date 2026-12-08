# M4 run m4-1796750866

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 经 dbproxy 写入恢复 p50 / p99 / max (ms) | 经 dbproxy 客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| crash | 10 | 是 | 10 | 7023 / 7541 / 7541 | 7618 | 7044 / 7655 / 7655 | 7731 |  |
| pause | 10 | 是 | 10 | 9138 / 9189 / 9189 | 9313 | 9100 / 9981 / 9981 | 9776 |  |
| primary-s3-blackhole | 10 | 是 | 10 | 7701 / 8325 / 8325 | 8397 | 8048 / 8930 / 8930 | 9026 |  |
| crash-stay-down | 10 | 是 | 10 | 6642 / 6921 / 6921 | 7081 | 6826 / 7518 / 7518 | 7558 |  |

提交延迟：p50 46 ms，p99 109 ms，max 9047 ms（31815 个成功事务）

挂载耗时：p50 1731 ms，p99 2871 ms，max 2871 ms（41 次）

看门狗结束进程：{detaching term N took longer than N ms=10}

reconcile: txns ok=31815 fail=7801 unknown=181 (present 90); rows=159525; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=31907 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
