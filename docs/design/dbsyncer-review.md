# dbsyncer 模块代码梳理与问题清单

日期：2026-11-17

## 1. 当前分层

```text
DbSyncerModule
 ├─ SyncController                 REST 路由/参数校验/响应
 ├─ JobManager                     作业生命周期、reload、maxJobs
 ├─ JobRuntime                     单作业状态机、快照、CDC、攒批、检查点
 │   ├─ BatchBuffer               跨源事务事件缓冲
 │   ├─ TableRouter               源表解析 → TableMapping
 │   ├─ PostgresSource / MySqlSource
 │   └─ DuckDbWriter              目标事务、DML、快照、DDL
 ├─ SyncStateStore                sysaux 状态表/检查点
 └─ DuckDbTarget / DuckDbHost     DuckDB 单写线程/连接
```

配置层：`SyncConfigLoader → ConfigBinder → ConfigValidator → ConfigFingerprint`。

## 2. 本轮已清理

- 修正仓库 `.gitignore`：原来的 `target` 规则把 Java 包 `org.slackerdb.dbsyncer.target` 整体忽略，导致 `DuckDbWriter`、`DuckDbTarget`、`TableMapping` 等核心文件从未进入 Git。现已改为只忽略 Maven 构建目录。

- 删除 `SourceRowFetcher`、`DuckDbWriter.RowFetcher`、`rowFetcher` 及其配置刷新逻辑；缺失行回源补齐已不存在。
- 删除 `targets.<name>.createSchema` / `createTable`。它们只被绑定、从未参与建表，属于“配置了但不生效”的假开关。
- 删除 `TargetColumn.metadata` 及 `_cdc_*` 残留分支。
- 删除 `DuckDbWriter` 的 `upsertRows`、`deleteByAllColumns`、旧 `applyUpdate`/`updatePresentColumns`，UPDATE 统一走 `INSERT OR REPLACE INTO`。
- 删除 `ChangeBatch.bytes`、`TxPosition.gtidSet`（GTID 不再支持）、`SyncMetrics.rowsApplied/queueDepth/lastEventAt`。
- 删除 `SourceTable.requiredColumn/hasPrimaryKey/mapByName/from`、`TargetTable.columnNames`。
- 删除 `JobState.RETRYING`；重连期间状态保持 `STREAMING`。
- 删除未使用的 `PostgresSource.snapshot`（仅保留 `snapshotAll` 和 `snapshotTable`）。
- 修正 `JobConfig.autoStart` 默认值为 `false`，与文档和模块总开关一致。

## 3. 本轮修复

- `BatchBuffer` 增加 `maxBufferedEvents`（默认 100000），达到上限立即 flush，避免高吞吐时无限堆积。
- flush 失败时把取出的 pending 事件重新放回队首，避免检查点异常时静默丢批。
- PG 的 `appliedLSN` 只在目标批提交并写检查点后 ACK；读取线程不再提前反馈。
- 源连接重连前调用 `FlushHandler`，先提交缓冲批，避免重连后重放与缓冲重复。
- MySQL DDL 前先 flush 缓冲，DDL 后再 flush 一次，避免旧结构行事件写入新结构。
- MySQL 动态表映射改为 `ConcurrentHashMap`，降低 DDL 与 flush 并发读写风险。

## 4. 重要问题

### P0：`target` 包曾被 Git 忽略

`.gitignore` 的 `target` 规则会匹配 `org/slackerdb/dbsyncer/target/`，核心文件在仓库中缺失。
已改为 `/target/`、`/*/target/`、`/*/*/target/`；这些文件已重新纳入工作区并 `git add`；提交时不要遗漏。

### 已修复：DDL 与检查点同一事务

MySQL DDL 现在通过 `DuckDbWriter.applyDdlTransaction` 在同一个 DuckDB 事务内执行 DDL 和写检查点；失败整体回滚，DDL 前先 flush 行事件。

### 已改善：INSERT append 与快照/重放重叠

resync 现在使用快照事务内取得的 LSN/binlog position 作为 CDC 起点，缩小重叠窗口；PG 使用快照事务内 `pg_current_wal_lsn()`，MySQL 使用 `START TRANSACTION WITH CONSISTENT SNAPSHOT` 后的 `SHOW MASTER STATUS`。

仍建议使用 PG 导出快照或 MySQL 锁定位点，彻底消除快照开始瞬间与位点读取之间的窗口。

### 已修复：删除作业清理 PG slot/publication

删除非运行作业时，对**自动派生**的 slot/publication 做 best-effort 清理；显式配置的名称不自动删除，避免误删共享对象。运行中删除的 orphan 作业在停止后清理。

### 已修复：resync 的表重建原子性

`DuckDbWriter.rebuild` 现在在一个 DuckDB 事务内完成所有 DROP/CREATE；失败回滚到 resync 前的表结构。

### 已改善：DDL 解析器覆盖范围

已补齐常见语法：`ALTER TABLE ... RENAME TO`、多表 `DROP TABLE`、`ADD/DROP COLUMN IF [NOT] EXISTS`、列默认值、索引/约束、视图/库/触发器/函数/存储过程/事件、分区/表选项等。README 已列出支持与忽略矩阵；无法翻译的语句仍暂停。

### 已修复：MySQL 动态 schema list 线程安全

`JobRuntime` 的 `mappings` 改为 `CopyOnWriteArrayList`，`byKey` 为 `ConcurrentHashMap`；DDL 增删与 flush 读取不再触发并发修改。

### 已修复：flush 持续失败会暂停

连续 3 次 flush 失败会停止源读取、中断 runner 并转 `PAUSED`，`lastError` 保留原因。

### 已修复：缓冲字节上限

新增 `batch.maxBufferedBytes`（默认 64 MiB），按行键/值估算，达到事件数或字节上限任一即 flush。

### P2：PG slot 缺失后的恢复路径

有检查点但 slot 被删除时，`prepare(checkpointExists=true)` 会失败，而不是自动重建 slot。
这避免静默丢 WAL，但需要文档明确“slot 丢失必须 resync”。

### 已修复：移除未使用 gtid_set

`v$dbsync_checkpoint.gtid_set` 已从建表、读写和 `Checkpoint` 模型删除；旧状态库启动时执行 `DROP COLUMN IF EXISTS` 迁移。

### P3：文档与代码的同步风险

模块经过多轮删配置，README 是主要契约，设计文档仍可能残留历史描述。
建议每次配置变更只改 README + 示例 YAML，设计文档标注“历史设计”而非逐项同步。

## 5. 建议的下一步

1. 先修 P1 的 DDL 原子性和 snapshot/CDC 重叠，这是数据正确性问题。
2. 补 PG 作业删除时的 slot/publication 清理。
3. 为 `BatchBuffer` 增加字节上限和 flush 失败状态机。
4. 给动态 MySQL schema 修改加统一锁，并补多表 DDL 并发测试。
5. 用 PG/MySQL 各跑一轮：攒批、stop flush、断线重连、resync、DDL。
