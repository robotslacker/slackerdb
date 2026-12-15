# dbflink-sinker 集群测试方案（moraine + S3）

状态：第 1 版（2026-12-15）。给执行测试的同事：照本文从头做到尾，把第 6 节要求的结果交回。设计见 `docs/DBFLINK-SINKER-DESIGN.md`，用户手册见 `docs/zh_cn/20-flink.adoc`（Flink）和 `docs/zh_cn/17-cluster.adoc`（集群）。

## 1. 要回答的问题

到目前为止，dbflink-sinker 只在单机 dbserver 和本地 DuckLake 上测过（设计稿 §13–§15）。这次在真正的 moraine 多节点集群、S3 存储上回答四个问题：

1. **正确性**：没有故障时，追加、Flink SQL 追加、upsert 三种写法的结果是否完全正确。
2. **exactly-once**：Flink 任务失败、集群节点被杀、换主、计划内停机、savepoint 重启之后，数据是否一行不多、一行不少。
3. **吞吐**：S3 上的吞吐，以及每次提交（把暂存表并入目标表）花多少时间。这决定要不要做 P4"集群零拷贝"（让暂存文件直接变成目标表的文件，省掉一次读写）。
4. **存储**：数据写两次（暂存表一次、目标表一次）在 S3 上多占多少、多久清掉。

## 2. 环境

### 2.1 版本

- SlackerDB：master 上包含本文档的提交或更新的版本。集群各节点和 Flink 用的 `slackerdb-dbflink-sinker-0.2.3.jar` 来自**同一次构建**。
- 注意：比本文档早的构建缺少 `40003`、`72000` 两种错误的提交重试，B 组用例可能出现不该有的失败。
- Flink：**2.3.1**（`flink-2.3.1-bin-scala_2.12.tgz`，从 Apache 镜像下载）。
- JDK：17 或 21，Flink 机器和集群节点都要有。

构建（在能联网的开发机上，或者用离线包）：

```
mvn -pl dbflink-sinker -am package -DskipTests
# 产物：dbflink-sinker/target/slackerdb-dbflink-sinker-0.2.3.jar（已经带 JDBC 驱动）
```

### 2.2 SlackerDB 集群

3 个节点，按用户手册第 17 章「moraine 集群」部署（S3、REST 端口、systemd `Restart=always`）。另外做到以下几点：

| 项 | 设置 | 原因 |
|---|---|---|
| `threads` | 等于 CPU 核数 | 默认值按内存算，可能只有 2 个线程，提交时的 `INSERT ... SELECT` 会很慢 |
| `-Xmx` | 至少 4g | 服务端把每次 COPY 的数据整个放在堆里：写入子任务数 × 64 MB，8 个写入子任务就是 512 MB |
| `memory_limit`、`cluster.moraine_cache_memory` | 按第 17 章「内存规划」显式设置 | 避免内存一直涨 |
| 租约参数 | 保持默认 | 换主约 6–10 秒；如果改过，记录在结果里 |
| 自动维护 | 保持默认 | 每 10 分钟一次，过期 1 小时前的快照；D 组要观察它 |

记录每个节点的 CPU 核数、内存、网卡带宽，以及 S3 的类型和地址（SILO、MinIO 或 AWS）。

### 2.3 Flink

**单独一台机器**（建议 8 核以上），JobManager 和 TaskManager 都放在这台机器上，**不要和集群节点混用**，否则 CPU 互相抢，吞吐数据没有意义。

1. 解压 Flink 2.3.1，把 `slackerdb-dbflink-sinker-0.2.3.jar` 复制到 `$FLINK_HOME/lib/`。
2. `conf/config.yaml` 里改这几项（其余保持默认）：

   ```yaml
   jobmanager.memory.process.size: 2g
   taskmanager.memory.process.size: 8g
   taskmanager.numberOfTaskSlots: 8
   rest.bind-address: 0.0.0.0
   execution.checkpointing.dir: file:///data/flink/checkpoints
   execution.checkpointing.savepoint-dir: file:///data/flink/savepoints
   ```

   重启策略不用配：开启了 checkpoint 时默认是 exponential-delay，无限次重试，初始等 1 秒，最长 60 秒。

3. 启动两个 TaskManager。B1 要杀掉其中一个，作业需要用另一个继续运行：

   ```
   bin/start-cluster.sh
   bin/taskmanager.sh start
   ```

   打开 Web UI（`http://<flink 机器>:8081`），确认有 2 个 TaskManager、16 个 slot。

### 2.4 测试工具

测试工具在 `tools/dbflink-sinker/cluster/` 目录下：

- `ClusterJob.java`：Flink 作业。数据源是 id 1..N 的序列（`fromSequence`，恢复时 exactly-once），每个 id 生成一行固定的值，所以写完后可以精确核对。
- `ClusterCheck.java`：建表，并在作业结束后核对。
- `chaos.sh`：按随机时间杀集群节点。

在 Flink 机器上编译：

```
cd tools/dbflink-sinker/cluster
mkdir -p classes
javac -proc:none -d classes -cp "$FLINK_HOME/lib/*" *.java
jar cf cluster-test.jar -C classes .
```

下面用到这几个变量：

```
export FLINK_HOME=/opt/flink-2.3.1
export SINKER=$FLINK_HOME/lib/slackerdb-dbflink-sinker-0.2.3.jar
export CT=$PWD/cluster-test.jar
export URL='jdbc:slackerdb://n1:5432,n2:5432,n3:5432/lake?loadBalanceHosts=true&connectTimeout=5&socketTimeout=300'
alias check='java -Xmx4g -cp "$SINKER:$CT" ClusterCheck'
alias job='$FLINK_HOME/bin/flink run -d -c ClusterJob $CT'
```

- `n1..n3` 换成节点地址，`lake` 换成集群配置里的 `data`。
- `loadBalanceHosts=true` 让各个写入子任务分散连到不同节点。
- `socketTimeout=300`：节点被冻结时，连接要靠这个超时才会断开；300 秒比任何一次提交都长。
- 用户和密码默认是 `main` 和空密码；不一样时，`check` 和 `job` 都加 `--user`、`--password`。

### 2.5 每个用例的固定步骤

1. **建表**：`check prepare --url "$URL" --mode <模式> --table <表> --sink-id <id>`
   - 在 schema `ct` 下重建目标表，并清掉这个 sink.id 以前的提交记录。
   - **每个用例都用新的表名和 sink.id**，表名和 sink.id 都只用小写字母、数字和下划线。
2. **提交作业**：`job --url "$URL" --mode <模式> --table <表> --sink-id <id> --rows <N> [其他参数]`，记下返回的 JobID。
3. **等作业结束**：Web UI 上作业状态变成 FINISHED。
4. **核对**：`check verify --url "$URL" --mode <模式> --table <表> --sink-id <id> --rows <N> [--keys K]`
   - 最后一行必须是 `RESULT PASS`。
   - 要核对的值包括：总行数、去重后的 id 数、各列的和、每行内容与 id 是否一致、有没有遗留暂存表、状态表里记录的行数。
5. **取作业耗时**：`curl -s http://<flink 机器>:8081/jobs/<JobID> | grep -o '"duration":[0-9]*'`，单位毫秒。吞吐 = N ÷ 耗时。
6. **取提交日志**：
   ```
   grep -h "dbflink-sinker \[<id>\]" $FLINK_HOME/log/flink-*-taskexecutor-*.log
   ```
   日志里有三种行：
   - `committed … rows … in N ms`：每个 checkpoint 一行，N 是提交耗时；
   - `commit attempt … failed, retrying`：提交失败后重试；
   - `drops leftover staging table`：恢复时清理遗留的暂存表。

`job` 的参数：

| 参数 | 默认 | 说明 |
|---|---|---|
| `--mode` | 必填 | `append`（DataStream API）、`sql-append`（Flink SQL）、`upsert`（Flink SQL `GROUP BY id % keys` 写进带主键的表） |
| `--rows` | 必填 | 生成 id 1..N |
| `--parallelism` | 4 | 数据源的并行度 |
| `--writers` | 与 parallelism 相同 | 写入子任务数（`sink.parallelism`） |
| `--rate` | 0（不限） | 每秒总行数。故障用例要限速，让作业运行足够长 |
| `--checkpoint` | 10000 | checkpoint 间隔，毫秒 |
| `--keys` | 1000 | upsert 的主键个数 |
| `--max-rows` / `--max-bytes` | 连接器默认（500000 / 64 MB） | 缓冲大小 |

`check verify` 的 `--rows`、`--keys` 必须与 `job` 用的相同。

## 3. A 组：无故障的正确性

| 用例 | 表 / sink.id | 作业参数 | verify |
|---|---|---|---|
| A1 追加 | `a1` | `--mode append --rows 20000000` | `--mode append --rows 20000000` |
| A2 SQL 追加 | `a2` | `--mode sql-append --rows 20000000` | `--mode sql-append --rows 20000000` |
| A3 upsert | `a3` | `--mode upsert --rows 20000000 --keys 1000` | `--mode upsert --rows 20000000 --keys 1000` |

例：

```
check prepare --url "$URL" --mode append --table a1 --sink-id a1
job --url "$URL" --mode append --table a1 --sink-id a1 --rows 20000000
check verify --url "$URL" --mode append --table a1 --sink-id a1 --rows 20000000
```

预期：

- 三个用例都是 `RESULT PASS`。
- A3 的 `info` 行里 staged rows 远小于 2000 万。同一个主键在一个缓冲里只写最后一次，每个 checkpoint 约为 写入子任务数 × 1000。
- 作业期间在任一节点执行下面的语句，应该只看到当前 checkpoint 的暂存表；作业结束后为 0：

  ```sql
  SELECT table_name FROM information_schema.tables WHERE table_schema = '__dbflink';
  ```

## 4. B 组：故障与 exactly-once

B 组的作业都要限速，让作业运行 5 分钟以上。故障注入完、集群恢复后，等作业自己跑到 FINISHED，再 verify。

**预期的正常现象**（不算失败，但要记录）：

- 写入子任务连接的节点被杀，或者这个节点正在换主时，COPY 失败，**整个作业重启**，在 Web UI 的 Exceptions 页能看到。这是设计如此：COPY 结果未知时，在写入端重试可能把同一批数据写两次，所以改由 Flink 从最近的 checkpoint 恢复。
- 提交失败时，日志里有 `commit attempt N failed, retrying in … ms`，常见的 SQLSTATE 是 `08006`、`57P03`、`25006`、`40003`、`40001`，或者消息里有 `Failed to commit`。
- 作业恢复时，可能出现 `drops leftover staging table`。

**算失败的情况**：

- verify 不是 `RESULT PASS`，例如重复、缺行，或者留下了暂存表；
- 集群恢复后作业 10 分钟内仍然没有回到 RUNNING；
- 日志里有 `Staging table … is missing and was never committed`；
- 作业因 `failed to commit … after N attempt(s)` 失败后，恢复时仍然失败。

| 用例 | 表 / sink.id | 作业参数 | 故障注入 |
|---|---|---|---|
| B1 杀 TaskManager | `b1` | `--mode append --rows 30000000 --rate 100000` | 运行约 1 分钟后：`jps` 找到一个 `TaskManagerRunner`，`kill -9 <pid>`；作业在另一个 TaskManager 上恢复后，`bin/taskmanager.sh start` 补回一个 |
| B2 杀主节点 | `b2` | 同上 | 从节点日志或 S3 租约对象确认谁是主节点（第 17 章「运维与排查」），每隔约 1 分钟对**当前主节点** `kill -9`，共 3 次 |
| B3 杀成员节点 | `b3` | 同上 | 对一个成员节点 `kill -9`，共 3 次，每次间隔约 1 分钟 |
| B4 计划内停主 | `b4` | 同上 | 在主节点上 `systemctl stop <服务>`，30 秒后再 start，共 2 次 |
| B5 随机杀节点 | `b5` | `--mode append --rows 200000000 --rate 100000 --checkpoint 30000`（约 35 分钟） | `NODES="n1 n2 n3" ROUNDS=15 MIN=60 MAX=150 ./chaos.sh \| tee b5-chaos.log` |
| B5b 提交中途杀节点 | `b5b` | `--mode append --rows 300000000 --checkpoint 60000`（不限速） | 同 B5，`ROUNDS=10`。不限速、间隔 60 秒，每次提交要并入几千万行、持续数秒，随机注入的故障有很大概率落在提交过程中 |
| B6 savepoint 重启 | `b6` | `--mode append --rows 30000000 --rate 100000` | 见下文 |
| B7 upsert + 随机杀节点 | `b7` | `--mode upsert --rows 100000000 --rate 100000 --keys 100000` | `ROUNDS=10 MIN=60 MAX=120 ./chaos.sh`；verify 加 `--keys 100000` |
| B8 杀 Flink 与杀节点同时 | `b8` | 同 B1 | 同一时刻 `kill -9` 一个 TaskManager 和主节点 |

`chaos.sh` 默认在节点上执行 `pkill -9 -f slackerdb-dbserver`，靠 systemd 重启进程。如果进程名不同，用 `KILL_CMD` 改成你们环境的命令。它的输出（每次杀了哪个节点、什么时间）要随结果一起交回。

**B6 的步骤**：

```
check prepare --url "$URL" --mode append --table b6 --sink-id b6
job --url "$URL" --mode append --table b6 --sink-id b6 --rows 30000000 --rate 100000
# 约 1 分钟后：停止作业并做 savepoint，输出里有 savepoint 路径
$FLINK_HOME/bin/flink stop --savepointPath file:///data/flink/savepoints <JobID>
# 先查一次目标表的行数并记下（应该小于 3000 万）
# 从 savepoint 重启，参数必须与第一次完全相同
$FLINK_HOME/bin/flink run -d -s <savepoint 路径> -c ClusterJob $CT --url "$URL" --mode append --table b6 --sink-id b6 --rows 30000000 --rate 100000
# 结束后照常 verify
```

再重复一次，第二次在 savepoint 之后改 `--writers 2` 重启（缩容）。verify 仍须 PASS。

**每个 B 用例要记录**：

- 故障注入的时间点；
- 作业重启次数（Web UI 的 Exceptions 页或 Overview 页）；
- 每次从故障到作业恢复 RUNNING 用了多久；
- verify 的完整输出；
- 用 2.5 第 6 步的 grep 取出所有 `retrying`、`drops leftover` 行。

## 5. C 组与 D 组：吞吐和存储

C 组每个用例跑 2 遍取平均。跑之前记录 S3 bucket 里数据路径的大小（用 `mc du`、`aws s3 ls --summarize --recursive` 或存储自带的统计）。

| 用例 | 作业参数 | 记录 |
|---|---|---|
| C1 写入子任务数 | `--mode append --rows 50000000 --parallelism 8 --writers 1`，再分别用 2、4、8 | 吞吐；各节点 CPU；提交耗时（`in N ms`）的最大值和中位数 |
| C2 缓冲大小 | `--writers 4`，`--max-rows` 分别为 100000、500000（默认）、1000000 | 吞吐 |
| C3 checkpoint 间隔 | `--writers 4`，`--checkpoint` 分别为 10000、30000、60000 | 吞吐；提交耗时；目标表的数据文件个数（见下） |
| C4 upsert 热点主键 | `--mode upsert --rows 20000000 --keys 1000 --writers 4` | 每秒变更数 = rows ÷ 耗时 |
| C5 upsert 分散主键 | `--mode upsert --rows 20000000 --keys 5000000 --writers 4`（verify 加 `--keys 5000000`；每个主键 4 次变更，大多不在同一个缓冲里） | 同上 |
| C6 只连一个节点 | 同 C1 的 `--writers 4`，但 `URL` 只写一个成员节点、去掉 `loadBalanceHosts` | 吞吐；与 C1 对比 |

C 组的作业都不限速，同样要 verify。

在 C1 和 C3 期间，用 `top` 或监控记录每个节点的 CPU，并标出哪个是主节点。

数据文件个数和大小在主节点上查（`lake` 换成 `data` 配置的名字）：

```sql
SELECT table_name, file_count, file_size_bytes, delete_file_count, delete_file_size_bytes
FROM ducklake_table_info('lake') WHERE table_name = '<表>';
```

**D 组：存储随时间的变化**。C1 全部跑完后，**不再写入**：

1. 每 10 分钟记录一次 bucket 数据路径的大小，持续 90 分钟。
2. 同时在主节点上记录维护记录：

   ```sql
   SELECT started_at, step, status, left(detail, 200)
   FROM moraine_maintenance_status('lake') ORDER BY started_at DESC LIMIT 20;
   ```

3. 记录下面三个大小：

   | 时间点 | 记录的大小 |
   |---|---|
   | 写入刚结束 | S1 |
   | 写入结束 90 分钟后 | S2 |
   | 目标表本身 | 上面查询的 `file_size_bytes`，逐表相加 |

预期：S2 接近目标表的大小。S1 − S2 大约等于写入期间暂存表的数据量，按设计接近目标表的大小。

## 6. 交回的结果

把下面几样打包交回。不需要整理成报告，原始输出就行：

1. **环境**：各节点和 Flink 机器的 CPU、内存、网络；S3 的类型；SlackerDB 的提交号（`git log -1 --oneline`）；改过的配置项。
2. **结果总表**，每个用例一行：

   | 用例 | 行数 | 写入子任务数 | 耗时 (s) | 吞吐 (行/秒) | 提交耗时 中位数/最大 (ms) | 重启次数 | verify |
   |---|---|---|---|---|---|---|---|
   | A1 | 2000 万 | 4 | | | | 0 | PASS |

3. **每个用例的原始输出**：verify 的输出、TaskManager 日志里 `dbflink-sinker [<id>]` 的行，B 组还要 chaos.log 或手工注入的时间记录。
4. **出问题时的完整日志**：某个用例 verify 失败，或者作业恢复不了时，交回这段时间的
   - Flink JobManager 日志；
   - 全部 TaskManager 日志；
   - 3 个节点的 dbserver 日志（含 `[CLUSTER]`、`[LEASE]` 行）；
   - 出问题后在任一节点执行下面两条语句的结果：

     ```sql
     SELECT * FROM information_schema.tables WHERE table_schema = '__dbflink';
     SELECT * FROM "__dbflink"."ckpt_<sink.id>" ORDER BY committed_at;
     ```

   **出问题后先别删表**，留着现场。
5. **D 组**：bucket 大小的时间序列，以及维护记录。

## 7. 清理

全部做完后：

```sql
DROP SCHEMA ct CASCADE;
DROP SCHEMA "__dbflink" CASCADE;   -- 确认集群上没有其他 dbflink-sinker 作业在跑
```
