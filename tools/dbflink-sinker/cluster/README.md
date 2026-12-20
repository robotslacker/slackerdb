# dbflink-sinker 集群测试工具

用法、用例和要交回的结果见 `docs/DBFLINK-SINKER-CLUSTER-TEST.md`（PVE 测试环境）。

| 文件 | 内容 |
|---|---|
| `ClusterJob.java` | Flink 作业：id 1..N 的序列（可限速）写进 SlackerDB，模式 `append`（DataStream）、`sql-append`（Flink SQL）、`upsert`（Flink SQL `GROUP BY id % keys`）、`ds-upsert`（DataStream：按键的状态生成带 RowKind 的变更流，计数为 7 的倍数时删除该键） |
| `ClusterCheck.java` | `prepare` 建目标表并清掉这个 sink.id 的提交记录；`verify` 在作业结束后精确核对行数、各列的和、逐行内容、遗留暂存表和状态表；`sql` 执行任意 SQL 并打印结果 |
| `chaos.sh` | 经 ssh 按随机时间 `kill -9` 集群节点 |

编译（`$FLINK_HOME/lib` 里已放 `slackerdb-dbflink-sinker-<版本>.jar`）：

```
mkdir -p classes && javac -proc:none -d classes -cp "$FLINK_HOME/lib/*" *.java && jar cf cluster-test.jar -C classes .
```

## 本机换主测试（LocalFailover.java）

不需要测试机：本机两个 dbserver 节点组成 moraine 集群（本地 catalog、本地租约、本地数据目录，不需要 S3，维护用默认设置），
`ClusterJob` 在 Flink 本地环境（另一个 JVM，并行度 4，checkpoint 5 秒）里限速写入，期间主节点轮流：
奇数轮 `kill -9`（之后重启为成员），偶数轮 `SIGSTOP` 9 秒（租约过期后被另一个节点接替）。
作业的 URL 列出两个节点（`loadBalanceHosts=true`），作业结束后 `ClusterCheck verify` 核对 exactly-once，打印 `RESULT PASS` 或 `RESULT FAIL`。
模式是 `append`、`sql-append`、`upsert`（Flink SQL `GROUP BY id % keys` 写进有主键的表）或 `ds-upsert`（DataStream API，INSERT / UPDATE_BEFORE / UPDATE_AFTER / DELETE；每个键在计数为 7 的倍数时被删除，之后再插入，verify 要求最终计数是 7 的倍数的键不存在）；upsert 时“已提交行数”是键的个数。
`ds-upsert` 的行数要让一部分键最终被删掉：键的最终计数是行数 / 键数的上下取整，例如 6350000 行、100000 个键时一半是 63（删除）、一半是 64。

```bash
cd ~/work/slackerdb
mvn -q -o -pl dbflink-sinker -am install -DskipTests
mvn -q -o -pl dbflink-sinker dependency:build-classpath -Dmdep.outputFile=/tmp/flink.deps
FLINK_CP=$PWD/dbflink-sinker/target/classes:$PWD/dbflink-sinker/target/test-classes:$(cat /tmp/flink.deps)
# NODE_CP：dbserver 的运行 classpath，做法同 tools/cluster-poc/dbsyncer-failover/README.md 的 CP
cd tools/dbflink-sinker/cluster
mkdir -p /tmp/ct-classes && javac -proc:none -d /tmp/ct-classes -cp "$FLINK_CP" ClusterJob.java ClusterCheck.java
NODE_CP=$NODE_CP FLINK_CP=$FLINK_CP CLASSES=/tmp/ct-classes java -cp "$FLINK_CP" LocalFailover.java $(mktemp -d) append 6 6000000 25000
NODE_CP=$NODE_CP FLINK_CP=$FLINK_CP CLASSES=/tmp/ct-classes java -cp "$FLINK_CP" LocalFailover.java $(mktemp -d) sql-append 6 6000000 25000
NODE_CP=$NODE_CP FLINK_CP=$FLINK_CP CLASSES=/tmp/ct-classes java -cp "$FLINK_CP" LocalFailover.java $(mktemp -d) upsert 6 6000000 25000 100000
NODE_CP=$NODE_CP FLINK_CP=$FLINK_CP CLASSES=/tmp/ct-classes java -cp "$FLINK_CP" LocalFailover.java $(mktemp -d) ds-upsert 6 6350000 25000 100000
```

参数：工作目录、模式、轮数、行数（默认 3000000）、每秒行数（默认 20000）、upsert 的键数（默认 1000）。工作目录里有 `a.log`/`b.log`（节点日志）、
`job.out`（Flink 作业）、`prepare.out`、`verify.out`。端口同 dbsyncer-failover：PG 15431/15432，管理 15481/15482，moraine REST 18471/18472，两个测试不能同时跑。
