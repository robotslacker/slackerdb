# DuckLake 内联数据丢行 / `Cannot open file "ducklake_inlined_data_*"` 的根因

日期：2026-12-16。环境：本机 macOS，DuckDB JDBC 2.0.1.0，moraine 本地构建（fd00a55，DuckLake 钉在 32721f5 加 moraine 补丁 0012–0018）。
复现程序：[`tools/cluster-poc/inline-cache/`](../tools/cluster-poc/inline-cache/README.md)。

## 结论

dbflink-sinker 集群测试里的两种现象是**同一个 bug**：

- 主节点直接挂载 moraine 读时报 `IO Error: Cannot open file "ducklake_inlined_data_<表>_<版本>"`；
- 成员经 REST 读时**不报错、静默少掉内联的那几行**（第 3 轮 C2r500000a 少 3 行、C3cp10000a 少 4 行）。

数据和元数据在存储里都是对的，坏的是 **DuckLake 进程内按结构版本号缓存的目录**。两处缺陷叠加：

1. **DuckLake（上游代码，moraine 照搬）**：按结构版本取表的 `GetTableAtSchemaVersion(表, V)`，在这张表没有恰好在 V 改过结构时，
   退回用**这张表的建表快照**，却仍以 **V** 作为缓存键，把那个快照的目录放进整个进程共享的缓存。建表快照之后才建的表，
   在这份"版本 V"的目录里都不存在。之后谁按版本 V 找这些表都找不到。
2. **moraine**：并发提交排队时，moraine 把提交接到最新的 head 上，按 head 重新计算快照的结构版本号
   （`seal_snapshot`：`base.snapshot.schema_version + schema_changed`），但 DuckLake 事先算好、放在
   `RegisterInlineTable` 里的内联表名和登记版本不变。几张表的内联表因此登记在同一个版本上，而它们都没有在这个版本改过结构。
   这让缺陷 1 在并发写入时几乎必然触发。

与 `FLUSH_INLINED_DATA` 维护**无关**（关掉刷写照样复现）；频繁刷写反而会把内联行及时写成 Parquet，掩盖这个问题。

## 现象与复现结果

`InlineCacheLoad`：同一个 JVM 里一个 moraine 主节点（`ducklake_rest_serve`）和一个 REST 成员。仿照 sinker，4 个成员写入者并发
`CREATE TABLE ... AS SELECT ... LIMIT 0` 建暂存表，各写一大批（Parquet）和 1–8 行尾行（内联）；提交者在一个事务里
`INSERT INTO 目标 BY NAME SELECT * FROM 暂存表`、记状态表、删暂存表。每轮比对行数。

| 条件 | 结果 |
|---|---|
| 提交者在成员，无刷写，10 轮 | 3 轮少行：`INSERT ... SELECT` 的行数正好等于 Parquet 里的行数，尾行全丢，不报错 |
| 提交者在主节点，无刷写，10 轮 | 6 轮报 `Cannot open file "ducklake_inlined_data_7_8"` 等 |
| 提交者在成员，每 500 ms 刷写 | 未见少行；刷写偶发失败（`DuckLakeDataFlusher: failed to find table entry for given schema version`，以及与删表竞争的 `not found: table N`） |
| 出错后**新进程**重新挂载同一个库 | 一切正常：尾行在、`ducklake_inlined_data_7_8` 可读 |
| 出错的进程里，同一条连接直接查元数据表 `ducklake_inlined_data_7_8` | 能读出这几行；紧接着扫描用户表仍然报错 |

`count(*)`、`count(列)` 由统计信息回答，看不出问题；要真正扫描（如加 `WHERE`、`INSERT ... SELECT *`）才会暴露。

## 机制

一次失败的读（加诊断日志后的实际输出）：

```
GetTableAtSchemaVersion miss: table 7 version 8 begin_snapshot 7;
cached catalog for key 8 loaded at snapshot 6 (version 8)
```

1. 快照历史（同一次运行）：

   | 快照 | 快照的结构版本 | 内容 | 内联表登记 |
   |---|---|---|---|
   | 4–7 | 4–7 | 并发建暂存表 4、5、6、7 | 只有表 4 在建表时登记了 `4_4`；5、6、7 建表时没有登记（推测与并发建表的冲突重试有关，moraine 里留有一个空的 `7_4`，未细查） |
   | 12 | 8 | 表 7 首次写内联 | `7_8`（版本 8） |
   | 14 | 9 | 表 5 首次写内联 | `5_8`（版本 **8**） |
   | 15 | 10 | 表 6 首次写内联 | `6_8`（版本 **8**） |

   `ducklake_schema_versions` 里表 5、6、7 都只有建表那一行（版本 5、6、7）。
2. 扫描表 6 时，DuckLake 为内联表 `6_8` 取表定义：`GetTableAtSchemaVersion(6, 8)`。`GetBeginSnapshotForSchemaVersion`
   找不到表 6 在版本 8 的记录，退回表 6 的建表快照 6，构造 `DuckLakeSnapshot(6, 版本 8)`；`GetSchemaCacheEntry`
   以 `SchemaCacheKey(8)` 为键，加载快照 6 的目录放入缓存。快照 6 时表 7 还不存在。
3. 之后扫描表 7：`GetTableAtSchemaVersion(7, 8)` 命中这份缓存，找不到表 7，返回空。
   - 直接挂载：`DuckLakeMultiFileReader::TryCreateInlinedDataReader` 返回 nullptr，扫描把内联条目当普通 Parquet 文件打开，
     本地文件系统报 `Cannot open file "ducklake_inlined_data_7_8"`；
   - 经 REST：同一张表的尾行不出现在结果里，不报错（REST 服务端具体在哪一步丢掉，未细查；修复缺陷 1 后不再发生）；
   - 刷写：`DuckLakeDataFlusher: failed to find table entry for given schema version`。
4. 缓存跨事务、跨连接共享，所以这个进程之后一直读不到；新进程缓存为空，先按正确的快照加载就正常。
   第 3 轮"第一次提交报错、作业重启后重放少行"即是：重放发生在成员上，走 REST 路径，静默少行。

### 不需要并发的确定性复现（DuckLake 自带的 DuckDB 元数据库同样触发）

`InlineCacheRepro`，一条连接、按顺序：

1. 挂载时 `DATA_INLINING_ROW_LIMIT 0`；建表 a、b，往 b 写 3 行（Parquet）。
2. `set_option('data_inlining_row_limit', 100)`；往 a 写 2 行：补建 `ducklake_inlined_data_1_3`，登记版本 3（快照 4 的结构版本就是 3）；
   a 的结构版本记录只有建表时的 1。
3. 再建表 d（版本 4）。
4. 新进程：

```
b@4         -> [0, 1, 2]
a, 然后 b@4  -> Catalog Error: Table with name b does not exist at version 4!
```

读 a 时以"版本 3"缓存了快照 1（a 的建表快照）的目录，其中没有 b；随后按快照 4（版本 3）读 b 就找不到了。
DuckDB 元数据库与 moraine 结果相同，所以缺陷 1 在 DuckLake 本身；只是没有 moraine 的版本号错位时，通常要靠时间旅行才会碰上。

## 试验性修复与验证

只为确认根因，未提交到任何仓库（diff：[`experiment-catalog.diff`](../tools/cluster-poc/inline-cache/experiment-catalog.diff)，已还原构建）：
`GetTableAtSchemaVersion` 先取退回得到的快照，再以**该快照自己的结构版本**（与 V 取较小者）构造 `DuckLakeSnapshot`，
保证缓存键与加载的快照一致。

| 用例 | 修复前 | 修复后 |
|---|---|---|
| 确定性复现（moraine 元数据库） | `b does not exist at version 3` | 正确 |
| 并发压测，提交者在主节点，10 轮 | 6 轮报错 | 0 错 |
| 并发压测，提交者在成员，10 轮 | 3 轮少行 | 0 错 |

## 上游提交（2026-12-16）

| 项目 | 链接 | 内容 |
|---|---|---|
| DuckLake issue | duckdb/ducklake#2055 | 缺陷 1，纯 SQL 复现（DuckDB v2.0.1 与 main 都复现） |
| DuckLake PR | duckdb/ducklake#2056 | 取不大于 V 的最后一条版本行及其自身版本；建表退回分支用建表快照自己的版本；新增 `test/sql/data_inlining/data_inlining_table_at_unchanged_version.test` |
| moraine issue | morainedb/moraine#667 | 缺陷 1 + 缺陷 2（rebase 后内联表登记版本不随提交版本变化）与并发压测数据 |
| moraine PR | morainedb/moraine#668（Draft，等 #2056 合入） | 补丁 0018 移植 #2056，覆盖实现改为 `GetSchemaVersionRowSnapshot`；新增 `test/sql/table_at_unchanged_schema_version.test`。只修缺陷 1 |
| moraine PR | morainedb/moraine#669（Draft） | 缺陷 2：请求被接到 schema 版本已变的 head 上时，把高于基线版本的内联表登记与内联行改到提交实际得到的版本；低于等于基线版本的已提交内联表不动；基线快照已不存在时按冲突拒绝 |

正式补丁（不是上面的试验性修改）下的验证：moraine `cargo xtask e2e` 全部阶段通过，`test/sql` 12 个文件 1837 个断言通过；
`InlineCacheLoad` 不刷写，提交者在成员、在主节点各 10 轮，均 0 丢行 0 失败。DuckLake main 上
data_inlining、deletion_inlining、schema_evolution、alter、compaction、branches、rest、table_changes、rewrite_data_files 全部通过。

缺陷 2 的修复（#669）单独验证：不带补丁 0018，`cargo test -p moraine` 与 `cargo xtask e2e` 全部通过；`InlineCacheLoad`
不刷写，提交者在成员、在主节点各 10 轮，均 0 丢行 0 失败。两个修复各自都能消除并发压测中的问题，合起来更稳妥：
#668 修读取侧的缓存，#669 让登记的版本本身正确（同一提交里有 `ALTER` 时，错位版本可能指向与内联行不一致的列布局）。
失败尝试留下的空内联表（`7_4`）是否随之消失，尚未单独核实。

## 修复建议（原始分析）

- **DuckLake**（`ducklake_catalog.cpp` 的 `GetTableAtSchemaVersion`，以及 `DuckLakeMetadataManager::GetBeginSnapshotForSchemaVersion`
  的退回分支）：按版本 V 取表时，应取这张表在 V 时生效的结构版本（不大于 V 的最后一次变更）及其开始快照，并以**那个**版本作缓存键；
  任何情况下都不要用版本号与快照不一致的组合去填缓存。moraine 的覆盖实现 `metadata_manager_schema.cpp` 需要同样的修改。
- **moraine**：提交被接到新 head 上、结构版本号变了时，`RegisterInlineTable` 的版本（以及内联表名）应当随之改为提交实际得到的版本，
  或在应用时解析；冲突重试失败的尝试不应留下内联表结构记录（本例中多出一个空的 `7_4`）。
- 刷写与删表竞争时报 `not found: table N`，应报可重试的冲突（次要）。

## 对 SlackerDB 的影响

- **dbflink-sinker**：已有的两处防护仍然需要——提交时核对行数（`Row count mismatch` 回滚并失败），以及暂存 schema 关闭内联
  （暂存表不再有内联数据，这个 bug 碰不到）。目标表仍按默认内联。
- **dbsyncer 集群（保留数据内联，见 `DBSYNCER-MYSQL-PLAN.md` 4.2）**：dbsyncer 是目标表的唯一写入者，但同一个库里别的写入者并发建表、
  首次写内联时，同样会出现缺陷 2 的版本号错位，进而让 dbsyncer 的目标表或 `sysaux` 状态表读错。上游修复之前，
  集群模式需要在提交后核对（行数/校验和），发现不一致就让作业失败，不能推进检查点。
- 集群里任何经 REST 的读取都可能静默少行，不限于这两个模块。
