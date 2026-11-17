# dbsyncer 开发指南

本文面向维护者，说明 `dbsyncer` 模块的目录划分、核心类职责、主要流程和当前设计约束。

配置项和 API 的对外契约见 `README.md`；本文重点讲实现。

---

## 1. 模块定位

`dbsyncer` 是 dbserver 的内置模块，不是 PF4J 插件：

- 数据源：PostgreSQL 逻辑复制（`pgoutput`）、MySQL ROW binlog；
- 目标：当前 dbserver 实例的内嵌 DuckDB；
- 模式：先快照，再持续应用 INSERT / UPDATE / DELETE；
- 状态：检查点、表状态、运行记录保存在目标实例的 `sysaux.v$dbsync_*` 表；
- 管理：通过 Javalin 的 `/dbsyncer/*` 路由控制，不做鉴权。

模块不直接持有 dbserver 的 `DBInstanceX`，只依赖：

- `DuckDbHost`：复制宿主的 DuckDB 连接；
- `Javalin`：注册管理路由；
- 配置文件路径和 `plugin-dbsyncer.*` 属性。

---

## 2. 目录结构

```text
dbsyncer/
├─ README.md                 对外配置/API/运维说明
├─ devGuide.md               本文件
├─ pom.xml
└─ src/main/java/org/slackerdb/dbsyncer/
   ├─ DbSyncerModule.java    模块装配与生命周期
   ├─ DbSyncerConfigException.java
   ├─ api/                   管理 API
   ├─ config/                YAML 模型、绑定、校验
   ├─ engine/                作业、攒批、状态、检查点模型
   ├─ source/                数据源抽象、PG/MySQL 实现
   ├─ state/                 状态表访问
   ├─ target/                DuckDB 目标、表映射、写入
   └─ util/                  标识符转义
```

### 2.1 `api`

| 文件 | 职责 |
| --- | --- |
| `SyncController` | 注册 `/dbsyncer/status`、`/jobs`、`/jobs/{name}`、`start`、`stop`、`validate`、`reload`；统一响应信封和状态码 |

`start` 是异步接口，固定返回 `202`，不等待快照或 CDC 启动；请求体只接受 `resync` 布尔值。

### 2.2 `config`

| 文件 | 职责 |
| --- | --- |
| `SyncConfig` | 配置模型；`Defaults`、`ConnectionConfig`、`TargetConfig`、`JobConfig`、`TablesConfig`、`TableRule`、`ColumnRule`、`ReplicationConfig`、`SnapshotConfig` |
| `SyncConfigLoader` | 读取 YAML、要求单文档、转交绑定和校验 |
| `ConfigBinder` | 手写严格绑定；未知键报错；密码只接受明文；处理默认值和作业级快照继承 |
| `ConfigValidator` | 跨对象校验：作业名、引用、target schema、表规则、目标表归属 |
| `ConfigFingerprint` | 配置哈希，用于 `reload` 判断定义是否变化 |
| `ConfigMerge` | PG 连接级 `replication` 默认值 + 作业级覆盖 |

配置模型只保留当前支持的键。`targets.<name>` 只有 `schema`；不再有 `type`、`createSchema`、`createTable`、`conflict`、`includeMetadata`、`updateMissingRow` 等字段。

### 2.3 `engine`

| 文件 | 职责 |
| --- | --- |
| `JobManager` | 作业注册表、`reload`、`maxJobs`、自动启动、全部停止 |
| `JobRuntime` | 单作业状态机、快照、CDC、攒批、flush、检查点、错误处理 |
| `BatchBuffer` | 跨源事务事件缓冲；按时间/事件数/字节数触发 flush |
| `ChangeEvent` | 单条逻辑变更：INSERT/UPDATE/DELETE/TRUNCATE |
| `ChangeBatch` | 一个源事务或多次 flush 聚合后的事件集合 + 结束位点 |
| `BatchBuffer.Pending` | flush 快照，含事件、位点、估算字节数 |
| `TxPosition` | 统一位点：PG LSN 或 MySQL `(file, position)` |
| `JobState` | `STOPPED/STARTING/SNAPSHOT/STREAMING/STOPPING/PAUSED/FAILED/COMPLETED` |
| `SyncMetrics` | 无锁计数器和最近提交时间 |
| `SyncPauseException` | 需要暂停作业的业务异常（如 MySQL DDL 失败） |

### 2.4 `source`

| 文件 | 职责 |
| --- | --- |
| `SourceConnections` | 按连接配置打开 JDBC 连接，设置超时和属性 |
| `SourceTable` / `SourceColumn` | 源表元数据 |
| `TableMappingRef` | 快照回调里只暴露源 schema/table，避免 source 反向依赖 target |
| `BatchConsumer` | CDC 批次回调 |
| `SnapshotConsumer` | 单表快照行回调 |
| `SnapshotTableConsumer` | resync 全表一致性快照的 begin/rows/end 回调 |
| `FlushHandler` | 重连或 DDL 前要求 `JobRuntime` flush 缓冲的回调 |

#### PostgreSQL

| 文件 | 职责 |
| --- | --- |
| `PostgresSource` | publication/slot 管理、快照、WAL 读取、LSN 反馈、无主键表 `REPLICA IDENTITY FULL` |
| `PgOutputDecoder` | 解析 `pgoutput` 的 Begin/Commit/Relation/Insert/Update/Delete/Truncate |

- 使用 `pgoutput`、协议版本 1；
- 启动时自动创建/更新 publication、创建 slot；
- 无主键表自动设置 `REPLICA IDENTITY FULL`；
- 运行期 Relation 变化：WARN 并放弃该表，直到重启；
- 检查点存在但 slot 丢失：**直接失败**，不重建、不静默处理；用户显式 `resync`；
- slot 位点领先检查点：直接失败，避免跳过 WAL。

#### MySQL

| 文件 | 职责 |
| --- | --- |
| `MySqlSource` | binlog 连接、ROW 事件解码、快照、位点推进、重连 |
| `MySqlDdlApplier` | 解析 binlog 中的 DDL 并映射到目标 DuckDB |
| `MySqlValueDecoder` | MySQL 二进制值转 Java/DuckDB 可绑定值 |

- 要求 `binlog_format=ROW`、`binlog_row_image=FULL`；
- server-id 由作业名自动派生；
- 无主键表跳过 UPDATE/DELETE 并告警；
- DDL 自动应用，且 DDL 与检查点在同一 DuckDB 事务中提交。

### 2.5 `state`

| 文件 | 职责 |
| --- | --- |
| `SyncStateStore` | `sysaux` 状态表的建表、迁移、作业/检查点/表状态/运行记录读写 |

状态表：

- `v$dbsync_job`：作业状态、配置哈希、目标信息、最近错误；
- `v$dbsync_checkpoint`：LSN 或 binlog file/pos、已应用行数；
- `v$dbsync_table`：每张表的快照完成状态、最近操作、最近事件时间；
- `v$dbsync_run`：每次运行的历史记录。

检查点写入必须传入目标事务连接，由 `DuckDbWriter` 在数据提交的同一事务中调用。

### 2.6 `target`

| 文件 | 职责 |
| --- | --- |
| `DuckDbHost` | 宿主 DuckDB 入口：复制连接、catalog 名 |
| `DuckDbTarget` | 单线程写执行器；所有目标操作串行化到 `dbsync-writer` |
| `DuckDbWriter` | 数据批、快照、DDL、表重建、检查点写入 |
| `DuckDbDdlGenerator` | 建 schema/表、truncate、列操作、结构比较 |
| `TypeMapper` | 源类型 → 受控 DuckDB 类型 |
| `TablePattern` | 表匹配（精确/glob/内联正则/完整正则）和目标名模板 |
| `TableRouter` | 根据 `tables.include/exclude/columns` 生成 `TableMapping` |
| `TableMapping` | 源表、目标表、作业名的组合 |
| `TargetTable` / `TargetColumn` | 目标表结构和列定义 |

`DuckDbTarget` 是并发边界：即使多个作业同时同步，所有 DuckDB 写操作都通过同一个单线程执行器。

### 2.7 `util`

| 文件 | 职责 |
| --- | --- |
| `SqlIdentifiers` | schema/table/column 的安全引用和 catalog 限定名 |

---

## 3. 启动与装配

```text
dbserver
  └─ new DbSyncerModule(app, logger, host, properties)
       ├─ 读取 plugin-dbsyncer.config
       ├─ SyncConfigLoader.load()
       ├─ host.duplicate() 建立状态连接
       ├─ SyncStateStore.initialize()
       ├─ recoverInterruptedJobs()
       ├─ new DuckDbTarget(host)
       ├─ new DuckDbWriter(...)
       ├─ new JobManager(...)
       └─ new SyncController(...)
```

`DbSyncerModule.start()`：

1. 注册 `/dbsyncer/*` 路由；
2. 若 `plugin-dbsyncer.autoStart=true`，调用 `JobManager.startAutoStart()`；
3. 否则所有作业保持 `STOPPED`。

`DbSyncerModule.stop()`：

1. `JobManager.stopAll(stopTimeoutMs)`；
2. 关闭 `DuckDbTarget`；
3. 关闭状态连接。

`plugin-dbsyncer.config` 缺失时模块完全不启用；配置存在但非法时宿主启动失败。

---

## 4. 作业生命周期

```text
STOPPED
  └─ POST /jobs/{name}/start (async)
       └─ STARTING
            ├─ 需要快照 → SNAPSHOT → STREAMING
            ├─ snapshot-only → SNAPSHOT → COMPLETED
            └─ 失败 → FAILED
  STREAMING
       ├─ DDL/不可恢复错误 → PAUSED
       └─ stop → STOPPING → STOPPED
```

`start` 总是异步：`JobRuntime.start(resync)` 只创建 runner 线程并返回 `STARTING`。

### 4.1 启动判定

`JobRuntime.runJob()` 先读取检查点和表状态：

```text
requestedResync = start(resync=true) || 无检查点
resync = requestedResync || 存在未完成快照的表
```

`requestedResync` 为真时，会在解析源表之前清空检查点和表状态。这样即使后续解析/建表失败，下次 start 仍会自动 resync。

### 4.2 表映射

1. `SourceConnections.open()` 打开源连接；
2. `TableRouter.resolve()` 读取源表/列/主键；
3. 根据 `tables.include` 的 match、exclude、列规则生成 `TableMapping`；
4. 目标表名根据 `target` 模板展开。

### 4.3 目标结构

- 非 resync：逐表检查目标结构；
  - 表缺失：加入强制快照集合；
  - 结构不一致：WARN，本次运行放弃该表；
  - 全部放弃：作业 PAUSED；
  - `DuckDbWriter.prepare()` 补建缺失的 schema/表。
- resync：跳过结构比较，`DuckDbWriter.rebuild()` 在一个事务内 DROP/CREATE 所有目标表。

### 4.4 快照

非 resync 快照按表进行，每张表使用源端一致性读事务。

resync 使用全表一致性快照：

- PG：同一个 `REPEATABLE READ` 事务读取所有表，并在事务内取 `pg_current_wal_lsn()` 作为 CDC 起点；
- MySQL：同一个 `REPEATABLE READ + CONSISTENT SNAPSHOT` 事务读取所有表，并取 binlog position 作为 CDC 起点。

快照完成后才写入 resync 的检查点；快照失败则检查点保持为空，下次 start 重新 resync。普通启动的检查点可能在快照前写入起点，但未完成的表状态会让下次启动继续快照/触发 resync。

### 4.5 CDC 与攒批

源线程不直接写目标，而是把 `ChangeBatch` 放入 `BatchBuffer`：

```text
source callback
  └─ BatchBuffer.add(batch)
       ├─ 累计事件数
       ├─ 累计估算字节数
       └─ 记录最后位点
```

`JobRuntime` 的 flush 线程按 `defaults.batch.flushIntervalMs`（默认 10 秒）触发：

```text
BatchBuffer.take()
  └─ DuckDbWriter.apply()
       ├─ 一个 DuckDB 事务
       ├─ 按 maxRows 拆 SQL 块
       ├─ INSERT / INSERT OR REPLACE / DELETE
       ├─ 更新 v$dbsync_table
       ├─ 写 v$dbsync_checkpoint（最后位点）
       └─ commit
```

达到 `maxBufferedEvents` 或 `maxBufferedBytes` 也会立即 flush。

flush 失败：

- 当前批回滚；
- 事件重新入队；
- 连续失败 3 次：停止源、暂停作业并记录 `lastError`。

### 4.6 PG ACK

PG 的 `appliedLsn` 不在源读取线程推进，而是在目标批提交并写检查点后由 `JobRuntime.flushBuffer()` 调用 `source.acknowledge(lsn)`。

这样 PG 反馈的 LSN 永远不会领先于目标已提交数据。

### 4.7 MySQL DDL

DDL 在 binlog 中到达时：

1. `beforeDdl.flush()` 提交 DDL 前的行事件；
2. `DuckDbWriter.applyDdlTransaction()` 开启一个 DuckDB 事务；
3. `MySqlDdlApplier.apply()` 修改目标结构；
4. 同一事务写 DDL 位点；
5. commit。

DDL 失败整体回滚并暂停作业，`lastFailedDdl` 保留 SQL。

### 4.8 停止

`POST /jobs/{name}/stop`：

1. 状态置 `STOPPING`；
2. 停止源读取；
3. 中断 runner；
4. runner finally 中停止 flush 线程；
5. flush 剩余缓冲；
6. 关闭源连接，状态置 `STOPPED`。

---

## 5. 数据写入语义

| 源操作 | 目标操作 |
| --- | --- |
| INSERT | `INSERT INTO`，append |
| UPDATE | `INSERT OR REPLACE INTO`，按目标主键整行替换 |
| DELETE | 按目标主键 `DELETE FROM` |
| TRUNCATE | 目标表 `TRUNCATE` |
| 无主键 UPDATE/DELETE | 跳过并 WARN |
| 主键变更 UPDATE | 删除旧主键行 + 替换新主键行 |

所有 DML 都在一个目标事务内完成，检查点与数据同事务提交。

---

## 6. 线程模型

```text
Javalin 请求线程
  └─ JobManager / JobRuntime 状态操作

每个作业一个 runner 线程
  └─ 快照、源 CDC 读取

每个作业一个 flush 线程
  └─ 定时把 BatchBuffer 交给 DuckDbWriter

DuckDbTarget 单写线程
  └─ 所有 DuckDB 读写、DDL、检查点

PG/MySQL 源线程
  └─ 读 WAL/binlog，回调 BatchConsumer

PG 重连/MySQL 重连
  └─ 先调用 FlushHandler.flush()，再重连
```

关键并发约束：

- DuckDB 只有一个写线程；
- `JobRuntime.mappings` 使用 `CopyOnWriteArrayList`；
- `byKey` 使用 `ConcurrentHashMap`；
- DDL 和 flush 都通过 DuckDB 单写线程串行化；
- 源连接重连前必须 flush，避免缓冲事件与重放重复。

---

## 7. 错误处理

| 场景 | 行为 |
| --- | --- |
| 源库暂时断线 | 按 `defaults.reconnect` 重连，状态保持 `STREAMING` |
| 重连前缓冲 | 先 flush，再重连 |
| DML 批次失败 | 回滚该批、记录 ERROR、推进到最后位点后继续 |
| 连续 flush 失败 3 次 | 停止源、转 `PAUSED` |
| MySQL DDL 失败 | 回滚 DDL+检查点，转 `PAUSED`，记录 `lastFailedDdl` |
| PG 运行期结构变化 | WARN，本次运行放弃该表 |
| PG slot 丢失且已有检查点 | 直接 FAILED，不重建 slot；用户显式 resync |
| PG slot 位点领先检查点 | 直接 FAILED，避免跳 WAL |
| 所有表因结构不匹配被放弃 | `PAUSED` |

---

## 8. 状态表与检查点

`SyncStateStore` 是唯一的状态表访问入口。

检查点写入有两个入口：

- `DuckDbWriter.apply()`：DML 批 + 表状态 + 检查点同事务；
- `DuckDbWriter.applyDdlTransaction()`：DDL + 检查点同事务。

不要在 `JobRuntime` 中用状态连接直接写检查点，否则会失去与目标数据的原子性。

`initialize()` 会执行旧状态库迁移，例如删除已废弃的 `gtid_set` 列。

---

## 9. 扩展点

### 新增数据源

1. 在 `source` 下实现源读取和快照；
2. 产出 `ChangeEvent` / `ChangeBatch`；
3. 通过 `BatchConsumer` 交给 `JobRuntime`；
4. 用 `TxPosition` 表达位点；
5. 在 `SyncConfig.SourceType`、`TableRouter`、`JobRuntime` 中接入。

### 新增目标

当前目标固定为宿主 DuckDB。若要扩展：

- 保留 `DuckDbWriter` 的事务/检查点语义；
- 新增目标实现时必须保证“数据 + 检查点”原子提交；
- 不要在目标实现内部自行提交中间块。

### 新增 DDL 语法

修改 `MySqlDdlApplier`：

- 能安全映射的列/表操作：调用 `DuckDbWriter` 的 DDL 方法；
- 索引、约束、视图、库、触发器等非目标对象：显式记录并忽略；
- 无法安全翻译：抛出 `UnsupportedOperationException`，作业暂停，不静默跳过。

---

## 10. 本地验证

```bash
mvn -o -pl dbsyncer test
mvn -o -pl dbserver -am -DskipTests package
```

测试不依赖外部 PG/MySQL；`DuckDbWriterTest`、`DuckDbDdlGeneratorTest`、`TablePatternTest`、`TypeMapperTest` 使用内存 DuckDB。

外部 live 测试需要：

- PostgreSQL：`wal_level=logical`，账号可建 publication/slot；
- MySQL：`binlog_format=ROW`、`binlog_row_image=FULL`，账号有 REPLICATION 权限。

---

## 11. 维护约定

1. 对外配置只写在 `dbsyncer/README.md` 和示例 YAML；不要在两个文档重复维护配置表。
2. 删除配置项时同时删除 `ConfigBinder` 的 `checkKeys`、模型字段、README 和示例。
3. 检查点必须与目标数据同事务，不能在 `JobRuntime` 层单独写。
4. 源重连、MySQL DDL 前必须 flush 缓冲。
5. 任何“静默跳过 WAL/事件”的优化都必须先证明不会漏数据；PG slot 丢失就是反例。
