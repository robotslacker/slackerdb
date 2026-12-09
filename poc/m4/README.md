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
| `crash-stay-down` | `kill -9` 主节点，30 秒内不重启（机器丢失） | 30 秒后重启 | 是 |
| `standby-restart-wiped` | 杀一个 StandBy，清空它的本地目录后重启 | 重启 | 否 |
| `s3-outage-120s`（专项） | 所有节点到 S3 断开 120 秒 | 恢复 | 是 |

每次注入前等集群稳定：三个进程都在；租约在续；经每个节点都能执行语句；最近 2 秒有成功写入。
「写入恢复」（集群恢复时间）= 注入后第一个开始并成功提交的探针事务的完成时刻减注入时刻。
「多主机客户端最大间隔」（客户端感知时间）= 客户端 0–2 相邻两次成功提交之间的最大间隔：连接卡在暂停的主节点上时，
客户端要等连接断开（恢复后被闸门拒绝，或 socketTimeout 15 秒）才会重连，所以它可能大于集群恢复时间。

## 运行

```bash
mvn -q -pl dbmoraine,dbserver -am install -DskipTests
mvn -q -pl dbserver dependency:build-classpath -Dmdep.outputFile=/tmp/dbserver.cp
export CP="$PWD/../../dbserver/target/classes:$(cat /tmp/dbserver.cp)"
export MORAINE_EXT=<moraine.duckdb_extension 路径>
export AWS_ACCESS_KEY_ID=<key> AWS_SECRET_ACCESS_KEY=<secret>
# 可选：S3_UPSTREAM（默认 127.0.0.1:9000）、S3_BUCKET（默认 m0-probe）、TOXIPROXY（默认 http://127.0.0.1:8474）、WORK
#       LAKE_MAINTENANCE（默认 false：节点不开自动维护，与之前的运行可比；true：用 dbserver 内置的默认维护，验证维护中换主）
#       THREADS（节点的 DuckDB 线程数；不设时按 dbserver 默认，随内存变化。设为 4 可验证显式 COMMIT 不再栈溢出，moraine #579）
# --enable-preview --source 21：Windows 上用 Java FFM 挂起进程，JDK 21 里 FFM 仍是预览功能；不加则所有平台都编译失败
java --enable-preview --source 21 -cp "$CP" ChaosRunner.java scenarios all 30          # 每类 30 次
java --enable-preview --source 21 -cp "$CP" ChaosRunner.java scenarios s3-outage-120s 1
java --enable-preview --source 21 -cp "$CP" ChaosRunner.java chaos 120                 # 随机混沌 120 分钟
```

### M5：经 dbproxy 接入

设置 `PROXY_CP`（dbproxy 的 classpath）即启用，其余用法不变：

```bash
mvn -q -pl dbproxy dependency:build-classpath -Dmdep.outputFile=/tmp/dbproxy.cp
export PROXY_CP="$PWD/../../dbproxy/target/classes:$(cat /tmp/dbproxy.cp)"
# 可选：MCAST（组播组，默认 239.255.66.77:46677）
java --enable-preview --source 21 -cp "$CP" ChaosRunner.java scenarios crash,pause,primary-s3-blackhole 10
```

- 另起一个 dbproxy（端口 15440，只靠组播发现后端），不对它注入故障，退出后同样 1 秒重启。
- 节点配置加 `advertise_address`，并监听全部地址：dbproxy 以组播报文的源地址为后端地址，Mac 上即使从 `lo0`
  发出，源地址也是网卡地址。运行期间节点的 PG 端口在局域网内可达。
- 另加两个客户端：6 经 dbproxy 长连接，7 是经 dbproxy 的探针（每个事务新开连接）。稳定判定也要求经 dbproxy 能执行语句。
- `results.csv` 多两列 `proxy_recovery_ms`（经 dbproxy 的写入恢复）与 `proxy_client_max_ms`（客户端 6 的最大间隔），
  `summary.md` 多两列对应的汇总。对账覆盖全部客户端。
- `proxy_errors.py <WORK>`：每次注入后（到下一次注入为止、最多 30 秒）两个探针的失败数，以及「恢复后仍失败」的次数——
  写入恢复只看第一次成功，看不出 dbproxy 还在把一部分新连接转给连不上的后端。
- 场景 `crash-stay-down`：杀主节点后 30 秒内不重启（模拟整台机器丢失）。其余场景里被杀的节点 1 秒后就以 StandBy
  在原端口回来、替 dbproxy 转发，掩盖了 dbproxy 指向旧地址的问题。

需要先启动 SILO 与 `toxiproxy-server`（默认端口 8474）。程序占用端口 15432–15434（PG）、25432–25434（转发代理）、
19100–19102（S3 代理）。Windows 上 `pause` 需要 Sysinternals PsSuspend（`PSSUSPEND` 指向 `pssuspend.exe`，首次运行需接受许可）。

输出（`WORK` 目录）：`summary.md`（按场景汇总）、`results.csv`（每次注入一行）、`txns.log`（每个事务）、
`reconcile.txt`（对账结果与问题明细）、`events.log`（注入、恢复、进程启停）、各节点日志 `a.log` 等。

## ExpiryUnderLoad.java

单进程复现「持续写入下快照过期一直提交冲突」（M4 轮次 E 发现），用法与结果见文件开头的注释。

`expiry-under-load.sql` 是同一问题的纯 SQL 复现（DuckDB CLI，在空目录运行 `duckdb -unsigned < expiry-under-load.sql`），已贴在上游 issue [#594](https://github.com/morainedb/moraine/issues/594)。

## 诊断 attach 变慢（2026-12-08）

- `attach-phases.awk`：把节点日志里每次 `is primary for term N (attach M ms)` 拆成「DuckDB 启动和加载扩展 / 挂载 lake / 挂载 sys / 其余」几段：
  `for f in a.log b.log c.log; do awk -f poc/m4/attach-phases.awk WORK/$f; done | sort -t, -k2 -n`
  输出列：`file,term,attach,duckdb_start,lake_mount,sys_mount,rest`（毫秒）。
- `attach-diagnose.sql`：对一个已停掉所有节点的 lake 单独做一次 ATTACH，统计 S3 请求、挂载耗时和每个子空间的 L0 / sorted run 数；用法写在文件头。
