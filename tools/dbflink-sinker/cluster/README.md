# dbflink-sinker 集群测试工具

用法、用例和要交回的结果见 `docs/DBFLINK-SINKER-CLUSTER-TEST.md`（PVE 测试环境）。

| 文件 | 内容 |
|---|---|
| `ClusterJob.java` | Flink 作业：id 1..N 的序列（可限速）写进 SlackerDB，模式 `append`（DataStream）、`sql-append`（Flink SQL）、`upsert`（`GROUP BY id % keys`） |
| `ClusterCheck.java` | `prepare` 建目标表并清掉这个 sink.id 的提交记录；`verify` 在作业结束后精确核对行数、各列的和、逐行内容、遗留暂存表和状态表；`sql` 执行任意 SQL 并打印结果 |
| `chaos.sh` | 经 ssh 按随机时间 `kill -9` 集群节点 |

编译（`$FLINK_HOME/lib` 里已放 `slackerdb-dbflink-sinker-<版本>.jar`）：

```
mkdir -p classes && javac -proc:none -d classes -cp "$FLINK_HOME/lib/*" *.java && jar cf cluster-test.jar -C classes .
```
