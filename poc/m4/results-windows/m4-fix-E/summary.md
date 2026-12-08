# M4 run m4-1796751657

| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| primary-partition | 11 | 否 | 0 | 129 / 192 / 192 | 1167 |  |
| attach-crash | 13 | 是 | 13 | 12106 / 13134 / 13134 | 13281 |  |
| standby-crash | 19 | 否 | 0 | 135 / 220 / 220 | 307 |  |
| pause | 9 | 是 | 9 | 9125 / 9205 / 9205 | 9283 |  |
| crash | 9 | 是 | 9 | 7048 / 7535 / 7535 | 7604 |  |
| s3-outage-30s | 11 | 是 | 11 | 32569 / 33751 / 33751 | 33897 |  |
| standby-restart-wiped | 12 | 否 | 0 | 138 / 238 / 238 | 304 |  |
| primary-s3-blackhole | 12 | 是 | 12 | 7930 / 16604 / 16604 | 16779 |  |
| crash-stay-down | 16 | 是 | 16 | 6807 / 8229 / 8229 | 8395 |  |
| slow-attach | 11 | 是 | 11 | 6755 / 7208 / 7208 | 7329 |  |

提交延迟：p50 51 ms，p99 112 ms，max 1141 ms（362283 个成功事务）

挂载耗时：p50 1891 ms，p99 2709 ms，max 2709 ms（83 次）

看门狗结束进程：{detaching term N took longer than N ms=21}

reconcile: txns ok=362283 fail=20933 unknown=370 (present 151); rows=1812170; lost=0 phantom=0 torn=0 duplicate=0 stray=0; snapshots=362005 increasing=true gaps=0 ; ERRORS=0

结果：**零写错**
