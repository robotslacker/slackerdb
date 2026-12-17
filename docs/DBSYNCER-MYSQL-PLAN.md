# dbsyncer MySQL CDC 改进计划

分支：`improve-dbsyncer-mysql`（2026-12-16 开始）

## 1. 目标

1. MySQL → slackerdb 的 CDC 同步完整可用：单机模式、集群模式（moraine 主节点）都要支持。
2. dbdesk 能监控 dbsyncer，并能启动、停止、resync 作业。
3. Flink：MySQL → slackerdb 的 Flink 全流程，等 dbflink-sinker 合入后再做，本轮只在文档里预留位置。
4. 补齐文档：模块 README/devGuide、用户手册章节、测试记录。

## 2. 范围与决定

| 项 | 决定 |
|---|---|
| MySQL 版本 | 只支持 8.4 系列，不做更大的版本矩阵 |
| 测试环境 | 本地 Homebrew `mysql@8.4` 专用实例（见第 6 节）；最终一轮在测试机上跑 |
| 集群 | 只支持 moraine 集群，dbsyncer 只在主节点运行，换主后新主节点从检查点续传；直连模式（DIRECT，没有主节点）不支持 |
| 检查点 | 本轮加入 GTID 检查点 |

## 3. 现状问题

已确认（读代码）：

1. **重连计数不清零**：`MySqlSource.startWal` 的 `failures` 只增不减；作业累计断线 `reconnect.maxAttempts` 次就会 FAILED，即使中间一直重连成功。（已修复，见 8.3）
2. **事件时间取的是本机时间**：`ChangeEvent` 用 `System.currentTimeMillis()`，不是 binlog 事件头时间；没有"落后源库多少秒"这个指标，lag 只有同一 binlog 文件内的字节差，换文件后为 null。（已补 `lag.seconds`，见 8.5）
3. **大事务没有内存上限**：单个源事务的行事件全部攒在 `events` 里，`batch.maxBufferedEvents` 管不到。
4. **停机期间的 DDL 会让表被静默放弃**：启动时结构不一致只打 WARN、放弃该表，不提示 resync；行事件按位置解码，没有表结构历史。
5. **binlog 被清理没有明确报错**：检查点对应的 binlog 被 purge 后按普通断线重试，最终 FAILED，看不出需要 resync。
6. **测试**：MySQL 端到端只有 1 个用例；作业 JDBC URL 写死内网地址（要另配 `dbsyncer.it.mysql.jdbcUrl`）。

待在 8.4 上验证：

7. **时区与精度**：DATETIME/TIMESTAMP 增量路径经 `java.util.Date` → `Timestamp`，没有任何时区处理，可能与快照值差一个时区偏移，并丢微秒。TIME、零日期、JSON、BIT、unsigned、字符集也要逐类型比对"快照值 == 增量值"。
8. **`caching_sha2_password`**：8.4 默认认证；JDBC 先认证时服务端缓存是热的，binlog 客户端能连上。源库重启后由 binlog 客户端先重连（缓存是冷的、未开 SSL）是否失败需实测；binlog 连接目前不读 JDBC URL 的 SSL 参数。
9. **`FLUSH TABLES WITH READ LOCK`**：有长查询时会挡住整个源库的写，没有设 `lock_wait_timeout`。

集群（已确认）：

10. 集群模式下每个节点（主节点和成员）都会构建 `DBInstanceX` 并启动 dbsyncer，不判断角色，结果是多节点同时消费同一份 binlog（scheduler 也一样）。
11. 目标端依赖 DuckLake 没有的能力：建表带 `PRIMARY KEY`、UPDATE 用 `INSERT OR REPLACE`、主键校验查 `duckdb_constraints()`、状态表带主键。
12. DuckLake 冲突是表级的；小数据内联（inlined data）有丢行风险（dbflink-sinker 已踩过；内联保留，见 4.2）；`40001`/`40003`/`08006`/`25006` 都没有处理。

dbdesk（已确认）：完全没有接入；`Capabilities` 不解析 dbserver 已返回的 `features.dbsyncer`。

## 4. 方案

### 4.1 单机（第一阶段）

- 修 1–5；在 8.4 上验证 7–9，确认是问题就修。
- GTID 检查点：源库开了 GTID 时以 `Executed_Gtid_Set` 为检查点（保留 file/pos 作展示和回退）；续传按 GTID 集合连接，源库主从切换后能接上。
- 端到端用例：
  - 全类型矩阵（快照值必须等于增量值）
  - 各种 DDL（含 `FIRST`/`AFTER`）、停机期间的 DDL
  - binlog 被清理
  - 源库重启后重连（冷认证缓存）
  - 大事务、无主键表
  - stop/start/resync、GTID 续传
- 测试 URL 只配一处。

### 4.2 集群（第二阶段）

- dbsyncer 只在主节点启动；成员节点不启动。主节点降级时停止作业，新主节点从湖里的检查点续传。
- 目标写入去掉对主键约束的依赖：主键记在 dbsyncer 自己的元数据里；UPDATE/DELETE 改为 DELETE + INSERT（参照 dbflink-sinker）；状态表不建 PRIMARY KEY。
  实际做法见第 8.8 节：DuckLake 上一批按主键归并成净变化，每张表一条 DELETE 加最终行的 INSERT（规避 moraine 的两个缺陷）。
- **保留数据内联**（用户决定，2026-12-16）：MySQL 同步的典型负载是小 OLTP 事务，内联正是为这种小批量写入准备的，
  不关闭。改为验证与防护：
  - dbsyncer 的重试与 dbflink-sinker 不同：失败的批次从**内存**里的事件重写，不从暂存表读回，
    dbflink-sinker 那种"重放时读不到内联尾行"的丢行路径不存在；但 moraine/DuckLake 内联数据的根因
    （`Cannot open file "ducklake_inlined_data_*"`）尚未修复，需要专门的用例确认 dbsyncer 不受影响；
  - 根因已查明（2026-12-16，[DUCKLAKE-INLINE-CACHE-BUG.md](DUCKLAKE-INLINE-CACHE-BUG.md)）：DuckLake 按结构版本缓存目录时
    用错了快照，moraine 并发提交又让内联表登记版本错位；与刷写无关。经 REST 读会静默少行，所以集群模式提交后必须核对；
  - 第二阶段用例：内联阈值以下的小事务持续写入 + 主节点切换/提交失败注入，逐表比对源库与目标的行数和内容校验和；
    `sysaux` 状态表（检查点、表结构）同样在内联下验证；
  - 发现提交后数据与检查点不一致时作业必须失败（不能静默推进检查点）。
- 处理 `40001`/`40003`/`08006`/`25006`：可重试的就重试同一批；结果未知的（`40003`）按检查点判定。
- dbsyncer 必须是其目标表的唯一写入者（文档写明）。
- 单机模式保持现有行为与性能（INSERT append、本地 DuckDB 仍可用主键）。

### 4.3 dbdesk（第三阶段）

- `access/dbsyncer/DbSyncerClient` + `ui/DbSyncerView`，模式参照 `SchedulerClient`/`SchedulerView` 和 `ClusterView`（轮询、异步操作）。
- 作业列表（状态、位点/GTID、落后秒数和字节数、计数、最近错误、失败的 DDL）、详情与运行历史。
- 启动、停止、resync（二次确认）、自动刷新、校验配置、热加载。
- 按 `features.dbsyncer` 显示菜单；中英文；Playwright 测试。
- 集群下显示同步当前在哪个节点上运行。

### 4.4 文档（贯穿，最后收尾）

- 更新 `dbsyncer/README.md`、`dbsyncer/devGuide.md`。
- 用户手册新增 dbsyncer 章节（`docs/zh_cn`、`docs/en`）：MySQL 8.4 准备清单、集群说明、dbdesk 操作。
- 测试结果记在本文件或 `docs/` 下的测试记录里。

## 5. 顺序

单机修复与测试 → 集群适配 → dbdesk → 文档收尾。

## 6. 本地 MySQL 8.4 测试实例

```bash
brew install mysql@8.4          # 8.4.13
D=$HOME/work/mysql84-test       # 专用 datadir，不用 brew services
B=/opt/homebrew/opt/mysql@8.4/bin
$B/mysqld --defaults-file=$D/my.cnf --initialize-insecure
$B/mysqld_safe --defaults-file=$D/my.cnf &
$B/mysqladmin -uroot -p123456 -h127.0.0.1 -P3406 shutdown   # 停止
```

`my.cnf` 要点：`port=3406`、`bind-address=127.0.0.1`、`server_id=1`、`log_bin`、`binlog_format=ROW`、
`binlog_row_image=FULL`、`gtid_mode=ON`、`enforce_gtid_consistency=ON`。
账号：`root/123456`、`sync_user/sync_pw`（仅 REPLICATION + SELECT/RELOAD/SHOW VIEW），均为 `caching_sha2_password`；库 `jtls_sdc`。

运行端到端测试：

```bash
mvn -o -pl dbsyncer test -Ddbsyncer.it.excludedGroups=none -Dtest=MySqlSyncIntegrationTest \
  -Ddbsyncer.it.mysql.url='jdbc:mysql://127.0.0.1:3406/' \
  -Ddbsyncer.it.mysql.jdbcUrl='jdbc:mysql://127.0.0.1:3406/jtls_sdc?useCursorFetch=true&useServerPrepStmts=true&characterEncoding=UTF-8&serverTimezone=UTC&tinyInt1isBit=false&allowPublicKeyRetrieval=true&useSSL=false'
```

## 7. 进展

| 日期 | 事项 |
|---|---|
| 2026-12-16 | 建分支；现状梳理；本地 8.4.13 实例就绪；现有 MySQL 端到端用例在 8.4 + GTID 上通过（基线） |
| 2026-12-16 | 全类型对比测试 `MySqlTypeMatrixIntegrationTest`（38 列 × 快照/增量 INSERT/增量 UPDATE）：结果见第 8 节 |
| 2026-12-16 | 修复 T1–T10，矩阵 44 列三种时区全部通过（第 8.1 节） |
| 2026-12-16 | DDL 路径类型矩阵，修复 D1–D4（第 8.2 节）；修复连接循环丢失错误与问题 1（第 8.3 节） |
| 2026-12-16 | GTID 检查点（第 8.4 节）；本地搭 GTID 从库（3407）做切换/清理用例 |
| 2026-12-16 | 修复 G1，补 `lag.seconds`（第 8.5 节） |
| 2026-12-16 | 源库重启、停机期间 DDL（第 8.6 节） |
| 2026-12-16 | 大事务、FTWRL、无主键表、DECIMAL(65,30)（第 8.7 节） |
| 2026-12-16 | 第二阶段集群模式：DuckLake 目标写法、换主续传、降级、SQLSTATE 分类；真实两节点集群换主通过；发现并规避 moraine 两个缺陷（第 8.8 节） |
| 2026-12-17 | moraine 两个缺陷向上游提 issue #670/#671 与修复 PR #672/#673；第三阶段 dbdesk 数据同步页，单机与两节点集群（含换主）浏览器验收通过（第 8.9 节） |
| 2026-12-17 | 第四阶段文档：`dbsyncer/README.md`（只支持 8.4、8.4 准备清单、集群模式、dbdesk、`/status` 未启用应答）、`dbsyncer/devGuide.md`（集群续传与降级、DuckLake 净变化写法、SQLSTATE、测试清单、维护约定 16–18）；用户手册新增第 21 章"数据同步（dbsyncer）"（中英文），插件、dbdesk、集群三章加指引；PDF 构建通过 |

## 8. 全类型对比结果（修复前，2026-12-16）

每列一张表、一个作业；作业 URL 只带 README 推荐参数；插入会话时区 `+08:00`；MySQL 服务器时区为本机（America/Vancouver）。
JVM 时区分别为 America/Vancouver、Asia/Shanghai、UTC。

通过（三条路径都等于预期）：有符号整数、`TINYINT UNSIGNED`、`MEDIUMINT UNSIGNED`、DECIMAL（含无精度、38 位）、
FLOAT、DOUBLE、`BIT(1)`、CHAR/VARCHAR（含 emoji、latin1、gbk）、TEXT/LONGTEXT、ENUM、SET、BINARY/VARBINARY/BLOB。

| # | 列类型 | 现象 | 根因 |
|---|---|---|---|
| T1 | `DATETIME` / `DATETIME(6)` | 增量值按 JVM 时区偏移（Shanghai JVM 下 +8h，`9999-12-31 23:59:59` 变成 `10000-01-01`），且只保留毫秒；快照正确 | binlog 值经 `java.util.Date` 转换 |
| T2 | `DATE` | JVM 时区为负偏移时增量值少一天；快照正确 | 同 T1 |
| T3 | `TIMESTAMP` | 快照取 MySQL 服务器时区的墙钟，增量取 JVM 时区的墙钟；两者时区不同时不一致，且都不是 UTC | 快照与增量各自隐式换算时区 |
| T4 | `TIME` | 负值或超过 24h 时**快照直接失败，整个作业 FAILED**；值还被时区换算过 | JDBC `getObject` 返回 `java.sql.Time` |
| T5 | `YEAR` | **快照失败，作业 FAILED** | 驱动默认 `yearIsDateType=true`，返回日期 |
| T6 | `SMALLINT/INT/BIGINT UNSIGNED` | **快照失败，作业 FAILED**（目标类型选小了，超出范围） | JDBC `TYPE_NAME` 带 ` UNSIGNED` 后缀，`TypeMapper` 匹配不上 |
| T7 | `TINYINT(1)` | 目标是 BOOLEAN（README 写 TINYINT），值 5 变成 true（丢数据） | 驱动默认 `tinyInt1isBit=true` 把它报成 BIT |
| T8 | `BIT(n>1)` | 快照写入原始字节，增量写入十进制数，两者都不是 README 说的位串文本 | 两条路径各自处理 |
| T9 | `JSON` | 快照是 MySQL 规范文本（带空格），增量是紧凑文本 | 两条路径各自处理 |
| T10 | `GEOMETRY` | 增量写入失败，作业 PAUSED | 解码器把几何字节当字符串 |

未覆盖：`DECIMAL(65,30)` 截断，后续单独加用例。

### 8.1 修复后（2026-12-16）

决定：MySQL `TIMESTAMP` → DuckDB `TIMESTAMP WITH TIME ZONE`（已有作业的目标表会被判定结构不一致，需要 resync 一次）。

矩阵扩到 44 列（新增零日期 DATE/DATETIME/TIMESTAMP、带转义的 JSON、cp1252 的 `€`），
America/Vancouver、Asia/Shanghai、UTC 三种 JVM 时区下**全部通过**。

| # | 修复 |
|---|---|
| T1/T2 | binlog 的 DATE、DATETIME2 按 MySQL 存储格式自行解码为 `LocalDate`/`LocalDateTime`（`MySqlRowsDeserializers`）；库自带的实现经 `java.util.Calendar`，会按 JVM 时区偏移，1582 年以前还按儒略历计算（公元 1000 年差 5 天） |
| T3 | 目标类型改为 `TIMESTAMP WITH TIME ZONE`；快照会话 `time_zone=+00:00` 取文本，binlog 取 epoch 微秒；写入改为直接绑定 `OffsetDateTime`（原先转 `Timestamp` 再绑定，JVM 时区与 DuckDB 会话时区不一致时会错，PG 的 `timestamptz` 同样受影响） |
| T4 | 快照用 `CAST(... AS CHAR)` 取 TIME 文本；binlog 的 TIME2 自行解码（库会丢符号位） |
| T5/T7 | 快照用 `(c + 0)` 取 YEAR、TINYINT 的整数值 |
| T6/T7 | `TypeMapper` 对 MySQL 以列定义的第一个词为基础类型 |
| T8 | BIT(n) 两条路径都输出补足 n 位的 0/1 文本 |
| T9 | JSON 两条路径都输出紧凑文本 |
| T10 | 几何类型按二进制处理 |
| 其它 | 零日期/非法日期两条路径都为 NULL；字符集名按 MySQL → Java 映射（`latin1` = cp1252） |

单测从 60 增加到 71（`MySqlValueDecoderTest`：TIME2/DATETIME2/DATE 字节编解码按 MySQL 源码对照、
快照表达式、BIT/JSON、字符集、反序列化器装配；`TypeMapperTest`；`DuckDbWriterTest` 的 JVM 时区无关性）。

### 8.2 DDL 路径（2026-12-16）

`MySqlDdlTypeMatrixIntegrationTest`：同一组列分别由快照（参照）、binlog `CREATE TABLE`、
`ALTER TABLE ... ADD COLUMN` 建出目标列，比较目标类型和增量 INSERT/UPDATE 的值。

修复前：CREATE TABLE 路径全部一致（它会回源读元数据）；ADD COLUMN 路径两类问题：

| # | 现象 | 修复 |
|---|---|---|
| D1 | 无精度 `DECIMAL` → `DECIMAL(38,9)`（快照路径是 `DECIMAL(10,0)`），值多出 9 位小数 | DDL 解析按 MySQL 默认 `(10,0)` |
| D2 | `CHARACTER SET latin1/gbk` 的列按 UTF-8 解码成乱码 | 列定义里的 `CHARACTER SET`/`CHARSET`/`COLLATE` 记为列字符集；没写时继承表默认字符集（启动时从 `information_schema` 读取） |
| D3 | `ALTER TABLE ... CONVERT TO CHARACTER SET x` 被当成表选项忽略，之后的行按旧字符集解码 | 改写所有字符列的字符集 |
| D4 | `ALTER TABLE t CHARSET=x`（不带 `DEFAULT`）被当成无法翻译的子句 | 识别 `[DEFAULT] CHARACTER SET/CHARSET/COLLATE`，更新表默认字符集 |

修复后三种 JVM 时区全部通过；另加一条端到端用例覆盖 D3/D4（真实 binlog）。

### 8.3 连接循环丢失错误（2026-12-16，D3/D4 的用例在旧代码上暴露）

事件回调里出错（DDL 无法应用、需要暂停）时会记下错误并断开连接；但 `BinaryLogClient.connect()`
在断开后正常返回、不抛异常，错误只在 `catch` 分支里检查，于是被丢掉：循环当成断线重连、
重放同一条 DDL，直到重连次数用尽，作业以"replication failed after N attempts"FAILED，真实原因丢失。
应当 PAUSED 的情形（DDL 无法应用、压缩事务）都受影响。

修复：`connect()` 返回后同样检查记下的错误。同时修复问题 1（重连计数不清零）：
本次连接推进了位点、或稳定连接超过 60 秒才清零（只连上不推进不清零，避免卡在坏事件上无限重连）。
回归用例 `MySqlSyncIntegrationTest#untranslatableDdlPausesTheJobWithItsReason`（旧代码上 FAILED，修复后 PAUSED 并保留 `lastError`/`lastFailedDdl`）。

### 8.4 GTID 检查点（2026-12-16）

- 检查点新增 `gtid_set`（已应用的 GTID 集合）与 `server_uuid`；旧表启动时 `ADD COLUMN IF NOT EXISTS`，
  旧检查点继续按 file/position 续传。
- 源库开了 GTID 时按集合续传（`COM_BINLOG_DUMP_GTID`），主从切换后改 `url` 重启即可接上。
- 启动前校验检查点能否续传，不能时 FAILED 并明确要求 resync（原来是连上后 1236 重连到次数用尽，
  或者——换了源库时——按 file/position 静默接到不相干的位置）：
  - GTID：`gtid_purged` 不在已应用集合内（已清理）；已应用集合不在 `gtid_executed` 内（新源库落后/分叉）；
  - file/position：`server_uuid` 变了；检查点所在 binlog 文件已清理。
- 用例 `MySqlGtidIntegrationTest`（需要 `-Ddbsyncer.it.mysql.replicaHost`）：
  切到从库续传（含停机期间的 INSERT/UPDATE/DELETE，之后的写入经从库继续同步，行数与去重一致）；
  从库清理 binlog 后启动报错、resync 后恢复；无 GTID 的检查点同库续传、换库报错。

本地从库：`~/work/mysql84-test-replica`，端口 3407，`server_id=2`，`CHANGE REPLICATION SOURCE TO ... SOURCE_AUTO_POSITION=1`，
复制账号 `repl@127.0.0.1`。

新发现：
- **G1 空闲时检查点不前进**：检查点只在有本作业的行事件时写入。源库很忙、但同步的表很久没变化时，
  检查点停在最后一次相关事务；重启时要重放大量无关 binlog，且超过 binlog 保留期后会被判定为
  "已清理"而要求 resync（file/position 与 GTID 都如此，原来就存在）。已修复，见 8.5。

### 8.5 G1 与落后秒数（2026-12-16）

- G1：无关事务交出只带位点的空批（每秒最多一次，收到心跳时补交最后一次），定时 flush 写只含位点的检查点。
  PG 的空事务走同一条路并 ACK 复制槽（顺带让 PG 源库能回收 WAL；**PG 端到端未在本机验证**）。
  用例 `MySqlSyncIntegrationTest#unrelatedTransactionsAdvanceTheCheckpoint`：只写无关表，
  持久化的 `gtid_set` 追上源库 `gtid_executed`（旧代码上 30 秒内不前进）。
- 问题 2（没有落后秒数）：`lag.seconds` = 最早一个尚未写入目标的事务在源库提交至今的秒数；
  都已写入且收到 binlog 心跳（5 秒）时为 0。提交时间用 GTID 事件的 original commit timestamp
  （没有 GTID 时用事件头时间）。PG 暂不提供。计算逻辑有单元测试，端到端只验证空闲时为 0。

### 8.6 源库重启与停机期间的 DDL（2026-12-16）

`MySqlDowntimeIntegrationTest`：

- **源库重启**（`RESTART`，`-Ddbsyncer.it.mysql.allowRestart=true`）：用专门的 caching_sha2_password 账号
  （认证缓存为空）测试，binlog 连接重连一次即恢复，**无需修改**。
- **停机期间改列**（DDL 前后都有写入）：修复前启动校验按源库当前结构比较目标表，判"不一致"放弃该表
  （单表作业 PAUSED，多表作业静默少一张表）。
- **停机期间改名/删表/建表**：修复前目标表缺失触发整作业 resync。
- 修复：检查点同一事务保存源表结构（`v$dbsync_schema`），续传按它解码、校验，DDL 随 binlog 重放；
  停机期间新出现的表（配置未变、目标不存在）交给重放的 DDL。
- 顺带修复：binlog `CREATE TABLE` 原来回源库读当前结构，`CREATE` 后紧跟 `ALTER`（迁移脚本常见）且同步有延迟时，
  建表后、ALTER 前的行解错，重放 ALTER 报"列已存在"暂停。现在从语句解析；DDL 类型矩阵的 CREATE 路径
  （44 列）因此改走解析，全部与快照路径一致。
- 顺带修复：`stop(wait)` 在作业线程写完最后一次 flush/运行记录前返回，模块关闭时
  "cannot mark stopped: Connection was closed"，作业最终状态丢失、下次启动被当成中断。

两条停机 DDL 用例在旧代码上分别 PAUSED / 发生 resync（标记行被清掉）。

### 8.7 大事务、FTWRL、无主键表、DECIMAL(65,30)（2026-12-16）

| 项 | 修复前 | 修复后 | 用例 |
|---|---|---|---|
| 大事务 | 一个事务的行事件全部在内存；20 万行 INSERT + 20 万行 UPDATE 在 `-Xmx256m` 下 OOM | 超过 `batch.maxBufferedBytes` 溢出到临时文件，按块写入，仍是一个目标事务 | `MySqlRowsIntegrationTest#largeTransactions...`（256MB 堆通过，旧代码 OOM） |
| FTWRL | 不限时；实测：长查询在跑时发出 FTWRL，即使 3 秒后超时放弃，表上新写入仍等了 14 秒（等长查询结束） | 加锁前检查长语句（`longQueryGuardSeconds`，需 PROCESS），有就推迟；`lockWaitTimeoutSeconds` 限时；`lockAttempts` 次后 FAILED 并列出语句 | `MySqlSnapshotLockIntegrationTest`（推迟期间源库 INSERT < 1 秒） |
| 无主键表 | UPDATE/DELETE 跳过，只告警一次，目标静默不一致 | 按前镜像定位一行（`rowid`），重复行只动一行 | `MySqlRowsIntegrationTest#tablesWithoutPrimaryKey...`、`DuckDbWriterTest` |
| DECIMAL(65,30) | 映射为 `DECIMAL(38,30)`，放不下的值在快照/增量三条路径上**全部静默变 NULL**（DuckDB JDBC 绑定超过 38 位的数时如此） | 精度 > 38 映射为 `VARCHAR` 精确文本；写入端按文本绑定宽数字，放不下时报错而非 NULL | 类型矩阵新增 `DECIMAL(65,30)`、`DECIMAL(40,0)`（快照/CDC/DDL 路径） |

未覆盖：PG 无主键表仍跳过 UPDATE/DELETE；PG `numeric` 超过 38 位时现在会写入报错暂停（原来静默 NULL），本机无 PG 未验证。

### 8.8 集群模式（第二阶段，2026-12-16）

**改动**

| 项 | 做法 |
|---|---|
| 只在主节点运行 | 成员节点不创建 dbsyncer 模块（`disabledReason` 的 `clusterMember`）：成员上没有 `/dbsyncer/*` 接口（404），`/status` 里 dbsyncer 为 `DISABLED`，原因 `cluster member; dbsyncer runs on the primary node`，启动日志同样记录 |
| 换主续传 | 主节点上的模块启动时，把湖里处于 STARTING/SNAPSHOT/STREAMING 的作业（上一个写者没停完的）接着跑，从检查点续传；`autoStart=false` 也续传。单机重启仍按原样置为 FAILED（`server restart`） |
| 降级 | `DBInstance.stopForDemotion` → `DbSyncerModule.stopForDemotion`：作业最多等 2 秒、目标连接最多 1 秒，不 flush、不写任何状态（写入已被 fence，且作业要保持运行态让新主节点续传），内存里未提交的批次丢弃 |
| 状态表 | DuckLake 上不建 PRIMARY KEY，upsert 改为 UPDATE、0 行时 INSERT；检查点更新到多于 1 行时报错（违反唯一写入者） |
| 目标表 | DuckLake 上不建主键约束、不做主键约束核对；主键只在 dbsyncer 的映射里 |
| 写入 | DuckLake 上有主键的表：一批里的事件按主键归并成净变化（每个主键：批前应否存在、批后的最终行），flush 时一条 DELETE 删掉涉及的所有主键，再 INSERT 最终行。单机 DuckDB 不变（append + `INSERT OR REPLACE`） |
| 核对 | 作业带快照（`snapshot`/`snapshot+cdc`）且目标是 DuckLake 时，DELETE 删到的行数必须等于"批前应存在"的主键数：少了（UPDATE/DELETE 找不到行）或多了（INSERT 的主键已存在）都让整批回滚、作业暂停、检查点不前进，错误里列出已提交数据里缺的主键。只做 CDC 的作业保持原来的告警 |
| SQLSTATE | `25006`（本节点不再是写者）：停作业、不写状态，等新主节点续传；`40003`（提交结果未知）：之后每次重试前先读检查点，已是这一批的位点就当作已提交，不重写（避免 append 重复）；缺行/多行：直接暂停；其他（`40001`、`08xxx`、`57P03`）重试同一批。内嵌 DuckDB 的异常没有 SQLSTATE，由 dbserver 的 `SqlStateMapper` 按消息映射（`DuckDbHost.sqlState`） |

**moraine 的两个缺陷（dbsyncer 已规避；上游 issue 与修复 PR 已提交）**

集群测试里作业在开始写入几秒内就暂停："UPDATE matched no row … absent from the committed table: [id=270]"。
源库里 270 只有两次普通 UPDATE；湖里 270 在前一批的提交里被删、重新插入后又消失。`table_changes` 与元数据显示，
从某次提交起表的 `next_row_id` 变成了 `10^18 + n`（事务内 rowid），之后的内联行与数据文件 rowid 互相重叠，按 rowid 的删除删错了行。
核对拦住了它：没有它就是静默丢行。

缩小后的纯 SQL 复现在 `tools/cluster-poc/dbsyncer-failover/`（README 有用法与源码位置）：

1. `moraine-inline-rowid.sql`：一个事务里插入几行（内联）、删掉其中一行、再插入一批（数据文件）。剩下的内联行以
   事务内 rowid 提交，`next_row_id` 被带偏。DuckLake 在删除事务自己的内联行时生成 rowid，提交时
   `FormatInlinedDataInsert` 把事务内 rowid 换成表的新 rowid；moraine 的 `metadata_manager_commit.cpp`
   把它们原样当作保留的 rowid 提交。
2. `moraine-two-deletes-empty-file.sql`：一个事务里两条 DELETE 合起来删空一个已提交的数据文件，提交失败
   `not found: data file N of table M`。

两者在 moraine 本地 catalog 上稳定复现；同一个扩展里的 DuckLake 用 DuckDB catalog、以及 DuckLake v2.0.1/main 都不复现；
与并发、REST、换主无关；`metadata_manager_commit.cpp` 与 moraine upstream/main 相同，不是 #668/#669 引入的。

上游（2026-12-17）：缺陷 1 是 morainedb/moraine#670，修复 PR #672（事务内 rowid 的内联行改由提交分配表的 rowid）；
缺陷 2 是 #671，修复 PR #673（提交时不再登记指向本次删除的数据文件的 delete file）。两个 PR 都基于 upstream/main，
互相独立。上游合入后，净变化写法仍保留（它本身也更省）。

dbsyncer 的规避：上面的净变化写法。同一批里不会删到本批插入的行（缺陷 1 的条件），每张表只有一条 DELETE（缺陷 2 的条件）；
一张表的净变化超过 3 万个主键时先写下去（这时插入的是数据文件，不是内联行）。仍可能触发的情形：
无主键表（按前镜像逐条定位，本批插入后又改/删同一行）、PG 缺列的 UPDATE、单表一批超过 32000/主键列数 个主键
（DELETE 要分多条）。前两种在 DuckLake 上触发缺陷 1 时由核对拦住（作业暂停），第三种是提交失败后重试、最终暂停，都不会静默推进检查点。

**测试**

| 用例 | 结果 |
|---|---|
| `DuckDbWriterLakeTest`（本地 DuckLake，内联上限 1000）：无主键约束、检查点原地更新、批内多次改同一主键/改主键/删除、缺行时整批回滚 | 通过 |
| `MySqlLakeIntegrationTest`（MySQL → 本地 DuckLake，进程内换主）：小事务混合写入期间旧主 `demote()`、新主续传，逐行一致无重复；目标缺行时作业暂停、检查点不动 | DuckLake catalog 通过；moraine 本地 catalog（`-Ddbsyncer.it.lake.moraineExt=…`）修复前稳定失败，归并后连续 3 次通过 |
| `tools/cluster-poc/dbsyncer-failover`（真实两节点 dbserver + moraine，本地租约）：奇数轮 kill -9、偶数轮 SIGSTOP 9 秒 | 4 轮、8 轮各一次，均通过：8 轮共 16875 条源库语句、815 行（4 轮：8745 条、656 行），逐行一致、无重复主键、检查点 1 行；每次换主后 5–9 秒续传；降级在恢复后约 4 ms 完成 |
| 单元测试 87 个、MySQL 集成测试（含 GTID 从库切换） | 通过 |

**未做 / 已知限制**

- 直连模式（DIRECT，元数据服务允许多个写者）没有主节点，dbsyncer 会在每个节点上运行，不支持（第 2 节）。
- 降级期间旧主节点的 binlog 连接在作业停下前可能还连着；与新主节点用同一个 `serverId`，MySQL 会断开旧的。
- 调度器（scheduler）在成员节点上也运行（第 3 节问题 10），不在本轮范围。

### 8.9 dbdesk 数据同步页（第三阶段，2026-12-17）

**dbserver 管理口**

- 新增 `GET /cluster`：单机返回 `{"mode":"single"}`；集群返回本节点 id、角色（`PRIMARY`/`MEMBER`/`UNKNOWN`）
  和当前主节点（节点 id、PG 地址、任期，选主期间没有 `primary`）。主节点信息取自租约
  （`ClusterNode.leader()`），每次请求现读，换主后立刻反映。
- `/capabilities` 在集群节点上多一个 `cluster` 块（模式、节点 id）。
- dbsyncer 未启用时 `GET /dbsyncer/status` 也有应答：`enabled:false` 加原因（未配置 / 集群成员，同步在主节点运行），
  其余 `/dbsyncer/*` 仍是 404。dbdesk 据此区分"没装"与"在别的节点上"。

**dbdesk**

- `access/dbsyncer/DbSyncerClient`：状态、集群角色、作业列表/详情、运行历史、启动/resync/停止、校验、热加载；
  非 2xx 抛带 `retMsg` 的本地化异常；校验配置的 400 当成结果（带 errors）而不是错误；旧服务端没有 `/cluster` 时按单机处理。
- `ui/DbSyncerView`（菜单"数据同步"，路由 `dbsyncer`）：
  - 顶部一行说明本节点在集群里的角色与同步在哪个节点运行：单机 / 集群主节点（任期）/ 集群成员（主节点 id 与 PG 地址）/ 选主中；
  - 作业表：状态、模式、源库、落后秒数与字节数、读取/写入事件、检查点（有 GTID 集合时显示 GTID）、最近错误或失败的 DDL；
    每行启动、停止、重新同步（二次确认，说明会删表重建并重新快照，MySQL 短暂持有 FTWRL）；
  - 点选作业显示详情：目标、时间、位点与 GTID 集合、变更计数、各表快照进度、最近 20 次运行；
  - 刷新、每 5 秒自动刷新（默认开）、校验配置、重新加载配置（确认框说明被删除的作业继续运行到手动停止）；
  - 每次刷新都重读 `/cluster` 与 `/dbsyncer/status`：成员节点上只显示主节点在哪里、隐藏作业表；
    成员接任主节点后页面自动切到主节点视图。
- 菜单在 `features.dbsyncer` 为真或节点属于集群时可用（成员以后可能成为主节点）。
- 中英文资源各加一节；运行历史里的 `RUNNING` 也有译文。

**测试**

| 用例 | 结果 |
|---|---|
| `ClusterStatusApiTest`（dbserver）：单机 `/cluster`、未启用时的 `/dbsyncer/status`、集群节点报告主节点与选主中 | 通过 |
| `DbSyncerClientTest`（dbdesk，假 HTTP 服务）：作业解析、成员/选主/旧服务端、请求体、409 带 retMsg、校验 400、热加载与运行历史 | 7 个通过 |
| dbdesk 全部单元测试（含 i18n 键一致、无硬编码中文、架构规则） | 216 个，0 失败（100 个浏览器用例无环境时跳过） |
| `DbSyncerViewTest`（Playwright，真实两节点 dbserver + moraine 集群，MySQL 8.4 源表 200 行）：主节点上停止→启动→详情（表、运行历史、检查点）→停止→resync 取消/确认→校验配置；成员节点上显示主节点、隐藏作业表 | 通过；kill -9 主节点、旧主作为成员拉起后角色互换再跑一次，仍通过 |
| `DbSyncerViewTest#memberPageFollowsAPrimaryChange`：页面开在成员上时 kill -9 主节点 | 通过：约 12 秒内页面切到主节点视图，作业续传到增量同步中 |
| 同一组用例对单机 dbserver（`/cluster` 为 single） | 通过（成员相关用例跳过） |
| 两次换主后源库与目标逐表比对（行数、`sum(n)`、`sum(id)`，含改主键） | 一致 |

运行方式见 `DbSyncerViewTest` 的类注释：`-Ddbdesk.dbsyncer.ui.url`、`-Ddbdesk.dbsyncer.nodes=host:pg:管理端口,...`、
`-Ddbdesk.dbsyncer.job`、`-Ddbdesk.dbsyncer.database`，换主用例另需 `-Ddbdesk.dbsyncer.killPrimary`。

**未做 / 已知限制**

- 成员节点只能显示主节点的 id 和 PG 地址：租约里没有主节点的管理端口，页面不能直接跳过去，需要用户另建连接。
- 经 dbproxy 的 `/<database>` 转发连接时，`/cluster` 反映的是被转发到的那个实例，没有单独验证。
