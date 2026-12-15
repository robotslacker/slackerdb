# dbflink-sinker 模块设计（讨论稿）

状态：讨论稿第 1 版（2026-12-14）。P0 的 SQL 能力验证已做（§8），代码未开始。

## 1. 目标与范围

`dbflink-sinker` 是一个 **Flink 2.x 连接器**，跑在 Flink 作业里，经 PG 协议把数据写入 SlackerDB。dbserver 不需要改动。

| 项目 | 要求 |
|---|---|
| Flink 版本 | 2.x（Sink V2 API；2.x 已移除旧的 `SinkFunction`） |
| 写入模式 | 以 **append** 为主；也支持 **upsert / changelog**（`+I/-U/+U/-D`） |
| 语义 | **必须 exactly-once**；at-least-once 作为可选的低延迟模式 |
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
4. `COPY FROM STDIN` 不支持 `BIGNUM/BIT/INTERVAL/TIME_NS/VARIANT`（`docs/zh_cn/13-known-issues.adoc`）。

由此得出核心设计：**每个子任务只写自己的暂存表，每个 checkpoint 只由一个全局提交者用一个事务并入目标表**。这样目标表在任一时刻只有一个写事务，单机和集群走同一条路径。

## 3. 总体架构

```
 Flink 作业                                              SlackerDB（单机或任一集群节点）
 ┌──────────────────────────────────────────┐
 │ SinkWriter #0..N-1                        │  COPY   ┌──────────────────────────────────┐
 │  缓冲 → COPY 到本 checkpoint 的暂存表 ─────┼────────▶│ __dbflink.stg_<sink>_<sub>_<ckpt>_<rnd> │
 │  prepareCommit：最后一次 COPY，            │         └──────────────────────────────────┘
 │  产出 committable(暂存表名, 行数, ckpt)    │
 └───────────────┬──────────────────────────┘
                 │ pre-commit topology：.global() 汇到 1 个提交者
 ┌───────────────▼──────────────────────────┐  一个事务 ┌──────────────────────────────────┐
 │ Committer（只有 subtask 0 实际工作）       │────────▶│ 目标表  +  __dbflink.ckpt_<sink>     │
 │  查状态表 → 已提交则跳过                  │         │ DROP 已并入的暂存表                │
 │  否则：并入目标表 + 写状态行 + DROP 暂存表 │         └──────────────────────────────────┘
 └──────────────────────────────────────────┘
```

- `sinkId`：用户配置的稳定标识（必填，exactly-once 时用于状态表和暂存表命名；默认取 Flink 算子 uid）。
- 暂存与状态都放在专用 schema `__dbflink`（可配置 `sink.staging-schema`）。集群模式下它们是 DuckLake 表，存放在共享存储上，换节点、换主后依然可见；**这是 exactly-once 的前提**：checkpoint 完成时数据必须已经持久化在服务端。

## 4. exactly-once 协议

基于 Flink 2.x Sink V2：`Sink` + `SupportsWriterState`（不需要）+ `SupportsCommitter<DbFlinkCommittable>` + `SupportsPreCommitTopology`（把 committable `.global()` 到一个提交者；社区讨论中的全局提交者做法，其余 N-1 个提交者实例不会收到数据）。

### 4.1 Writer

1. 第一次写入某个 checkpoint 周期时：`CREATE TABLE __dbflink.stg_<sink>_<subtask>_<ckpt>_<rnd8>`（列 = 目标列；upsert 模式另加 `__op CHAR(1)`、`__seq BIGINT`）。`rnd8` 保证同一 checkpoint id 在重试时也不会撞名。
2. 缓冲满（`sink.buffer-flush.max-rows` / `max-bytes`）就 `COPY ... FROM STDIN (FORMAT binary)` 进暂存表，自动提交。这只是持久化，**对目标表的读者不可见**。
3. `prepareCommit()`（checkpoint barrier 到达）：把剩余缓冲 COPY 进去，产出 `committable{sinkId, subtask, checkpointId, stagingTable, rows}`；空周期不建表、不产出。
4. 有界流结束（batch 模式）时 Flink 以 `Long.MAX_VALUE` 作为最后一个 checkpoint，按同样路径处理。

### 4.2 Committer（单一全局提交者）

对每个 checkpoint 的所有 committable，**按 checkpoint id 升序**逐个执行：

```sql
BEGIN;
-- 幂等：已提交过就只清理
SELECT 1 FROM __dbflink.ckpt_<sink> WHERE checkpoint_id = :ckpt;      -- 有 → DROP TABLE IF EXISTS 各暂存表; COMMIT; 结束
-- 并入（append 模式）
INSERT INTO <target>(cols) SELECT cols FROM stg_a UNION ALL SELECT cols FROM stg_b ...;
-- 并入（upsert 模式）见 §5
INSERT INTO __dbflink.ckpt_<sink>(checkpoint_id, rows, committed_at) VALUES (:ckpt, :rows, now());
DROP TABLE stg_a; DROP TABLE stg_b; ...
COMMIT;
```

- **结果未知**（COMMIT 发出后连接断开、`08006`、换主）：重连后重新执行整个过程，状态表决定是否已生效，不会重复也不会丢。
- **可重试错误**：`57P03`（节点暂不可服务，语句未执行）、`25006`（被 fence，未写入）、`08xxx`（连接断开）、DuckLake 提交冲突、单机 `Conflict on update!`。退避重试 `sink.commit.max-retries` 次（默认 10，指数退避上限 30 s），**必须新建连接**（集群文档：断开的连接不会自己恢复）。超过次数则抛错，作业从最近 checkpoint 恢复，committable 由 Flink 重放，仍然幂等。
- **状态表**：每个 sink 一张 `__dbflink.ckpt_<sink>`，只有这个 sink 的全局提交者写，所以集群下也不会和别的 sink 冲突。每次提交顺带 `DELETE` 掉 `sink.state.retain` 个以前的记录（默认保留 100 条）。
- **孤儿暂存表**：作业在 checkpoint 完成前失败，留下的暂存表不在任何 committable 里。提交者每次成功提交 ckpt C 后，清理本 sink 下 `ckpt ≤ C` 且不属于本次 committable 的暂存表；作业启动时也做一次同样的清理（以恢复的 checkpoint id 为界）。`stop-with-savepoint` 之后不再运行的 sink，提供 `CALL`/管理脚本手动清理（P2 交付）。

### 4.3 可见性与延迟

exactly-once 模式下，数据在 **checkpoint 完成 + 一次提交** 之后才可见，端到端延迟 ≈ checkpoint 间隔。建议 checkpoint 间隔 10 s～60 s；集群下每次提交要经主节点写 S3（单行约 12 ms），间隔过短会产生大量小 Parquet 文件和元数据提交。

## 5. upsert / changelog

前提：Flink 表声明了 `PRIMARY KEY ... NOT ENFORCED`（DataStream 用 `keyColumns(...)`）。连接器在 sink 前自动 `keyBy(key)`，保证同一个 key 只进同一个子任务，子任务内用 `__seq` 记录到达顺序。

- writer 端：`-U` 丢弃（后面跟着 `+U`），`+I/+U` 记为 `__op='U'`，`-D` 记为 `__op='D'`；可选在缓冲内按 key 折叠，只留最后一条（`sink.upsert.pre-fold`，默认开）。
- 提交事务（两种模式通用，不依赖主键与 MERGE 多分支）：

```sql
CREATE TEMP TABLE __chg AS
  SELECT * FROM (SELECT * FROM stg_a UNION ALL SELECT * FROM stg_b ...)
  QUALIFY row_number() OVER (PARTITION BY k1, k2 ORDER BY __seq DESC) = 1;
DELETE FROM <target> t USING __chg c WHERE t.k1 = c.k1 AND t.k2 = c.k2;
INSERT INTO <target>(cols) SELECT cols FROM __chg WHERE __op = 'U';
```

  key 落在不同子任务里，不同子任务的 `__seq` 不可比较，但同一个 key 只来自一个子任务，所以 `PARTITION BY key ORDER BY __seq` 是正确的。
- 单机且目标表有主键时可选 `INSERT OR REPLACE` + `DELETE` 代替 DELETE+INSERT（`sink.upsert.strategy=auto|delete-insert|replace`），先做基准再决定默认值。
- **集群下的限制**（DuckLake 表级冲突）：同一张目标表上不能有其他会做 UPDATE/DELETE 的写者。外部作业改这张表，或两个 upsert sink 写同一张表，都会让提交反复冲突。文档里写明"一张 upsert 目标表只配一个 sink"；append 目标表没有这个限制，但外部的 DELETE/UPDATE 仍会让 append 提交冲突并重试。

## 6. at-least-once 模式（`sink.semantic=at-least-once`）

不建暂存表，writer 直接写目标表：append 直接 `COPY` 进目标表；upsert 每次 flush 时把本批数据 COPY 进临时表，再在一个事务里执行 DELETE+INSERT。checkpoint 时 flush。

- 单机：子任务之间 key 互不相交，可以并发写；
- 集群：append 可以并发；**upsert 同一张表的并发 DELETE 会冲突**，所以集群 upsert 强制 writer 并行度为 1，或者自动退回到 exactly-once 路径（P1 决定，倾向于后者，只保留一条 upsert 写路径）。

## 7. 配置项（Flink SQL）

```sql
CREATE TABLE ods_events (... ) WITH (
  'connector' = 'slackerdb',
  'url' = 'jdbc:slackerdb://n1:5432,n2:5432,n3:5432/db',   -- 多地址：轮询 + 故障转移
  'username' = 'main', 'password' = '',
  'table-name' = 'ods.events',
  'sink.id' = 'ods_events_v1',            -- exactly-once 必填，作业升级保持不变
  'sink.semantic' = 'exactly-once',       -- | at-least-once
  'sink.write-mode' = 'auto',             -- auto(有主键=upsert) | append | upsert
  'sink.buffer-flush.max-rows' = '100000',
  'sink.buffer-flush.max-bytes' = '64mb',
  'sink.copy-format' = 'binary',          -- binary | csv
  'sink.staging-schema' = '__dbflink',
  'sink.commit.max-retries' = '10',
  'sink.parallelism' = '4'
);
```

`url` 的多地址：dbdriver 是否已支持多 host 需确认；不支持就由连接器自己轮询（P1）。

类型映射：Flink `BOOLEAN/TINYINT…BIGINT/FLOAT/DOUBLE/DECIMAL/CHAR/VARCHAR/STRING/BYTES/DATE/TIME/TIMESTAMP/TIMESTAMP_LTZ` 对应 DuckDB 同名类型；`ARRAY/MAP/ROW` 走 csv 或拒绝（binary COPY 对嵌套类型的支持待测）；`INTERVAL` 等 COPY 不支持的类型在**作业启动**时校验报错，不等到运行期。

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
  pom.xml                       artifactId slackerdb-dbflink-sinker，maven.compiler.release=17
  src/main/java/org/slackerdb/dbflink/sinker/
    DbFlinkSink.java            Sink + SupportsCommitter + SupportsPreCommitTopology，builder
    DbFlinkSinkWriter.java      缓冲、COPY、暂存表生命周期
    DbFlinkCommittable.java     + serializer（带版本号）
    DbFlinkCommitter.java       幂等提交、重试、孤儿清理
    ConnectionProvider.java     多地址、错误码分类、重连
    copy/BinaryCopyEncoder.java RowData → PG binary COPY
    sql/SqlGenerator.java       append / upsert 提交 SQL
    table/SlackerDbDynamicTableSinkFactory.java   identifier = slackerdb
  src/main/resources/META-INF/services/org.apache.flink.table.factories.Factory
  src/test/java/...             MiniCluster + 内嵌 dbserver 集成测试
```

- Flink 依赖 `provided`；dbdriver shade 并重定位到 `org.slackerdb.dbflink.shaded.*`，避免和作业里的 PG 驱动冲突；
- 根 POM 用 profile `-Pflink` 收录这个模块，默认构建不带（不拖慢主构建、不把 Flink 拉进离线包）。是否进离线包 `offline/` 另行决定；
- 文档：本设计稿；用户手册新增 `docs/zh_cn/20-flink.adoc` 和英文版。

## 10. 测试计划

1. 单元测试：SQL 生成、binary 编码、committable 序列化兼容。
2. 集成测试（MiniCluster + 内嵌 dbserver，单机与 DuckLake 本地元数据两种）：
   - append / upsert 正确性；
   - **exactly-once 故障注入**：checkpoint 前、prepareCommit 后、提交事务中、COMMIT 后结果返回前分别杀掉 TaskManager 或断开连接，最终行数与内容和输入完全一致；
   - savepoint 停止后恢复、改并行度后恢复。
3. 集群（PVE / SILO，`tools/` 现有多节点脚本）：3 节点，写入中途杀主节点，验证无丢无重、恢复时间；吞吐基准（append 行/秒、checkpoint 提交耗时）。

## 11. 阶段

| 阶段 | 内容 | 出口 |
|---|---|---|
| P0 ✅ | SQL 能力验证（§8） | 本文 |
| P1 | 模块骨架；exactly-once append（单机 + DuckLake）；DataStream + SQL 接口；错误分类与重试；moraine 集群待验证项 | 故障注入测试全过，append 在单机与集群可用 |
| P2 | upsert / changelog；孤儿清理工具；at-least-once 模式 | upsert 故障注入测试全过 |
| P3 | 性能：binary 编码优化、提交耗时、集群写放大的度量与参数建议；用户手册 | 基准报告 |
| P4（可选） | 集群 append 零拷贝：暂存 Parquet 直接用 `ducklake_add_data_files` 登记到目标表，省掉第二次写；Flink CDC Pipeline `DataSink` | 另行评审 |

## 12. 未决问题

1. 支持的 Flink 2.x 最低版本（建议跟当时最新的 2.x 小版本，只支持一条版本线）。
2. 集群 at-least-once upsert：强制并行度 1，还是统一走 exactly-once 路径。
3. `sink.id` 默认值：要求必填（安全），还是默认取算子 uid（方便，但用户改 uid 会丢失幂等状态）。
4. 模块是否进发行包与离线包。
