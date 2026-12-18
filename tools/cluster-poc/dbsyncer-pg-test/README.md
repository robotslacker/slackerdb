# dbsyncer-pg-test

测试机上跑 dbsyncer PostgreSQL 用例的脚本，步骤见 `docs/DBSYNCER-PG-TEST.md`。

| 文件 | 用途 |
|---|---|
| `setup.sql` | 在源库 `app` 里建测试对象（`ts.orders`、`ts.events`、分区表 `ts.metrics`）、只读同步账号 `sync_user`、publication `sync_pub`；可重复执行，作业运行后不要再执行 |
| `workload.sql` | pgbench 脚本：`pgbench -n -f workload.sql -c 8 -j 2 -R 100 --max-tries=10 -T <秒> app` |
| `pgts.sh` | `source pgts.sh` 后：`primary`、`job`、`start [resync]`、`stop`、`verify <标签>`；环境变量见文件开头 |

本机试跑（macOS、PG 18.7、单节点 moraine 本地 catalog，2026-12-17）：快照 + 负载、停机加列后续传、运行期加列、
一次改 20 万行（溢出到磁盘）都 `PASS`，负载期间落后 0–1 秒。
