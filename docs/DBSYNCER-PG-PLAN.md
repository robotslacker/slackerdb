# dbsyncer PostgreSQL 源改进计划

在 master 上进行（2026-12-17 开始），做法与 [DBSYNCER-MYSQL-PLAN.md](DBSYNCER-MYSQL-PLAN.md) 相同。

## 1. 目标

1. PostgreSQL → slackerdb 的 CDC 同步完整可用：单机模式、集群模式（moraine 主节点）都要支持。
2. dbdesk 的数据同步页对 PG 作业同样可用（检查点、落后、错误）。
3. 补齐文档与测试记录。

## 2. 范围与决定

| 项 | 决定 |
|---|---|
| PG 版本 | **必须是 18**（用户决定，2026-12-17），不做版本矩阵；文档已改（`2a474ebe`） |
| 测试环境 | 本地 Homebrew `postgresql@18`（18.7）专用实例，见第 6 节；最终一轮在测试机上跑 |
| 集群 | 与 MySQL 相同：只支持 moraine，dbsyncer 只在主节点运行（第二阶段的机制与源无关） |
| 数据内联 | 保持开启 |
| `numeric` 的 `NaN`/`Infinity` | 写入 DECIMAL 时报错、作业暂停，不映射成 NULL（用户决定，2026-12-17） |

## 3. 现状问题

读代码确认的：

1. **快照点与复制起点不原子**：resync 在一个 `REPEATABLE READ` 事务里读 `pg_current_wal_lsn()` 当 CDC 起点，
   与复制槽无关。提交记录已写入 WAL、但在快照建立时还没对外可见的事务，既不在快照里，结束 LSN 又早于起点，
   会被跳过（丢事务）。正确做法是用复制槽导出的快照（`CREATE_REPLICATION_SLOT ... (SNAPSHOT 'use')` /
   `EXPORT_SNAPSHOT` + `SET TRANSACTION SNAPSHOT`）。待用并发写入的用例确认。
2. **事件时间取本机时间**：`ChangeEvent` 用 `System.currentTimeMillis()`；`lag.seconds` 只有 MySQL 有。
   pgoutput 的 Begin 消息带提交时间，可以补上。
3. **大事务没有内存上限**：`proto_version=1`，一个事务的行事件在 Commit 前全部攒在内存（MySQL 已改为溢出到临时文件）。
4. **无主键表跳过 UPDATE/DELETE**：模块已经给无主键表设了 `REPLICA IDENTITY FULL`（前镜像是整行），
   却仍然跳过；MySQL 已改为按前镜像定位一行。
5. **运行期 DDL 静默放弃表**：Relation 消息与启动时结构不同就放弃该表，只打 WARN，作业仍显示 `STREAMING`，
   这张表从此不再同步，接口与 dbdesk 上看不出来。
6. **权限**：`CREATE PUBLICATION ... FOR TABLE`、`ALTER TABLE ... REPLICA IDENTITY FULL` 都要求表的属主，
   README 只授了 `SELECT` + `REPLICATION`。待用非超级用户验证。
7. **复制槽失效**：`max_slot_wal_keep_size`、PG 18 新增的 `idle_replication_slot_timeout` 会让槽失效，
   报错是否明确、是否提示 resync，待验证。
8. **主备切换**：PG 17 起逻辑复制槽可以同步到备库（`failover` 槽 + `sync_replication_slots`），这是 PG 上与
   MySQL GTID 续传对应的机制；模块建槽时没有设 `failover`。
9. **连接失败判断靠消息文本**（`isConnectionFailure` 匹配 "connection"/"socket" 等），源库重启后能否重连待验证。
10. **生成列**：PG 18 的生成列默认是 VIRTUAL（不能发布），STORED 生成列要 `publish_generated_columns` 才发布；
    快照 `SELECT *` 包含它们，增量里没有，待验证目标值。
11. **分区表**：publication 加的是分区父表还是子表、`publish_via_partition_root`，待验证。

## 4. 方案

### 4.1 单机（第一阶段）

- 全类型对比（第 8 节）：快照与增量走同一套解码（快照按 PG 文本读取，与 pgoutput 的文本同一个转换器），修到全部一致。
- 修 1–5；验证 6–11，确认是问题就修。
- 用例：类型矩阵（多个 JVM 时区）、快照与并发写入、大事务、无主键表、运行期 DDL、源库重启、槽失效、权限、
  生成列、分区表、stop/start/resync。

### 4.2 集群（第二阶段）

机制与源无关（MySQL 第二阶段已做）。补 PG → 本地 DuckLake 的进程内换主用例（同 `MySqlLakeIntegrationTest`），
`tools/cluster-poc/dbsyncer-failover` 支持 PG 源跑一轮真实两节点换主。

### 4.3 dbdesk（第三阶段）

检查点显示 LSN、落后秒数（补上 2 之后）、错误；浏览器用例跑一个 PG 作业。

### 4.4 文档

README / devGuide / 手册第 21 章的 PG 部分（PG 18 准备清单、权限、复制槽与 WAL 保留、主备切换）。

## 5. 顺序

单机修复与测试 → 集群 → dbdesk → 文档收尾。

## 6. 本地 PostgreSQL 18 测试实例

```bash
brew install postgresql@18      # 18.7
B=/opt/homebrew/opt/postgresql@18/bin
D=$HOME/work/pg18-test          # 专用 datadir，不用 brew services
$B/initdb -D $D/data -U postgres --auth=scram-sha-256 --pwfile=<(echo 123456) -E UTF8 --locale=en_US.UTF-8
$B/pg_ctl -D $D/data -l $D/server.log start
$B/pg_ctl -D $D/data stop
```

`postgresql.conf` 追加：`port = 5418`、`listen_addresses = '127.0.0.1'`、`wal_level = logical`、
`max_replication_slots = 100`、`max_wal_senders = 50`、`max_slot_wal_keep_size = 4GB`。账号 `postgres/123456`。

运行端到端测试：

```bash
mvn -o -pl dbsyncer test -Ddbsyncer.it.excludedGroups=none -Dtest='Postgres*IntegrationTest' \
  -Ddbsyncer.it.pg.host=127.0.0.1:5418
```

测试参数集中在 `PgIt`（`dbsyncer.it.pg.host/.user/.password/.db/.url`）；每个作业结束后删掉自己的复制槽与 publication。

## 7. 进展

| 日期 | 事项 |
|---|---|
| 2026-12-17 | 用户决定只支持 PG 18，文档改为必须 18；本地 18.7 实例就绪；现有 `PostgresSyncIntegrationTest`（2 个用例）在 18 上通过（基线） |
| 2026-12-17 | 全类型对比测试 `PostgresTypeMatrixIntegrationTest`（44 列 × 快照/增量 INSERT/增量 UPDATE）：结果见第 8 节 |
| 2026-12-17 | 修复 T1–T9：快照与增量统一解码（`PgValues`），44 列三种 JVM 时区全部一致（第 8.1 节） |
| 2026-12-17 | 第 3 节问题 1（快照点与复制起点不原子）：复现确认会丢事务，改用临时槽导出的快照修复（第 9 节） |
| 2026-12-17 | 第 3 节问题 2：`lag.seconds` 按源库提交时间计算，事件时间改用提交时间（第 10 节） |
| 2026-12-17 | 第 3 节问题 3：大事务溢出到磁盘（第 11 节） |
| 2026-12-17 | 第 3 节问题 4：无主键表 UPDATE/DELETE 按前镜像执行（第 12 节） |
| 2026-12-17 | 第 3 节问题 5：运行期 DDL 调查完成，确认当前会静默丢数据，列出方案待用户选择（第 13 节） |
| 2026-12-17 | 用户决定先 A 后 B；方案 A 完成：结构变化一律暂停、不推进检查点，改表名/typmod/删列再加回/停机 DDL/无 DML 的 DDL 都能发现（13.4） |
| 2026-12-17 | 方案 B 完成：能跟随的结构变化自动改目标表并按主键回填；没有 DML 的表用标记消息对齐流的位置（13.5） |
| 2026-12-17 | 第 3 节问题 6：确认 README 的授权不够；改为先比对再修改，支持 DBA 预建 publication + 只读账号（第 14 节） |
| 2026-12-17 | 第 3 节问题 7：槽失效后旧代码只报原始错误、resync 也恢复不了；改为明确失败并提示 resync，resync 重建失效的槽（第 15 节） |

## 8. 全类型对比结果（修复前，2026-12-17）

`PostgresTypeMatrixIntegrationTest`，PG 18.7，JVM 时区 America/Vancouver，插入会话时区 Asia/Shanghai。
44 列中 35 列三条路径全部一致；4 列作业直接失败，5 列有值不一致（共 22 处）。

| # | 列 | 现象 | 路径 | 原因（初判） |
|---|---|---|---|---|
| T1 | `MONEY` | 作业 FAILED：`Bad value for type double : 1,234.56` | 快照 | JDBC `getObject` 把带货币格式的文本当 double 解析 |
| T2 | `DATE`/`TIMESTAMP`/`TIMESTAMPTZ` 的 `infinity`、`-infinity`、公元前 | 作业 FAILED：`long overflow` | 快照 | JDBC 把 infinity 映射成极值，再转 DuckDB 时溢出；DuckDB 本身支持 infinity 与公元前 |
| T3 | `TIME` 值 `24:00:00` | 变成 `00:00:00` | 快照 | `LocalTime` 不能表示 24:00 |
| T4 | `TIME(3)` | 丢小数秒：`12:34:56.789` → `12:34:56` | 增量 | 解码成 `LocalTime` 后绑定时截断 |
| T5 | `TIMETZ` | 变成 `1969-12-31 20:34:56` 这种时间戳文本，偏移丢失 | 快照 | JDBC 返回 `java.sql.Time`，按 VARCHAR 写入时转成了时间戳 |
| T6 | `INTERVAL` | `1 years 2 mons 3 days 4 hours 5 mins 6.789 secs`，与增量的 `1 year 2 mons 3 days 04:05:06.789` 不同 | 快照 | `PGInterval.toString()` 不是 PG 的输出格式 |
| T7 | `XML` | `org.postgresql.jdbc.PgSQLXML@56d3bc2a` | 快照 | 对象 `toString()` |
| T8 | `POINT` | 目标类型是 `BLOB`（README 是 VARCHAR），快照值 `(1.0,2.0)` 与增量 `(1,2)` 不同 | 快照、建表 | 类型推导落到 JDBC 兜底；`PGpoint.toString()` |
| T9 | 域类型（`DOMAIN ... AS INTEGER`） | 目标类型 `VARCHAR`，值一致 | 建表 | 没有按域的基础类型映射 |
| T10 | `NUMERIC(50,10)` | 目标是 `VARCHAR`（精确文本），README 7.1 仍写"截到 38" | 文档 | README 过时；与 MySQL 宽 DECIMAL 规则一致，按文本保留是对的 |

一致的列：布尔、整数（含 `OID`）、`NUMERIC(p,s)` 与无精度 `NUMERIC`、`REAL`/`DOUBLE`（含 NaN/±Infinity）、
`CHAR`/`VARCHAR`/`TEXT`/`NAME`/枚举、`BYTEA`、`BIT`/`VARBIT`、`DATE`、`TIMESTAMP`、`TIMESTAMPTZ`（时区换算正确）、
`UUID`、`JSON`（原样）/`JSONB`（规范化文本）、`INET`/`CIDR`/`MACADDR`、数组、范围、复合类型、`TSVECTOR`。

修复方向：快照不用 JDBC 的类型化对象，按列读 PG 文本（`getString`），与增量走同一个转换器
（`PgOutputDecoder.convert`，改成两边共用），这样两条路径天然一致；转换器补上 infinity/公元前（DuckDB 支持）、
`24:00:00`、`TIME` 小数秒、`MONEY`（按 `lc_monetary` 无关的方式取数值，例如快照里 `v::numeric`）。
`POINT` 与域类型修正类型推导。

### 8.1 修复后（2026-12-17）

快照与增量统一解码：

- 新增 `PgValues`：PG 值的文本形式 → 写入目标的值。pgoutput 的元组（`PgOutputDecoder`）和快照都走它；
  快照不再用 JDBC 的类型化读取，`SELECT *` 后按列 `getString`，即类型输出函数的结果，与 pgoutput 发来的文本相同。
  先试过在 SQL 里 `::text`，不行：那是类型转换而不是输出函数，`char(n)` 会去掉尾部空格、`inet` 会加上 `/32`。
- 日期时间交给 DuckDB 解析文本，不经 `java.time`（`LocalTime` 表示不了 24:00、`java.sql.Time` 丢小数秒、
  放不下 infinity 与公元前）。PG 的公元前写法改成 DuckDB 的：DuckDB 不认 `0044-03-15 BC`，
  而 `1500-01-01 00:00:00 BC` 会被**静默当成公元后**，必须改写成 `1500-01-01 (BC) 00:00:00`。
- `money` 按 `scale('1'::money::numeric)`（`lc_monetary` 的小数位数）从文本里的数字还原，与货币符号、分隔符无关。
- 类型来自 `pg_attribute`/`pg_type`：域类型（可嵌套）换成基础类型（T9），`pgTypeOid` 仍是列自己的类型，
  运行期与 Relation 消息比较不受影响；PG 几何类型映射为 VARCHAR（T8，原来与 MySQL 空间类型一起落到 BLOB）。
- 写入端 `LocalTime` 改为按文本绑定（`java.sql.Time` 丢小数秒，T4 的直接原因；目前只有旧代码路径会产生它）。

| 项 | 结果 |
|---|---|
| `PostgresTypeMatrixIntegrationTest`，JVM 时区 America/Vancouver、Asia/Shanghai、UTC | 44 列 × 3 条路径 × 4 组全部一致 |
| `PostgresSyncIntegrationTest` | 2 个用例通过 |
| 单元测试（新增 `PgValuesTest`：money 各种格式、公元前改写、bytea 十六进制与转义格式） | 91 个通过 |

README 7.1 已更新（T10 及上述行为）。

未覆盖：`numeric` 的 `NaN`/`Infinity` 目前保留文本、写入 DECIMAL 时报错暂停（不静默变 NULL）；
用户决定（2026-12-17）保持报错暂停，不改成 NULL。MySQL 侧共用的改动（写入端 `LocalTime`、快照读取器的文本模式、
几何类型映射）只影响 PG 路径；本机 MySQL 已删除，MySQL 集成测试未重跑。

## 9. 快照点与复制起点对齐（第 3 节问题 1，2026-12-17）

**问题**：resync 原来在 `REPEATABLE READ` 事务里读 `pg_current_wal_lsn()` 当增量起点。提交记录已写进 WAL、
但快照建立时还没对新快照可见的事务，既不在快照里，提交 LSN 又早于起点，walsender 会跳过它：**静默丢一个事务**。

**复现**：并发写入下这个窗口只有微秒级。8 个写线程（每个约 500 次提交/秒）期间 resync 6 轮，旧代码 3 万多行一行没丢，
随机压测证明不了什么。改为确定性复现：PG 在提交记录刷盘后、事务可见前等同步备库确认，
把 `synchronous_standby_names` 指向不存在的备库，让一个会话用 `synchronous_commit=on` 提交，
它就停在"在 WAL 里但不可见"；其余会话用 `local` 不受影响。在它停住时 resync，之后取消等待（事务在本地已提交，变得可见）：

| 实现 | 目标里的 id（源是 1、2、3） |
|---|---|
| 旧：`pg_current_wal_lsn()` + 普通快照 | `[1, 3]`，第 2 行永久丢失 |
| 新：临时槽导出的快照 | `[1, 2, 3]` |

**修复**：`snapshotAll` 在复制连接上建一个临时逻辑槽（`CREATE_REPLICATION_SLOT ... TEMPORARY LOGICAL pgoutput`，
默认导出快照），在普通连接的 `REPEATABLE READ` 事务里第一句 `SET TRANSACTION SNAPSHOT` 导入它读全部表，
返回这个槽的 consistent point；作业自己的槽从这点开始流。PG 保证导出的快照恰好包含 consistent point 之前提交的事务，
walsender 按同一个 LSN 比较跳过起点之前的提交，所以不缺也不重。建临时槽会等当时正在运行的事务结束，
上面那个卡住的提交正是这样被包含进快照的。

取舍：

- 不删掉重建作业自己的槽（那样也能对齐）：先删后建，崩在中间就丢槽；临时槽不动作业槽，连接断开自动删除。
- 代价：resync 期间多占 1 个复制槽和 1 个 walsender；源库有长事务时快照要等它结束。README 第 3 节、第 9 节已写明。

**测试**：`PostgresSnapshotConsistencyIntegrationTest`

- `snapshotWaitsForACommitThatIsInWalButNotYetVisible`：上面的确定性复现，旧代码失败、新代码通过。
  会改 `ALTER SYSTEM`（结束时 RESET），共用测试库上可用 `-Ddbsyncer.it.pg.alterSystem=false` 跳过。
- `resyncUnderConcurrentCommitsNeitherLosesNorRepeatsRows`：8 个写线程期间 resync 6 轮，逐 id 比较不缺、不多、不重
  （31160 行，全部一致）。

全部 PG 集成测试（5 个）和单元测试（91 个）通过。

## 10. 落后秒数与事件时间（第 3 节问题 2，2026-12-17）

**问题**：PG 作业没有 `lag.seconds`（只有 MySQL 有）；事件时间（表状态的 `last_event_at`）是读到它的本机时间。

**做法**：

- 提交时间取自 pgoutput 的 Begin 消息（2000-01-01 起的微秒），同一事务的事件时间都用它；
  `ChangeBatch.sourceTime` 带上它，lag 的计算与 MySQL 共用 `JobRuntime.lagSeconds`
  （有未写入事件：按最早一个的提交时间；没有：追平记 0，否则按最近读到的事务）。
- 追平（PG 没有 binlog 心跳）：两个信号。
  1. keepalive：walsender 解码完、等新 WAL 时，若客户端确认位置落后，会发 keepalive；驱动只把接收 LSN 推到它带的位置。
     最后一条数据消息之后接收 LSN 又前进了，就说明追平过。
  2. 探测：本作业 walsender 的 `pg_stat_replication.sent_lsn >= pg_current_wal_flush_lsn()`。

  只靠 keepalive 不够：关掉探测实测，源库空闲时启动后 20 秒、一次写入并写进目标后 11 秒才回到 0
  （客户端确认位置已等于 walsender 发送位置时，walsender 不发 keepalive）。只靠探测也不够：源库持续写作业之外的表时，
  `sent_lsn` 几乎总比当前 WAL 落后一点。两者都开时各场景都在毫秒级回到 0。

**测试**：`PostgresLagIntegrationTest`

| 场景 | 结果 |
|---|---|
| 启动后源库空闲 | 0 |
| 一行在缓冲里等攒批（`flushIntervalMs` 8 秒） | 每次采样都等于提交至今的秒数（±1） |
| 写进目标后 | 回到 0 |
| 表状态 `last_event_at` | 与提交时刻相差 0–1 ms |
| 源库每 5 ms 写一次作业之外的表，连续 8 秒采样 | 全是 0 |
| 重启后源库空闲 | 0 |
| 作业停着时提交一行，6 秒后启动 | 6（按提交时间，不是读到它的时间），写进目标后回到 0 |

全部 PG 集成测试（6 个）与单元测试（92 个）通过。

MySQL 的事件时间（`last_event_at`）仍是本机读到的时间，没有改：本机已删除 MySQL，无法回归；需要时再统一。

## 11. 大事务溢出到磁盘（第 3 节问题 3，2026-12-17）

**复现**：`PostgresLargeTransactionIntegrationTest`，`batch.maxBufferedBytes` 1 MiB，测试 JVM `-Xmx384m`，
单事务 INSERT 100 万行：改动前作业线程 `OutOfMemoryError: Java heap space`。

**修复**：与 MySQL 相同的机制。`PostgresSource` 的当前事务改为 `SpillableEventList`（超过 `batch.maxBufferedBytes`
写临时文件），Commit 时整个交出、不复制；MySQL 与 PG 的批次入口合并为 `JobRuntime.acceptBatch`，已溢出的事务单独成批，
写入端按 `batch.maxRows` 分块读回，仍在一个目标事务里与检查点一起提交。PG 作业的 `metrics.spilledTransactions` 也有值了。

顺带修的泄漏（两种源共用）：作业停止时 consumer 直接抛出，已溢出、还没交给缓冲的事务的临时文件不会删除，
要等进程退出；现在拒收时关闭。PG 读到一半断线的事务在 `readLoop` 的 finally 里关闭（重连后 walsender 从头重发）。

**测试**（`-Xmx384m`）：

| 用例 | 结果 |
|---|---|
| 有主键表单事务 INSERT 100 万行（8 种类型） | 溢出，约 45 秒写完，抽查行逐列一致，`sum(num)` 一致 |
| 同一张表单事务 UPDATE 100 万行 | 溢出，约 48 秒写完 |
| 无主键表单事务 INSERT 10 万行 | 溢出 |
| 读到一半停作业，再启动 | 目标 0 行（不会有半个事务）、临时文件已删；重启后 100 万行全部到齐 |

`spilledTransactions` = 3，测试结束后没有遗留临时文件。全部 PG 集成测试（8 个）与单元测试（92 个）通过。
MySQL 共用了 `acceptBatch`（逻辑原样搬过去，只多了停止时关闭），本机没有 MySQL，未重跑 MySQL 集成测试。

## 12. 无主键表的 UPDATE/DELETE（第 3 节问题 4，2026-12-17）

**问题**：作业已给无主键表设 `REPLICA IDENTITY FULL`（pgoutput 会带整行旧值），但 `PostgresSource.skipNoPk`
仍然跳过 UPDATE/DELETE 并告警，目标与源库不一致。写入端早已支持按前镜像定位一行（MySQL 在用）。
复现：`PostgresNoPrimaryKeyIntegrationTest` 在改动前源库 5 行、目标 7 行。

**修复**：去掉跳过，PG 与 MySQL 走同一套写入代码（按前镜像全部列 `IS NOT DISTINCT FROM` 找到一行，用 `rowid` 只改这一行）。
新增保护：Relation 消息里的 replica identity 不是 `f`（运行期被改成 `USING INDEX` 等）时，WAL 里的 UPDATE/DELETE
已经没有整行旧值，作业暂停并提示改回 FULL 后 resync，而不是让写入端逐条告警跳过。

**测试**（`PostgresNoPrimaryKeyIntegrationTest`，快照后与增量后都按多重集合比较全部行）：

| 场景 | 结果 |
|---|---|
| 两行完全相同，源库按 ctid 只改一行、只删一行 | 目标也只动一行 |
| 全 NULL 的行按 NULL 定位，改成含 `NaN` 的值 | 一致 |
| TOAST 大字段不变、只改其他列（新行里没有它） | 大字段保持原值（md5 一致） |
| TOAST 大字段改掉后按含大字段的前镜像删除 | 一致 |
| numeric、double、jsonb、timestamptz（微秒）、bytea 作为定位条件 | 一致 |
| 运行期 `REPLICA IDENTITY USING INDEX` 后 UPDATE | 作业 PAUSED，提示 FULL 与 resync；目标没有改到一半 |

全部 PG 集成测试（10 个）与单元测试（92 个）通过。代价与 MySQL 相同：每个事件扫一遍目标表，
大表上大量 UPDATE/DELETE 会慢，文档建议加主键或配置 `primaryKey`。

## 13. 运行期 DDL：调查结果与方案（第 3 节问题 5，2026-12-17；决定先 A 后 B）

### 13.1 pgoutput 实际发了什么

用 SQL 接口（`pg_logical_slot_get_binary_changes`，`proto_version 1`）逐条解码 PG 18.7 的 pgoutput 消息：

| 源库操作 | 流里看到的 |
|---|---|
| 任何 DDL 本身 | **什么都没有**。表结构变化只在该表下一次 DML 之前，以一条 Relation 消息出现（之后一直不写这张表就一直不知道） |
| `ADD COLUMN b int`（无默认值） | 下次 DML 前 Relation 多一列 |
| `ADD COLUMN c int DEFAULT 7` | 同上；**已有行在源库上变成 7，但没有任何行事件** |
| `ADD COLUMN d float8 DEFAULT random()`（易变默认值，整表重写） | 同上；重写**不产生行事件**，已有行的随机值目标拿不到 |
| `ALTER COLUMN b TYPE numeric USING b*2`（整表重写） | Relation 里类型 OID 变了；**已有行的值变了（40→80.0），没有行事件** |
| `ALTER COLUMN TYPE varchar(20)→varchar(50)`、`numeric(10,1)→(12,3)` | 类型 OID 不变，只有 typmod 变（当前代码不解析 typmod，发现不了） |
| `DROP COLUMN` | Relation 少一列 |
| `RENAME COLUMN a TO a2` | Relation 里列名变了；消息里没有 attnum，**与"删一列再加一列"无法区分** |
| `RENAME TABLE t TO t2` | Relation 的 relation id 不变，表名变了 |
| 同一事务里 INSERT、ADD COLUMN、INSERT | 事务中间插一条新的 Relation，前后两段列数不同 |
| `SET DEFAULT` / `SET NOT NULL` | 不可见；不影响同步（行事件里就是实际值） |
| `DROP TABLE` | 什么都没有；表从 publication 里自动消失 |
| `CREATE TABLE` | 什么都没有；不在 `FOR TABLE` 清单里，之后的写入也不发 |

### 13.2 当前代码的行为：静默丢数据

用一个临时集成测试复现（`ADD COLUMN c INT DEFAULT 7`，随后 INSERT 一行、UPDATE 一行，再重启）：

1. 收到 Relation 后 WARN 并"放弃该表"，作业仍是 STREAMING；这张表的后续变更被丢弃，**但检查点照常前进、slot 照常 ACK**；
2. 重启后启动校验发现目标少一列，作业 PAUSED，提示"修好目标结构后重启即可恢复"；
3. 照提示手工给目标加列再重启：从已经前进的检查点继续，被丢弃的 INSERT/UPDATE **永久丢失**，已有行的 `c` 是 NULL（源库是 7）。

`RENAME TABLE` 更隐蔽：新表名不在映射里，事件在写入端按"未映射的表"以 DEBUG 级别跳过，作业一直 STREAMING。

不论选哪个方案，下面这些都要先修：不再推进越过"无法应用的变更"的检查点；`RENAME TABLE`、typmod 变化要能发现；
README 8.1/8.2 的"修好后重启即可恢复"要改掉（实际是丢数据）。

### 13.3 方案

**方案 A：暂停，整作业 resync（最小、最稳）**

收到与已知结构不同的 Relation（含改名、typmod）就在这个事务之前暂停，检查点停在上一个事务，提示 resync。
- 优点：实现小；不会有任何不一致；与 PG 只能"整作业重灌"的现状一致。
- 缺点：源库每次改表结构都要整作业重灌（大库代价高）；迁移脚本频繁的库基本不可用。

**方案 B：自动跟随 + 按主键回填（推荐）**

收到 Relation 后在事务边界改目标表：加列、删列、改类型（DuckDB `ALTER COLUMN TYPE`），然后对受影响的列**回填**：
按主键从源库重新读这一列的当前值，`UPDATE` 目标。改列名按"删列 + 加列 + 回填"处理（结果正确，代价是整列重读）。
- 为什么回填能收敛：流里此后该表的每个行事件都带整行新值，会覆盖回填值；之后再没被改过的行，回填读到的就是它的最终值。
  回填期间源库新删的行在目标里找不到，跳过即可，稍后流里的 DELETE 会删掉它。
- 解决了 13.1 里三种"源库值变了但没有行事件"（常量默认值、易变默认值、`USING` 改类型）。
- 仍然暂停的情况：无主键表（无法按行回填）、改表名（目标表名按模板生成，自动改名容易撞名）、
  DuckDB 无法完成的类型转换、主键列改类型（DuckDB 不允许）。
- 代价：回填要整列读源表、整列更新目标，大表一次 `ADD COLUMN DEFAULT` 就是一次全表读写（DuckLake 上会产生大量文件）；
  实现量中等（DDL 生成、回填、与 flush 互斥、崩溃恢复：回填做到一半重启要能继续）。

**方案 C：单表自动重建**

结构变化时只对这一张表 DROP/CREATE + 重新快照，其他表照常。
- 难点：单表快照（时刻 T）与流的位置（P < T）之间的事件要重放到新快照上，INSERT 是 append，会撞主键或重复；
  需要在追平前改成 upsert 模式、无主键表无法去重。README 4.1 明确不支持单表 resync，等于先做单表 resync。
- 代价比 B 高，只在"表小、改结构频繁"时更划算。

**方案 D：事件触发器捕获 DDL 文本（不推荐）**

在源库装 `ddl_command_end` 事件触发器，把 DDL 文本写进一张同步的表，流里就能按顺序拿到 DDL（类似 MySQL）。
- 需要超级用户建事件触发器（侵入源库），PG DDL 要翻译成 DuckDB；
- 拿到 DDL 文本也解决不了易变默认值和 `USING` 表达式的值，仍然要回填；投入大、收益不比 B 多。

无论选哪个，`DROP TABLE` 只能在下一次启动校验时发现（流里没有）；`CREATE TABLE` 不会自动纳入（publication 是表清单）。

### 13.4 方案 A 的实现（2026-12-17 完成）

用户决定：先做 A 止住丢数据，再在它上面做 B。

- 基准：检查点时刻的源表结构，复用 MySQL 的 `v$dbsync_schema`；PG 进入 STREAMING 前保存。
  `SourceTable` 新增 `pgRelid`（表 OID），列新增 `pgTypmod`、`pgAttnum`，由 `TableRouter.enrichPostgresColumns` 填入；
- 比较：`PgSchemaCheck`。Relation 消息比表名、列名与顺序、类型 OID、typmod；目录再比列号、生成列、主键；表按 OID 找；
- 三个入口：
  - `PostgresSource.validateRelation`：消息不同就在当前事务之前暂停；消息相同再比一次目录（删列再加回同名同类型，消息一模一样）；
  - `checkSourceSchema`：`replication.schemaCheckIntervalMs`（默认 60 秒，0 关闭）周期比对，抓没有 DML 的表；
    pgjdbc 的 `read()` 没有消息时一直阻塞，所以发现后终止复制连接把读线程叫醒；
  - `JobRuntime.checkPostgresCheckpointSchema`：续传前比对（停机期间的 DDL、上次暂停后没 resync 就重启）；
- 启动时目标结构不一致：PG 不再"放弃该表"，直接暂停；
- `abandonedTables` 删除；README 8.1/8.2 改正（"修好目标结构后重启即可恢复"会丢数据）；
- 顺带修了删除作业时不清理派生 slot/publication 的条件：以前配置了 `statusIntervalMs` 也被当成"显式配置了名称"；
- 测试：`PostgresRuntimeDdlIntegrationTest`（同一作业依次走 ADD COLUMN DEFAULT + 不 resync 重启、varchar 改长度、
  删列再加回、无 DML 的 `ALTER TYPE USING`、停机期间加列、改表名，每次 resync 后比对源与目标），`PgSchemaCheckTest`。

B 在 A 上做：`validateRelation`/`checkSourceSchema` 发现的变化里，能自动跟随的（加列、删列、改类型、改列名）
改成"在事务边界改目标表 + 回填 + 在 DDL 事务里保存新结构"，其余（无主键表、改表名、DuckDB 做不到的类型转换、
主键列改类型、删表）保持暂停。

### 13.5 方案 B 的实现（2026-12-17 完成）

- **跟随时机**是关键：回填读源库当前值，必须在流读到 DDL 之后做，否则流里 DDL 之前的旧结构行事件会覆盖回填值
  （例如 `ALTER TYPE ... USING` 改写过的值被旧值盖回去）。
  - Relation 路径：Relation 消息就在 DDL 之后第一个写这张表的事务里，在这个事务提交时跟随；
  - 标记路径（没有 DML 的表、停机期间的变化）：`pg_logical_emit_message(false, 'slackerdb.dbsyncer.schema', '作业:随机串', true)`，
    订阅带 `messages 'true'`。非事务消息在解码到它的记录时发出，之前提交的事务都已经发出；
    跟随前再读一次目录，与发现时不同就重写标记。实测 `pg_logical_emit_message` 默认对 PUBLIC 可执行（`proacl` 为空），
    非超级用户的权限待第 3 节问题 6 一起验证；
- **为什么收敛**：DDL 拿 AccessExclusive 锁，这张表上 DDL 之后提交的事务都按新结构编码、带整行新值；回填之后它们按顺序覆盖；
  之后没再改过的行，回填值就是最终值。回填时源库已删的行在目标里改不到也不要紧（流里的 DELETE 随后删掉），新插入的行同理；
- **流的结构与目录不一致**（停机期间连续改了几次）：Relation 路径只取消息里有的列；目录里之后才加的列等它自己的变化，
  之后删掉的列不加；同一列之后又改了类型才暂停；
- **省掉回填**：只放宽类型修饰；新列在"没有行事件的行"里全是 NULL（`age(xmin) > age(触发事务号)`；
  不能凭"没有默认值"判断：`ADD COLUMN ... DEFAULT random()` 再 `DROP DEFAULT`，已有行有值、目录里却没有默认值）；
- **原子性**：DDL、带变化的源事务、回填、新结构、检查点在一个 DuckDB 事务里；失败整体回滚，重启从上一个检查点重新跟随
  （回填做到一半不保存进度，重来一遍）；
- **仍然暂停**：改表名、删表、主键变化、主键列被改写或改类型、无主键表需要回填、流位置之后同一列又改过、DuckDB 执行失败；
- **发现不了**：同类型同修饰的 `ALTER COLUMN TYPE ... USING`（目录和流都不变）；
- **未验证**：目标是 DuckLake 时 DDL 与 `UPDATE ... FROM (VALUES ...)` 在同一事务里（本地测试用内存 DuckDB），集群联调时验证；
- 测试：`PostgresRuntimeDdlIntegrationTest` 两个用例：
  - 跟随：加带默认值的列（2500 行，超过一个回填块）、事务内 DDL、放宽 varchar、`USING` 改类型（DuckDB 自己转不了）、
    删列再加回、改列名、无 DML 的整表重写、停机期间三种 DDL，每步比较源与目标的全部行与列；
  - 暂停：改表名（含不 resync 重启）、无主键表加带默认值的列、主键列被改写，resync 后恢复。

## 14. 非超级用户权限（第 3 节问题 6，2026-12-17）

### 14.1 实测（PG 18.7，账号 `LOGIN REPLICATION` + `SELECT`，不是表属主）

| 操作 | 结果 |
|---|---|
| `CREATE PUBLICATION ... FOR TABLE` | `permission denied for database`；授了库的 `CREATE` 之后仍是 `must be owner of table` |
| `ALTER PUBLICATION`（DBA 建的） | `must be owner of publication`，表清单相同也不行 |
| `ALTER TABLE ... REPLICA IDENTITY FULL` | `must be owner of table` |
| 建/删逻辑槽、复制连接、临时槽导出快照 | 可以（`REPLICATION`） |
| `pg_logical_emit_message` | 可以（默认对 PUBLIC 开放） |
| `pg_current_wal_lsn()`、`pg_replication_slots`、`pg_publication_tables`、`pg_attribute` | 可以 |
| `pg_stat_replication.sent_lsn`（自己的 walsender） | **NULL**，要 `pg_read_all_stats` |

旧代码的问题：

- 不论 publication 是否已覆盖，每次启动都 `ALTER PUBLICATION ... SET TABLE`，所以 DBA 预建 publication 也没用，
  只能给同步账号表的属主权限；而且显式配置的 publication 若和别的订阅共用，会被 `SET TABLE` 删掉别的表。
- 无主键表每次都 `ALTER TABLE ... REPLICA IDENTITY FULL`，已经是 `FULL` 也要属主。
- DBA 的 publication 只发部分操作、带行过滤或列清单时不检查，目标悄悄少数据。
- 没有 `pg_read_all_stats` 时追平探测永远是 false，空闲源库上 `lag.seconds` 要等 keepalive 才归 0。
- 只配了 publication（槽是派生的）时，删除作业不删槽，槽一直占住 WAL。

### 14.2 修复

- `ensurePublication`：先查 `pg_publication`（四种操作都要发布）和 `pg_publication_tables`（覆盖哪些表；
  作业的表不能有 `rowfilter`，`pg_publication_rel.prattrs` 不能有列清单。最初逐列比对 `attnames`，停机期间删了列时
  会把检查点结构里的旧列误判为漏发，改成只要有列清单就拒绝：之后加的列本来也不会被发布）。已覆盖就不改；缺表时显式名称只 `ADD TABLE`，派生名称
  `SET TABLE`；`FOR ALL TABLES` 不改。
- `applyReplicaIdentityFull`：`relreplident` 已是 `f` 就跳过。
- 权限不足（SQLSTATE 42501）时报出要 DBA 执行的完整语句（`CREATE PUBLICATION ...`、`ALTER PUBLICATION ... ADD TABLE ...`、
  `ALTER TABLE ... REPLICA IDENTITY FULL`）。
- `caughtUp`：`sent_lsn` 为 NULL 时比较接收位置与 `pg_current_wal_flush_lsn()`，记一次 WARN 建议授 `pg_read_all_stats`。
- `cleanupReplication`：槽和 publication 分开判断是否派生。

### 14.3 用例

`PostgresPermissionIntegrationTest`：表属于另一个 NOLOGIN 角色，同步账号只有 `REPLICATION` + `SELECT`。

1. 没有 publication：失败，错误里有 `CREATE PUBLICATION` 和 `replication.publication`；
2. DBA 的 publication 缺一张表：失败，错误里有 `ADD TABLE`；
3. 改成 `FOR TABLES IN SCHEMA`（多覆盖一张作业之外的表）：不再改 publication；无主键表不是 `FULL`，失败；
4. DBA 设好 `FULL`：快照、`lag.seconds` 归 0（没有 `pg_read_all_stats`）、增量（含无主键表和作业之外的表）；
5. 没有 DML 的 `ADD COLUMN ... DEFAULT`：标记消息 + 回填；
6. 停机写入后续传；授 `pg_read_all_stats` 后 resync，`lag.seconds` 5 秒内归 0；
7. 删除作业：派生的槽删掉，DBA 的 publication 保留。

第二个用例：publication 只发 `insert, update`、带 `WHERE`、带列清单，三种都启动失败；改正后正常启动。

## 15. 复制槽失效（第 3 节问题 7，2026-12-17）

### 15.1 实测

- `max_slot_wal_keep_size='1MB'`，槽不活动时写约 80MB WAL、`CHECKPOINT`：`wal_status = lost`，`invalidation_reason = wal_removed`；
- PG 18 `idle_replication_slot_timeout='1s'`，槽不活动 2 秒后 `CHECKPOINT`：`invalidation_reason = idle_timeout`；
  运行中的作业在重连间隙（`reconnect.intervalMs`）槽也是不活动的，同样会被失效；
- 失效的槽 `START_REPLICATION` 报 `can no longer access replication slot "..."`，DETAIL 是失效原因；
  `confirmed_flush_lsn` 仍在。

旧代码：

- 启动时 `ensureSlot` 只看 `confirmed_flush_lsn`，复用失效的槽，作业 `FAILED`，错误只有 PostgreSQL 的原文，没有提示 resync；
- **resync 也恢复不了**：resync 同样复用已有的槽，`START_REPLICATION` 再次失败，只能手工删槽。

### 15.2 修复

- `ensureSlot` 先查 `invalidation_reason`/`wal_status`：已失效时，续传直接失败（原因 + `resync=true` 提示）；
  resync 删掉失效的槽重建。`wal_status = 'unreserved'` 时记 WARN。
- 读取中报 `can no longer access replication slot`（运行中被失效：walsender 被终止、重连时失败）时不再重连，
  查一次失效原因，换成同样的错误。
- 与 MySQL 的 binlog 被清理一致：`FAILED` 而不是 `PAUSED`。

### 15.3 用例

`PostgresSlotInvalidationIntegrationTest`（临时改全局参数，结束时恢复）：

1. `wal_removed`：停机写入 → 槽失效 → 不 resync 启动失败（错误含 `wal_removed`、`resync=true`）→ resync 后停机期间的行也在，新槽上增量正常；
2. `idle_timeout`：停机超时失效，同上；
3. 运行中：终止 walsender，重连间隙里超时失效，重连时失败并给出同样的错误，resync 后恢复。
