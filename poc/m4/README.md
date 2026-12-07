# M4：故障注入与对账

一个 Java 程序（`ChaosRunner.java`）管理全部组件，Mac 与 Windows 用同一份：

- **节点**：三个 dbserver 进程（a、b、c），各由一个「服务管理器」线程看护，进程退出（被杀、看门狗 `halt`）后 1 秒重启。
- **网络**：节点 x 的全部 S3 流量（租约、catalog、数据文件）经 Toxiproxy 代理 `s3-x`；节点 x 对外公布的地址
  （StandBy 转发的目标）经代理 `fwd-x`。客户端直连各节点的 PG 端口。
- **负载**：5 个客户端每 100 ms 提交一个 5 行的事务（`BEGIN; INSERT …; COMMIT`），每行带 `(client, seq)`。
  客户端 0–2 用多主机串（起点各不相同），3 固定连 b，4 固定连 c，5 是探针（每个事务新开一条多主机串连接）。每个事务记为确认成功、确定失败（COMMIT 之前出错，
  或 COMMIT 收到 `57P03` / `25006`）或结果未知（COMMIT 的其他错误、连接中断）。
- **对账**：结束后在主节点上全表核对：确认成功的事务必须整批存在；确定失败的必须整批不存在；结果未知的必须整批存在或整批不存在；
  不能有重复行，也不能有不属于任何事务的行；DuckLake 快照号严格递增。任一条不满足即为写错，退出码 1。

## 场景

| 名称 | 注入 | 恢复 | 应换主 |
| --- | --- | --- | --- |
| `crash` | `kill -9` 主节点 | 服务管理器 1 秒后重启 | 是 |
| `pause` | 暂停主节点 9 秒（SIGSTOP / PsSuspend） | 恢复 | 是 |
| `primary-s3-blackhole` | 主节点到 S3 的响应全部丢失，请求照常到达，12 秒 | 移除 | 是 |
| `primary-partition` | 其他节点连不上主节点（`fwd-主`），15 秒 | 恢复 | 否 |
| `s3-outage-30s` | 所有节点到 S3 断开 30 秒 | 恢复 | 是 |
| `attach-crash` | 杀主节点；新任期一出现就杀新持有者（挂载中） | 重启 | 是 |
| `slow-attach` | 杀主节点；新持有者到 S3 加 1.5 秒延迟（接管互相封锁专项） | 移除 | 是 |
| `standby-crash` | `kill -9` 一个 StandBy | 重启 | 否 |
| `standby-restart-wiped` | 杀一个 StandBy，清空它的本地目录后重启 | 重启 | 否 |
| `s3-outage-120s`（专项） | 所有节点到 S3 断开 120 秒 | 恢复 | 是 |

每次注入前等集群稳定：三个进程都在；租约在续；经每个节点都能执行语句；最近 2 秒有成功写入。
「写入恢复」（集群恢复时间）= 注入后第一个开始并成功提交的探针事务的完成时刻减注入时刻。
「多主机客户端最大间隔」（客户端感知时间）= 客户端 0–2 相邻两次成功提交之间的最大间隔：连接卡在暂停的主节点上时，
客户端要等连接断开（恢复后被闸门拒绝，或 socketTimeout 15 秒）才会重连，所以它可能大于集群恢复时间。

## 运行

```bash
mvn -q -pl cluster,dbserver -am install -DskipTests
mvn -q -pl dbserver dependency:build-classpath -Dmdep.outputFile=/tmp/dbserver.cp
export CP="$PWD/../../dbserver/target/classes:$(cat /tmp/dbserver.cp)"
export MORAINE_EXT=<moraine.duckdb_extension 路径>
export AWS_ACCESS_KEY_ID=<key> AWS_SECRET_ACCESS_KEY=<secret>
# 可选：S3_UPSTREAM（默认 127.0.0.1:9000）、S3_BUCKET（默认 m0-probe）、TOXIPROXY（默认 http://127.0.0.1:8474）、WORK
java -cp "$CP" ChaosRunner.java scenarios all 30          # 每类 30 次
java -cp "$CP" ChaosRunner.java scenarios s3-outage-120s 1
java -cp "$CP" ChaosRunner.java chaos 120                 # 随机混沌 120 分钟
```

需要先启动 SILO 与 `toxiproxy-server`（默认端口 8474）。程序占用端口 15432–15434（PG）、25432–25434（转发代理）、
19100–19102（S3 代理）。Windows 上 `pause` 需要 Sysinternals PsSuspend（`PSSUSPEND` 指向 `pssuspend.exe`，首次运行需接受许可）。

输出（`WORK` 目录）：`summary.md`（按场景汇总）、`results.csv`（每次注入一行）、`txns.log`（每个事务）、
`reconcile.txt`（对账结果与问题明细）、`events.log`（注入、恢复、进程启停）、各节点日志 `a.log` 等。
