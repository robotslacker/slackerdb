# dbflink-sinker 模块设计

状态：第 5 版（2026-12-18）。P0–P3 全部完成，已在 master：P0 验证（§8）；P1 exactly-once 追加写入，单机与 DuckLake，DataStream 与 Flink SQL（§13）；P2 按主键 upsert（§5、§14）；P3 性能度量与优化（§15）；moraine 集群测试通过（§16）。P4 另行评审。用户手册：`docs/zh_cn/20-Flink写入.adoc`、`docs/en/20-flink.adoc`。

已定（2026-12-14）：

| 问题 | 决定 |
|---|---|
| Flink 版本 | 2.x 最新稳定版，不向低兼容。当前 **2.3.1** |
| 语义 | 只有 exactly-once，不提供 at-least-once 模式（统一语义，好维护） |
| `sink.id` | 必填，不取算子 uid 作默认 |
| 分发 | 进发行包（`jlib/`）、源码包和离线包 |

## 1. 目标与范围

`dbflink-sinker` 是一个 **Flink 2.x 连接器**，跑在 Flink 作业里，经 PG 协议把数据写入 SlackerDB。dbserver 不需要改动。

| 项目 | 要求 |
|---|---|
| Flink 版本 | 2.3.1（Sink V2 API；2.x 已移除旧的 `SinkFunction`） |
| 写入模式 | 以 **append** 为主；也支持 **upsert / changelog**（`+I/-U/+U/-D`） |
| 语义 | **只有 exactly-once** |
| 目标 | **单机 dbserver**（DuckDB 文件库，支持主键）与 **集群**（DuckLake / moraine，**不支持主键**）都要支持 |
| 接口 | DataStream API（`DbFlinkSink.builder()`）和 Flink SQL（`'connector' = 'slackerdb'`） |

不在范围内：Flink CDC 3.x Pipeline `DataSink`（整库同步、schema 演进，列为后续 P4）；source 端（从 SlackerDB 读）。

### 1.1 为什么不直接用官方 flink-connector-jdbc

- 官方的 exactly-once 依赖 XA（`PREPARE TRANSACTION`），SlackerDB/DuckDB 不支持；
- 官方逐条 `executeBatch` INSERT，SlackerDB 最快的写入路径是 `COPY FROM STDIN`（服务端走 DuckDB Appender）；
- 官方 PG 方言的 upsert 是 `INSERT ... ON CONFLICT`，集群模式没有主键，用不了；
- 集群上同一张表的并发 UPDATE/DELETE 提交会冲突（§8），官方 sink 没有对应的提交拓扑和重试。

## 2. 关键约束（来自 P0 实测，见 §8）

1. **单机**：主键、`ON CONFLICT`、`MERGE INTO`（多分支）都可用；不同行的并发 UPDATE/DELETE 不冲突，同一行冲突（`Conflict on update!`）。
2. **DuckLake**：
   - 没有主键，不能用 `ON CONFLICT` / `INSERT OR REPLACE`；
   - `MERGE INTO` 只允许**一个** UPDATE/DELETE 分支，"更新+删除+插入"不能用一条 MERGE 完成；
   - 冲突粒度是**表**：同一张表上，只要有一个事务做了 UPDATE/DELETE，其他任何并发写事务（包括纯 append）都会提交失败（`Failed to commit DuckLake transaction.`）；**只有纯 append 之间可以并发**。
3. 两种模式下都可以：`COPY`（csv、binary）进普通表；一个事务里 `INSERT ... SELECT` + 写状态行 + `DROP` 暂存表，且回滚能完全撤销；writer 并发 `CREATE TABLE` + `COPY` 各自的暂存表，同时另一个事务在做全局提交。
4. `COPY FROM STDIN` 不支持 `BIGNUM/BIT/INTERVAL/TIME_NS/VARIANT`（`docs/zh_cn/13-已知问题.adoc`）。

由此得出核心设计：**每个子任务只写自己的暂存表，每个 checkpoint 只由一个全局提交者用一个事务并入目标表**。这样目标表在任一时刻只有一个写事务，单机和集群走同一条路径。

## 3. 总体架构

```
 Flink 作业                                              SlackerDB（单机或任一集群节点）
 ┌──────────────────────────────────────────┐
 │ SinkWriter #0..N-1                        │  COPY   ┌───────────────────────────────────────────┐
 │  缓冲 → COPY 到本 checkpoint 的暂存表 ─────┼────────▶│ __dbflink.stg_<sink>__c<label>__s<sub>__<rnd> │
 │  prepareCommit：产出 committable           │         └───────────────────────────────────────────┘
 └───────────────┬──────────────────────────┘
                 │ pre-commit topology：.global()，全部送到 committer 0 号子任务
 ┌───────────────▼──────────────────────────┐  一个事务 ┌──────────────────────────────────┐
 │ Committer #0（其余子任务收不到数据、不连库）│────────▶│ 目标表  +  __dbflink.ckpt_<sink>     │
 │  checkpoint 完成后，按 checkpoint 顺序     │         │ DROP 已并入的暂存表                │
 └──────────────────────────────────────────┘         └──────────────────────────────────┘
```

- `sinkId`：必填，用于状态表和暂存表命名，也是提交幂等的依据。
- 暂存与状态都放在专用 schema `__dbflink`（`sink.staging-schema`）。集群模式下它们是 DuckLake 表，存放在共享存储上，换节点、换主后依然可见；**这是 exactly-once 的前提**：checkpoint 完成时数据必须已经持久化在服务端。

## 4. exactly-once 协议

Sink V2 接口：`Sink` + `SupportsWriterState`（不保存状态，只为拿到 `snapshotState(checkpointId)`）+ `SupportsCommitter<DbFlinkCommittable>` + `SupportsPreCommitTopology`（`.global()`）。

**为什么不用 Flink 的全局提交者**（`SupportsPostCommitTopology` + `StandardSinkTopologies.addGlobalCommitter`）：P1 实测，它会丢掉有界流作业最后一个 checkpoint 的 committable。最后一个 checkpoint 的完成通知里，上游 committer 发出的数据到不了全局提交者，有界作业结尾一段数据从未提交（6000 行只写进 5739～5850 行；只有 2 行的作业一行都没写进去）。改为 pre-commit 拓扑把 committable 全部 `.global()` 到 committer 的 0 号子任务，由 committer 算子自己在 checkpoint 完成通知里提交（与所有普通 sink 同一条路径），问题消失。

### 4.1 Writer

1. 第一次往某个 checkpoint 周期写入时建暂存表：`CREATE TABLE __dbflink.stg_<sink>__c<label>__s<subtask>__<rnd8> AS SELECT <列> FROM <目标表> LIMIT 0`。列类型与目标一致，不需要类型映射 DDL。`label` = 上一次 `snapshotState` 的 checkpoint id + 1（恢复后从恢复的 id 开始），`rnd8` 保证同一 label 在重试时不撞名。
2. 缓冲满（`sink.buffer-flush.max-rows` / `max-bytes`）就 `COPY <暂存表> FROM STDIN (FORMAT binary)`，自动提交。不带列清单：服务端 COPY 的列清单不接受带引号的标识符，而暂存表的列与顺序正好就是要写的列。
3. **写暂存表失败直接让任务失败，不在 writer 里重试**：COPY 结果未知时重试可能把同一批行写两次。Flink 从最近 checkpoint 恢复，写了一半的暂存表按 4.3 清理。
4. `prepareCommit()`：产出 `committable{stagingTable, rows, subtask, label}`；空周期不建表、不产出。
5. `close()`：还没交给提交者的暂存表永远不会被提交，顺手删掉。

### 4.2 Committer

committer 0 号子任务对每个 checkpoint 的全部 committable 执行一个事务：

```sql
BEGIN;
SELECT staging_table FROM __dbflink.ckpt_<sink> WHERE staging_table IN (...);   -- 已记录的跳过
-- 其余的：先确认暂存表存在（不存在又没记录 → 报错，不能悄悄丢数据）
INSERT INTO <target> BY NAME SELECT * FROM stg_a;   -- 每个暂存表一句
INSERT INTO __dbflink.ckpt_<sink> (staging_table, label, subtask, row_count, committed_at) VALUES (...);
DROP TABLE stg_a; ...
DELETE FROM __dbflink.ckpt_<sink> WHERE committed_at < now() - INTERVAL '<sink.state.retention>';  -- 至多每小时一次
COMMIT;
```

- **幂等依据是暂存表名**，不是 checkpoint id：有界作业每次运行都以 `Long.MAX_VALUE` 作为最后一个 checkpoint，用 checkpoint id 判重会把第二次运行的数据当成已提交。暂存表名带随机串，每次运行都不同。
- `INSERT ... BY NAME`：Flink 没声明的目标列取默认值。
- **核对行数**：追加时每条 `INSERT` 的影响行数必须等于 committable 记下的行数，upsert 时先统计暂存表行数。不等就抛 `Row count mismatch`（不可重试），事务回滚、作业失败，状态表不会记下缺行的暂存表。来由：集群第 3 轮测试中，提交第一次因 `Cannot open file "ducklake_inlined_data_…"` 失败，重放后提交“成功”却少了 3–4 行，而状态表按 committable 记了全数。
- **暂存 schema 关闭数据内联**（仅 DuckLake）：写入端和提交者首次连接时，若暂存 schema 的 `data_inlining_row_limit` 不是 0，执行 `CALL ducklake_set_option(<catalog>, 'data_inlining_row_limit', 0, schema => '__dbflink')`（并发设置冲突时重试）。checkpoint 前最后一批很小时，暂存表尾部原本会内联在 catalog 里；上面的缺行就出在这部分。
- **结果未知**（COMMIT 发出后连接断开、`08006`、换主）：换新连接重新执行整个过程，状态表决定是否已生效。
- **可重试错误**：`08xxx`、`57P03`、`25006`、`40001`、`40P01`、`57P01`、`40003`（集群无法确认提交是否生效，下一次尝试先查状态表）、`72000`（快照被维护过期），以及 DuckLake `Failed to commit`、DuckDB `Conflict on ...`；还有提交连接看不到本 sink 的状态表（`Catalog Error: Table with name ckpt_<sinkId> does not exist`，2026-12-20 在 Windows 的 DuckLake 上 UpsertJobTest 出现过一次，刚建完表的同一连接读不到，本机未复现），新连接会重新 `CREATE TABLE IF NOT EXISTS`。状态表若真被删掉，已提交的暂存表也已在提交事务里删掉，重放会报 missing 而不会重复写入。在提交者内部退避重试 `sink.commit.max-retries` 次（默认 10，1 秒起、最长 30 秒）。Flink 自己的 `sink.committer.retries` 是立即重试、不退避，所以不依赖它。重试用完抛错，任务从最近 checkpoint 恢复，committable 由 Flink 重放，仍然幂等。
- **状态表**：每个 sink 一张，只有它的提交者写，集群下也不会和别的 sink 冲突。

### 4.3 遗留暂存表的清理

任务失败后，失败那次运行在最后一个完成的 checkpoint 之后建的暂存表不属于任何 committable，永远不会被提交。

规则：一张暂存表总在它建立之后的第一个 checkpoint barrier 关闭，所以 `label > R` 的表一定建于 checkpoint R 之后，不属于 R 及之前的任何 checkpoint。writer 从 R 恢复（全新启动时 R = 0）时：

- 删除本子任务编号、`label > R` 的暂存表；
- 0 号子任务另外删除编号 ≥ 当前并行度、`label > R` 的暂存表（缩容后没人认领的）；
- `label ≤ R` 的表可能还在等提交者（恢复的 committer 状态里），不动。

最初设计的"提交者每次成功提交后清理 `label ≤ C` 的表"不成立：某个 checkpoint 在到达部分 writer 之前就被取消时，这些 writer 的下一张表 label 偏小，会被误删，造成丢数据。已放弃。

不在清理范围内的情况：作业取消后不再启动，遗留的暂存表要手工清理（用户手册给了语句）；失败任务的旧线程在新任务清理之后才建表（极少见），留到下一次恢复。

### 4.4 可见性与延迟

数据在 **checkpoint 完成 + 一次提交** 之后才可见，端到端延迟 ≈ checkpoint 间隔。建议 10～60 秒；集群下每次提交要经主节点写 S3（单行约 12 ms），间隔过短会产生大量小 Parquet 文件和元数据提交。

## 5. upsert / changelog（P2 已实现）

前提：Flink 表声明了 `PRIMARY KEY ... NOT ENFORCED`，或 DataStream builder 调用 `primaryKey(...)`（必须同时给 `columns(...)`）。有主键即 upsert，没有即 P1 的追加，两者走同一套暂存表 + 0 号提交者。

**writer**

- 暂存表在目标列之后多两列：`__dbflink_seq BIGINT`（本 writer 的写入顺序）、`__dbflink_del BOOLEAN`。CTAS 为 `SELECT <列>, 0::BIGINT AS __dbflink_seq, false AS __dbflink_del FROM <目标> LIMIT 0`。以 `__dbflink_` 开头的列名保留。
- `RecordConverter.kind(record)` 给出变更类型（默认 `INSERT`；`RecordConverter.row()` 取 `Row.getKind()`，Flink SQL 取 `RowData.getRowKind()`）。`INSERT`/`UPDATE_AFTER` 写整行、`__dbflink_del=false`；`DELETE` 写 `true`；`UPDATE_BEFORE` 丢弃。没有主键时收到非 `INSERT` 记录让任务失败。
- 主键列为 NULL 让任务失败。
- 单机目标表有主键时（`duckdb_constraints()`），必须与 sink 主键集合相同，否则 writer 初始化失败（`42P10`）：按别的键删插会在提交时违反目标表主键，作业会反复失败。DuckLake 表没有约束，查询为空。
- 缓冲内按 key 折叠：P3 实现，始终开启，无配置项（§15）。

**同一个 key 的顺序**

- DataStream：`DbFlinkSink` 实现 `SupportsPreWriteTopology`，在 writer 前按主键 `keyBy`。key 是主键值的规范字符串（`PrimaryKeySelector`：`BigDecimal` 去掉尾零、`byte[]` 按内容），保证在所有任务里哈希一致。
- Flink SQL：规划器按主键分区（`table.exec.sink.keyed-shuffle`，必要时加 `SinkUpsertMaterializer`），连接器关掉自己的 keyBy（`shuffleByPrimaryKey(false)`），避免再做一次 shuffle。`getChangelogMode` 返回 `ChangelogMode.upsert(true)`（删除只需要 key）。
- 于是一个 checkpoint 里同一个 key 只出现在一个子任务的暂存表里，`__dbflink_seq` 只需要在子任务内可比较。

**提交**（单机和 DuckLake 相同，不用 MERGE，也不依赖目标表主键）：

```sql
-- chg = (SELECT * FROM stg_a UNION ALL SELECT * FROM stg_b ...)，只含本次未记录的暂存表
DELETE FROM <target> USING (SELECT DISTINCT k1, k2 FROM chg) AS __dbflink_k
 WHERE <table>.k1 = __dbflink_k.k1 AND <table>.k2 = __dbflink_k.k2;
INSERT INTO <target> BY NAME
  SELECT * EXCLUDE (__dbflink_seq, __dbflink_del) FROM chg
  QUALIFY row_number() OVER (PARTITION BY k1, k2 ORDER BY __dbflink_seq DESC) = 1 AND NOT __dbflink_del;
-- 其后与 append 相同：记录状态表、DROP 暂存表、COMMIT
```

P2 前的 SQL 实测（`tools/dbflink-sinker/p0/Upsert.java`；单机有主键 / 单机无主键 / DuckLake，同一事务内对同一个 key 先 DELETE 后 INSERT）三者都正确，单机有主键时不会报主键冲突。

**跨 checkpoint 的顺序**（§12 原第 3 问，已解决）：读 Flink 2.3.1 源码确认

- `CommitterOperator.commitAndEmitCheckpoints` 遍历 `CommittableCollector.getCheckpointCommittablesUpTo`（`TreeMap.headMap`），**每个 checkpoint 调一次 `Committer.commit`，按 id 从小到大，前一个提交完才提交下一个**；
- 恢复时 `initializeState` 里同步提交恢复出来的 committable；新 checkpoint 要等所有任务初始化完、对齐 barrier 才能完成，所以恢复出来的提交（无论落在哪个 committer 子任务上）一定先于任何新提交。

因此后来的变更总是覆盖先前的，缩扩容恢复也一样。

**语义上的取舍**（已写进用户手册）

- 整行替换：更新时 Flink 没声明的目标列重新取默认值，不保留旧值。如果要"只改声明的列"，需要 UPDATE ... FROM + INSERT 两条语句，DuckLake 上多一次删除/改写，暂不做。
- DuckLake 没有主键，键唯一只由这个 sink 自己保证。
- 更换主键要同时更换 `sink.id`：旧暂存表没有两个记账列。
- **集群下的限制**（DuckLake 表级冲突）：每次提交都有 DELETE，提交期间别的程序对这张表的任何写入（包括追加）都会冲突。手册写明"upsert 目标表只由这一个 sink 写入"。append 目标表没有这个限制，但外部的 DELETE/UPDATE 仍会让 append 提交冲突并重试。
- 原设想的 `sink.upsert.strategy=replace`（单机 `INSERT OR REPLACE`）未做：DELETE+INSERT 两种模式通用，先在 P3 做基准再决定。

## 6. at-least-once 模式（不做）

已定只提供 exactly-once。upsert 在单机和集群都走 §5 的暂存表 + 单一提交者路径。

## 7. 配置项（Flink SQL）

```sql
CREATE TABLE ods_events (...) WITH (
  'connector' = 'slackerdb',
  'url' = 'jdbc:slackerdb://n1:5432,n2:5432,n3:5432/db',   -- 多地址：驱动按顺序尝试（P1 已验证第一个不通时转到第二个）
  'username' = 'main', 'password' = '',
  'table-name' = 'ods.events',
  'sink.id' = 'ods_events_v1',            -- 必填，作业升级保持不变
  'sink.staging-schema' = '__dbflink',
  'sink.buffer-flush.max-rows' = '500000',
  'sink.buffer-flush.max-bytes' = '64mb',
  'sink.commit.max-retries' = '10',
  'sink.state.retention' = '7d',
  'sink.parallelism' = '4'
);
```

类型按**目标列类型**编码（服务端 binary COPY 解码器按目标列类型读，见 dbserver `CopyDoneRequest`）：TINYINT/UTINYINT/SMALLINT 在线上是 int2，USMALLINT/INTEGER 是 int4，UINTEGER/BIGINT 是 int8，UBIGINT/HUGEINT/UHUGEINT/DECIMAL 是 PG numeric。完整对照表见用户手册。`INTERVAL`、`BIT`、`TIMETZ`、`ENUM`、嵌套类型启动时报错。

## 8. P0 验证结果（2026-12-14）

环境：本机 macOS，`slackerdb-dbserver-0.2.3-standalone.jar`，`slackerdb-dbdriver-0.2.3`。单机用文件库；DuckLake 用 `data_dir=:ducklake:` + 本地 DuckDB 元数据文件（**单节点，不是 moraine 多节点集群**）。测试程序见 `tools/dbflink-sinker/p0/`。

| 检查 | 单机 | DuckLake |
|---|---|---|
| `COPY ... FROM STDIN` csv（自动提交、显式事务内） | OK | OK |
| `COPY ... FROM STDIN (FORMAT binary)` 往返（BIGINT/DECIMAL/TIMESTAMP/VARCHAR） | OK | OK |
| 一个事务内：`INSERT ... SELECT` 暂存表 + 写状态行 + `DROP` 暂存表 | OK | OK |
| 同上事务 `ROLLBACK`：插入与 DROP 均被撤销 | OK | OK |
| `MERGE INTO`：DELETE + UPDATE + INSERT 三分支 | OK | **不支持**（只允许一个 UPDATE/DELETE 分支） |
| `INSERT ... ON CONFLICT DO UPDATE`（需要主键） | OK | 不适用（无主键） |
| 4 个事务并发 append 同一张表 | 全部成功 | 全部成功 |
| 4 个事务并发 MERGE，key 不相交 | 全部成功 | **1 成功 3 失败** |
| 4 个事务并发 DELETE+INSERT，key 不相交 | 全部成功 | **1 成功 3 失败** |
| 4 个事务并发 UPDATE，行不相交 | 全部成功 | **1 成功 3 失败** |
| 2 个事务 UPDATE 同一行 | 冲突 `Conflict on update!` | 冲突 |
| 1 个 append + 1 个 DELETE（不同行）并发 | 都成功 | **append 失败** |
| 4 个 writer 并发 CREATE + COPY 各自暂存表，同时全局提交上一 checkpoint（INSERT…SELECT + 状态 + DROP） | 全部成功，8000 行，无残留 | 全部成功，8000 行，无残留 |

结论：§2 的约束和 §3 的"单一全局提交者"设计成立。

**待验证**（P1 期间完成）：

- moraine 多节点集群（REST 模式）下重复上面的表，尤其是：writer 连成员节点、提交者连另一个节点；提交中途换主；`25006` / `57P03` 的重试路径；
- 集群下暂存表的写放大（数据写两次：COPY 进暂存表、INSERT…SELECT 进目标表）对吞吐的影响；
- binary COPY 对 `TIMESTAMP_LTZ`、`DECIMAL(38,x)`、`BLOB`、嵌套类型的覆盖；
- Flink 2.x 的确切版本线（2.1 / 2.2）与 `SupportsPreCommitTopology` + `.global()` 的行为，提交者按 checkpoint id 升序执行的保证；
- Flink 2.x 运行时的 JDK（默认 17）：模块按 `release 17` 编译，dbdriver 本身已是 `release 17`，可以直接依赖。

## 9. 工程结构

```
dbflink-sinker/
  pom.xml                       slackerdb-dbflink-sinker；main release 17，test release 21（内嵌 dbserver）
  src/main/java/org/slackerdb/dbflink/sinker/
    DbFlinkSink.java            Sink + SupportsWriterState + SupportsCommitter + SupportsPreCommitTopology，builder
    DbFlinkSinkOptions.java
    DbFlinkSinkWriter.java      缓冲、COPY、暂存表生命周期、遗留清理
    DbFlinkCommittable.java     + serializer（版本 1）
    DbFlinkWriterState.java     空状态（只为拿 checkpoint id）
    DbFlinkGlobalCommitter.java 幂等提交、退避重试
    RecordConverter.java        记录 → 列值与变更类型（RowKind）
    PrimaryKeySelector.java     upsert：writer 前按主键 keyBy 的规范 key
    SinkTables.java             information_schema 查询与 DDL
    copy/                       PG binary COPY 编码（CopyBuffer、ColumnEncoders、PgNumeric）
    internal/                   连接、错误分类、标识符、暂存表命名
    table/                      'connector' = 'slackerdb'
  src/main/resources/META-INF/services/org.apache.flink.table.factories.Factory
```

- Flink 依赖 `provided`。产物是 shade 后的单个 jar（约 1.1 MB）：本模块 + dbdriver 的 `org.slackerdb.jdbc` + scram（重定位到 `org.slackerdb.dbflink.shaded.com.ongres`）。dbdriver 是 fat jar，里面的 logback、fastjson2、JNA 等不带，避免和 Flink 的日志绑定冲突；SSPI 类引用的 JNA 只在 Windows SSPI 认证时才加载，与 pgjdbc 一样是可选依赖。
- 根 POM 的默认 reactor 收录本模块（排在 dbsyncer 之后），因此进离线包；`deployment.xml` 把 jar 放进 `jlib/`，`source.xml` 收录模块目录。根 POM 的 `pluginManagement` 新增 `maven-shade-plugin` 3.6.0。
- 离线包 `offline/` 不入库，由 `mvn -Poffline-package validate` 重新生成时自动收集本模块的依赖（含 Flink 测试依赖）。

## 10. 测试计划

1. 单元测试：SQL 生成、binary 编码、committable 序列化兼容。
2. 集成测试（MiniCluster + 内嵌 dbserver，单机与 DuckLake 本地元数据两种）：
   - append / upsert 正确性；
   - **exactly-once 故障注入**：checkpoint 前、prepareCommit 后、提交事务中、COMMIT 后结果返回前分别杀掉 TaskManager 或断开连接，最终行数与内容和输入完全一致；
   - savepoint 停止后恢复、改并行度后恢复。
3. 集群（PVE / SILO，`tools/` 现有多节点脚本）：3 节点，写入中途杀主节点，验证无丢无重、恢复时间；吞吐基准（append 行/秒、checkpoint 提交耗时）。

## 11. 阶段

| 阶段 | 内容 | 状态 |
|---|---|---|
| P0 | SQL 能力验证（§8） | ✅ |
| P1 | 模块；exactly-once append（单机 + DuckLake）；DataStream + SQL；错误分类与重试；进发行包 | ✅（§13）；moraine 集群验证通过（§16） |
| P2 | upsert / changelog | ✅（§5、§14） |
| P3 | 性能：编码优化、提交耗时、集群写放大的度量与参数建议 | ✅（§15）；S3 上的集群吞吐见 §16 |
| P4（可选） | 集群 append 零拷贝（`ducklake_add_data_files`）；Flink CDC Pipeline `DataSink` | 另行评审 |

## 12. 未决问题

1. ~~moraine 多节点集群（REST 模式）验证~~：已完成（§16）。writer 连成员、提交中途换主、`25006` / `57P03` 等重试路径都覆盖到了，结果一行不多、一行不少。
2. 集群下数据写两次：S3 上的吞吐见 §16（追加约 20 万行/秒，4 个写入子任务）；暂存文件由默认维护在 1 小时后清理。是否做 P4 的零拷贝仍待评审。
3. upsert 的写入量：集群上 upsert 2000 万变更 181 秒、upsert + 随机杀节点 1 小时都通过（§16），删除文件由默认维护合并。

## 13. P1 实现与测试（2026-12-14）

`mvn -pl dbflink-sinker test`：16 个测试全部通过（本机 macOS，JDK 21，Flink 2.3.1 MiniCluster，内嵌 dbserver；DuckLake 用本地元数据文件，没装 ducklake 扩展的机器自动跳过）。

| 测试 | 单机 | DuckLake | 内容 |
|---|---|---|---|
| `writesEverySupportedType` | ✅ | ✅ | 22 种目标类型逐值往返 + 全 NULL 行 + 未声明列取默认值 |
| `exactlyOnceAcrossFailover` | ✅ | ✅ | 并行度 3，6000 行，处理到一半注入一次失败、自动恢复：最终 6000 行、无重复、无遗留暂存表、提交跨多个 checkpoint |
| `serverRejectedCopyFailsTheJob` | ✅ | ✅ | 服务端在 COPY 中拒绝（UBIGINT 负数）：作业以失败结束、不挂起，目标表 0 行，暂存表已删 |
| `GlobalCommitterTest` | ✅ | ✅ | 重放同一批 committable 不重复写；新提交者实例同样识别；暂存表丢失且无记录时报错 |
| `SlackerDbTableSinkTest` | ✅ | — | Flink SQL `INSERT INTO`，datagen 5000 行，并行度 2；聚合查询在规划时被拒；缺必填项报错 |
| 单元测试 | ✅ | | PG numeric 编码、暂存表命名、遗留判定、sink.id 校验、committable 序列化 |

实现中的发现（已体现在上文）：

- Flink 的 post-commit 全局提交者丢最后一个 checkpoint 的数据（§4）；
- 服务端 COPY 的列清单不接受带引号的标识符（§4.1）；
- 用 checkpoint id 判重对有界作业不成立，改用暂存表名（§4.2）；
- 提交者侧按 label 清理遗留暂存表会误删，改为 writer 恢复时清理（§4.3）。

## 14. P2 测试（2026-12-14）

`mvn -pl dbflink-sinker test`：25 个测试全部通过，连跑 3 次结果一致。

| 测试 | 单机 | DuckLake | 内容 |
|---|---|---|---|
| `UpsertJobTest.changelogIsAppliedExactlyOnceAcrossFailover` | ✅（目标表有主键） | ✅（无主键） | 1 个 source 分区产生 500 个 key 的 6000 次变更（插入、`-U/+U` 更新、最后一轮删除五分之一的 key），sink 按主键分到 3 个 writer，中途注入一次失败：最终 400 行，每个 key 是最后一次变更，被删的 key 不在，未声明列取默认值，无遗留暂存表，跨多个 checkpoint |
| `targetPrimaryKeyMustMatch` | ✅ | — | 目标表主键与 sink 不一致，启动失败 |
| `changelogNeedsPrimaryKey` | ✅ | — | 没有主键却收到 DELETE，任务失败，不写入 |
| `nullKeyFailsTheJob` | ✅ | — | 主键为 NULL，任务失败 |
| `builderChecksTheKey` | ✅ | | 缺 columns、主键不在列里、保留列名都在 build 时报错；大小写不敏感 |
| `SlackerDbTableSinkTest.upsertWithSql` | ✅ | — | Flink SQL `GROUP BY` 聚合写主键表，并行度 2：37 个桶，计数与求和正确，跨多个 checkpoint |
| `PrimaryKeySelectorTest` | ✅ | | 规范 key：小数尾零、字节数组、分隔、NULL 与空串 |

## 15. P3 性能（2026-12-14）

基准：`dbflink-sinker/src/test/java/org/slackerdb/dbflink/sinker/SinkBenchmark.java`，只在 `-Dbench=true` 时运行：

```
mvn -pl dbflink-sinker test -Dtest=SinkBenchmark -Dbench=true \
    [-Dbench.rows=10000000] [-Dbench.parallelism=1,4] [-Dbench.maxRows=500000] [-Dbench.checkpoint=1000] \
    [-Dbench.keys=1000] [-Dbench.appendOnly=true]
```

环境：12 核 macOS、16 GB，JDK 21，dbserver 内嵌在同一个 JVM，DuckLake 元数据和数据都在本地文件。表 8 列（2 BIGINT、2 VARCHAR、DECIMAL(18,2)、INTEGER、TIMESTAMP、BOOLEAN）。

**各步骤**（200 万行，一个连接）

| 步骤 | 单机 | DuckLake |
|---|---|---|
| 客户端：生成 + 编码（优化前 → 后） | 870 万 → 1330 万行/秒 | 同 |
| 直接 COPY 进目标表（上限参照） | 102 万行/秒 | 102 万行/秒 |
| COPY 进暂存表 | 105 万行/秒 | 103 万行/秒 |
| 提交：`INSERT ... SELECT` + DROP | 590 万行/秒 | 660 万行/秒 |
| upsert 提交（100 万变更）：DELETE USING / INSERT QUALIFY | 0.01 s / 0.11 s | 0.03 s / 0.16 s |

服务端多连接并发 COPY（总吞吐）：1/2/4/8 个连接，单机 100/174/264/334 万行/秒，DuckLake 101/130/190/281 万行/秒。

结论：瓶颈在服务端 binary COPY（`CopyDoneRequest` 用 DuckDB Appender 逐值写入，每个值一次 JNI），单连接约 100 万行/秒。暂存表比直接写目标表多出的只有提交那一步，约为 COPY 耗时的 15%。

**端到端作业**（1000 万行，checkpoint 1 秒，追加）

| 并行度 | 单机 | DuckLake |
|---|---|---|
| 1 | 96–99 万行/秒（P1 为 89 万） | 86–88 万行/秒（P1 为 85 万） |
| 4 | 230–270 万行/秒（P1 默认参数为 187 万） | 200–215 万行/秒（P1 为 166 万） |

缓冲大小（并行度 4）：每批 2 万行时 DuckLake 只有 99 万行/秒（每次 COPY 一个 Parquet 文件 + 一个快照），10 万行 166 万，25 万～100 万行都在 200～215 万（波动约 10%），单机对批次不敏感。checkpoint 10 秒的作业显得更慢，是因为作业只跑 5 秒左右、全部数据在结束时一次提交；持续写入时间隔不影响吞吐。

**upsert**（200 万变更，并行度 1 / 4）：主键分散（50 万个，每个 4 次，间隔很远）时 70 万 / 105 万变更每秒，暂存行数基本不减；热点主键（1000 个）时折叠后只写入 2000 行，249 万 / 365 万变更每秒（输入端成为上限）。

**DuckLake 存储**：追加 200 万行后 lake_data 为 180 MB（直接表、暂存表、目标表各一份），`ducklake_expire_snapshots` + `ducklake_cleanup_old_files` 后为 118 MB。DROP 掉的暂存表文件要等快照过期、清理后才删除。

**做了的优化**

1. DECIMAL 编码快速路径：未缩放值 < 2^53 时用 long 运算拆 base-10000 数字，不再经过字符串（原来是客户端最热的函数）；输出与通用路径逐字节相同（随机 20 万个值 + 边界值的测试）。纯编码耗时约减半。
2. upsert 缓冲内按 key 折叠：`LinkedHashMap<规范 key, 已编码行>`，同一个 key 只留最后一次变更；`max-rows` 计不同 key 数，`max-bytes` 计入每个 key 的估算开销（key 字符串 + 约 96 字节）。
3. `sink.buffer-flush.max-rows` 默认值 10 万 → 50 万（内存仍由 `max-bytes` 64 MB 限制）。

**评估过、没有做的**

- 编码与 COPY 流水并行（后台线程发上一批）：编码只占 COPY 耗时约 7%，收益不抵复杂度（异步错误处理、checkpoint 前等待）。
- 服务端 COPY 优化（Appender 逐值 JNI、`validateBinaryColumnCounts` 先扫一遍载荷）：这是 sink 吞吐的真正上限，但在 dbserver 核心路径上、影响所有客户端，且没有明显的优化空间。**决定（2026-12-15）：不做**；需要更高吞吐就加大写入并行度。
- 单机 `INSERT OR REPLACE`：upsert 提交本身只占很小一部分时间（100 万变更约 0.2 秒），没有必要。

## 16. moraine 集群测试（2026-12-16 – 12-18）

方案：`docs/DBFLINK-SINKER-CLUSTER-TEST.md`；结果：`docs/DBFLINK-SINKER-CLUSTER-RESULTS.md`。3 节点 moraine 集群（8 vCPU / 32 GB）、Flink 2.3.1 单独一台、S3 是单盘 MinIO（SILO），共 9 轮。

- **结果**：最后一轮 7 个用例全部 PASS（追加、upsert、杀主 3 次、随机杀节点 15 次和 10 次），期间没有一次续约超时；主节点被杀后 30–33 秒换主，作业不失败。
- **吞吐**（4 个写入子任务，不限速）：追加 5000 万行 246 秒（约 20 万行/秒，`max-rows` 50 万），checkpoint 10 秒时 318 秒；upsert 2000 万变更、500 万个 key 181 秒。
- **改动**：第 3 轮两例各少 3–4 行，原因是暂存表的内联数据在集群上读不出来、提交却记成成功。sinker 因此对暂存 schema 关闭内联，并在提交时核对行数（§4.2，`df75454e`）；
  根因在上游 DuckLake 和 moraine，已报告并修复或在修复中（结果文档"总结"）。
- **运维**：对象存储只有一块盘时，自动合并会把写延迟推到约 1 秒，默认的租约时序（1 / 3 / 5 / 1 秒）会反复换主；测试环境用 3 / 20 / 30 / 10 秒。
  这是集群配置，与 sinker 无关，写在手册第 17 章"租约时序"。
