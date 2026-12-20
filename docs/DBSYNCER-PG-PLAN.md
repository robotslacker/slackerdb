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
11. **分区表**：publication 加的是分区父表还是子表、`publish_via_partition_root`。已做，见第 19 节。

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
  -Ddbsyncer.it.pg.host=127.0.0.1:5418 -Ddbsyncer.it.pg.url=jdbc:postgresql://127.0.0.1:5418/postgres \
  -Ddbsyncer.it.pg.bin=/opt/homebrew/opt/postgresql@18/bin
```

`PostgresSyncIntegrationTest` 只读 `dbsyncer.it.pg.url`（不给就连默认的远程地址）；自带 PG 集群的换主、重启测试要 `dbsyncer.it.pg.bin`。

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
| 2026-12-17 | 第 3 节问题 8：复制槽默认设 failover，本机一主一备切换后不 resync 续传；顺带修了空闲时不确认位置导致主库快速关机卡 60 秒、驱动自动 flush 让槽越过检查点（第 16 节） |
| 2026-12-17 | 第 3 节问题 9：重连判断改为按 SQLSTATE；源库快速重启、崩溃重启期间持续写入，不丢不重（第 17 节） |
| 2026-12-17 | 第 3 节问题 11：分区表按根表同步，publication 按根表发布；ATTACH/DETACH/删分区/TRUNCATE 单个分区流里没有，比对目录暂停（第 19 节） |
| 2026-12-17 | 集群（第二阶段）：PG → DuckLake 用例与两节点换主；修了 DuckLake 上 PG 的 UPDATE 被当成改主键、改主键丢 TOAST 值、旧主节点占着复制槽新主节点接不上（第 20 节） |
| 2026-12-17 | 测试机步骤（`docs/DBSYNCER-PG-TEST.md`）：本机试跑时发现 DuckLake 上缺列的 UPDATE 逐条扫表、写入跟不上，改为归并后一次读出（20.1 第 4 条）；`PgLocalCluster` 在 root 下用 `postgres` 用户执行 initdb |
| 2026-12-18 | 第 19.6 节：目录比流超前时误报"分区被 TRUNCATE"（停机期间 TRUNCATE 根表后续传必然误暂停），改为随标记消息判断 |
| 2026-12-17 | dbdesk（第三阶段）：两节点集群上 PG 作业的浏览器验收通过；PG 作业不再显示 GTID、失败的 DDL，重新同步的确认说明按源库类型给出（第 21 节） |
| 2026-12-17 | 文档（第四阶段）：用户手册第 21 章（中英文）补 PostgreSQL：能力与边界、PG 18 准备清单（参数、账号、属主/DBA 预建两种做法、生成列、行标识）、快速开始、表结构变化、复制槽与 WAL 保留、源库主备切换、集群里的槽接管、排查、限制；PDF 构建无警告 |
| 2026-12-17 | 第 3 节问题 10：生成列不进目标；发现无主键表/主键是生成列的表加进 publication 后，PG 18 会拒绝源库上的 UPDATE/DELETE，改为启动前拒绝；DROP EXPRESSION 能跟随（第 18 节） |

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
- 目标是 DuckLake 时 DDL 与 `UPDATE ... FROM (VALUES ...)` 在同一事务里：已验证（DuckLake 与 moraine 本地 catalog，第 20 节）；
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

## 16. 主备切换：failover 槽（第 3 节问题 8，2026-12-17）

### 16.1 改动

- `replication.failover`（默认 `true`）：建槽后执行复制协议命令 `ALTER_REPLICATION_SLOT ... (FAILOVER true)`（PG 17+）；
  已有的槽启动时按配置改过来，改不了只告警。临时快照槽不设（临时槽不能是 failover 槽）。
- 读取中报 `replication slot "..." does not exist`（切换到没有同步这个槽的备库）：不再重连，`FAILED` 并说明 failover 槽的条件、提示 resync。
- `ConfigMerge.replication` 没有合并作业级的 `specified`：作业级配置的 publication 被当作派生名（会 `SET TABLE` 删掉别的表）。
  改为合并两级。
- **空闲确认**：只有作业之外的 WAL 时（别的库、checkpoint 记录、关机检查点）没有事务可确认，槽的 `confirmed_flush` 停在最后一个
  事务。主库快速关机（`pg_ctl stop -m fast`）时 walsender 要等客户端确认关机检查点（`WalSndDone` 要求 flush 位置等于已发送位置），
  实测卡了 60 秒（`wal_sender_timeout`）才断开。改为 flusher 线程按 `statusIntervalMs`（至少 1 秒）检查：keepalive 把接收位置推过了
  最后一条数据消息时，先写出缓冲、再写一个只含位点的检查点（与第 3 节"只有无关事务"的 G1 检查点相同）、再 ACK。改后快速关机 122 ms。
  先取位置再写缓冲：这个位置之前提交的事务都已在缓冲里；读线程恰好读到下一个事务的第一条消息时取到的位置不晚于那个事务的提交，确认它也安全。
- **驱动自动 flush（旧代码就有的隐患）**：加了空闲确认后 `PostgresLagIntegrationTest` 重启时报"槽在检查点之前"
  （槽 3/FA73C800，作业确认过的最大位置 3/FA73C690）。原因在 pgjdbc 的 keepalive 处理：客户端确认的位置不早于最后一条消息的
  起点时，驱动自己把 flush 推到服务器位置并随状态包发出去。槽于是越过检查点，重启时的安全校验误报，只能 resync。
  旧代码确认的是事务结束 LSN，同样可能满足这个条件。
  - 新版驱动（42.7.7）有 `withAutomaticFlush(false)`，试过能解决；但项目用的 42.7.2 没有这个开关，升级要改根 pom 的
    `postgres.version`（dbserver 也用它），而 42.7.7 的 `getTables(catalog, ...)` 按库名过滤，对 slackerdb 返回空结果
    （`Sanity02Test` 失败）。这是 dbserver 与新版 pgjdbc 的兼容问题，不在本项范围内，**没有升级**，记为待办。
  - 改为在 42.7.2 上让检查点跟上驱动：空闲推进任务取 `max(keepalive 接收位置, 驱动已确认的位置)`；
    作业停止时（流已关闭，用关闭时记下的值）再推进一次。驱动只在"收到的消息都已确认"时自动推进，这段 WAL 里没有作业的事务，
    写成检查点是安全的。正常停止后不再误报（修改前连续 3 次失败，修改后连续 3 次通过）。
  - **反馈改到读线程上发**（全量回归时发现）：一次全量回归里 `PostgresRuntimeDdlIntegrationTest` 的停止卡了 60 秒，
  另一次 `PostgresFailoverIntegrationTest` 主库快速停机又花了 60 秒。pgjdbc 的 `read()` 阻塞等消息时一直持有连接锁
  （`QueryExecutorImpl.readFromCopy` 里 `lock.obtain()`），flusher 线程上的 `forceUpdateStatus`（批提交后确认、空闲推进）
  要等到下一条消息才拿得到锁；源库空闲时就是几十秒，这期间 flusher 线程上的周期比对、空闲推进全停，确认也发不出去，
  主库快速停机要等 walsender 超时。现在读循环用 `readPending()`（非阻塞，驱动照常处理 keepalive）+ 空闲时睡 10 ms，
  确认位置由别的线程记下、读线程每轮发一次（位置变了才发）。卡顿是偶发的（单测重复 5 次没复现），修改后 lag/failover/DDL
  连续 3 轮通过、主库停机 118–128 ms，再跑全量回归确认。
- 剩下的窗口：驱动自动确认后、下一次空闲推进（`statusIntervalMs`，默认 10 秒）之前进程被杀，重启仍会报"槽在检查点之前"，
    需要 resync。不丢数据，只是多一次 resync；错误信息里说明了这种可能。

### 16.2 用例

`PostgresFailoverIntegrationTest`（`-Ddbsyncer.it.pg.bin=...`，测试自己 initdb 一主一备，端口 5420/5421，trust 认证，结束时删除）：

- 备库 `sync_replication_slots=on`、`hot_standby_feedback=on`，主库 `synchronized_standby_slots='standby1'`，作业连接串
  `127.0.0.1:5420,127.0.0.1:5421?targetServerType=primary`。
- failover 槽：等备库上的槽 `synced` 且追到作业已确认的位置（实测约 25 秒，槽同步进程的间隔），再写一批（UPDATE + INSERT，
  写进目标、备库上的槽多半还没跟上），快速关主库（断言 10 秒内）、提升备库；新主库上写入和删除，目标一致（290 行），作业全程 `STREAMING`。
- 非 failover 槽：切换后 `FAILED`，错误含 `does not exist`、`failover`、`resync=true`；在新主库上 resync 后继续。

### 16.3 未覆盖

- 切换时没设 `synchronized_standby_slots`：目标可能比新主库多事务，模块发现不了（文档要求设置）。
- 级联备库、逻辑备库（PG 16 起备库上也能做逻辑解码）没测。

## 17. 断线判断与源库重启（第 3 节问题 9，2026-12-17）

### 17.1 问题

`isConnectionFailure` 只按英文关键字（connection、socket、terminating、broken pipe、i/o error）判断能不能重连，认不出来的直接 `FAILED`：

- 重启窗口里重连碰到的 `FATAL: the database system is starting up / shutting down / in recovery mode`（SQLSTATE 57P03）没有这些词；
- 源库 `lc_messages` 不是英文时，服务器发来的消息是本地化的；
- 驱动自己的消息按 JVM 语言翻译：pgjdbc（项目用的 42.7.2，42.7.7 相同）在 `ja` 下 "Connection refused" 是「への接続が拒絶されました」，`ru` 下 I/O 错误是
  「Ошибка ввода/вывода при отправке бэкенду」，都不含英文关键字。这样的 JVM 上源库一重启作业就 `FAILED`。

### 17.2 修复

先看 SQLSTATE：`08xxx`（连接异常；驱动的 I/O 错误也报 08006）、`57P01`/`57P02`（管理员/崩溃关闭）、`57P03`、`53300`（连接数满）；
再看异常链里有没有 `IOException`；最后才用原来的关键字匹配兜底。槽不存在、槽已失效（42704、55000）不重连（第 15、16 节）。

### 17.3 用例

- `PostgresSourceConnectionFailureTest`：上面这些错误（含日语、俄语、中文消息）按断线处理；槽不存在、权限不足、槽失效不按断线处理。
- `PostgresRestartIntegrationTest`（`-Ddbsyncer.it.pg.bin=...`，自己 initdb，端口 5422）：一个线程持续单行插入，源库依次
  快速停止、immediate（崩溃）、快速停止，每次停 2.5 秒再启动；作业全程 `STREAMING`，结束后目标与源库行数、`sum(k)` 一致（378 行）。
  重连间隔 500 ms、最多 30 次。57P03 窗口在本机太短没有碰到，由单元测试覆盖。

## 18. 生成列（第 3 节问题 10，2026-12-17）

### 18.1 实测（PG 18.7）

- pgjdbc（42.7.2 与 42.7.7）的 `getColumns` 对 STORED 和 VIRTUAL（PG 18 默认）生成列都报 `IS_GENERATEDCOLUMN = YES`，
  模块把两种都排除在目标表之外（与 MySQL 一致）；快照和增量都不带它们，结果一致。
- publication 默认不发布生成列；`publish_generated_columns = stored` 时 STORED 列出现在 Relation 和行事件里，作业照常同步（目标仍不含）。
- **行标识里有未发布的生成列时，PG 18 拒绝这张表的 UPDATE/DELETE**（`cannot update table "..."`，
  DETAIL `Replica identity must not contain unpublished generated columns`），而且是在表进 publication 之后、对**应用**的写入报错：

  | 表 | 默认 publication | `publish_generated_columns = stored` |
  |---|---|---|
  | 主键正常，其它列是生成列 | 可写 | 可写 |
  | 主键是 STORED 生成列 | **UPDATE 失败** | 可写 |
  | 无主键（FULL），有 STORED 生成列 | **UPDATE/DELETE 失败** | 可写 |
  | 无主键（FULL），有 VIRTUAL 生成列 | **UPDATE 失败** | **UPDATE 失败**（VIRTUAL 不能发布） |

  旧代码会对无主键表设 `REPLICA IDENTITY FULL` 并把它加进 publication：源库上这张表的业务写入从此失败。

### 18.2 修复

- `prepare` 在改动源库之前（建/改 publication、设 FULL 之前）检查每张表：行标识（主键 / `USING INDEX` 的索引 / FULL 或将被设成 FULL）
  里有 VIRTUAL 生成列，或有 STORED 生成列而 publication 没设 `publish_generated_columns = stored`，就拒绝启动，说明原因和改法，源库不做任何改动。
- 主键是生成列时，建映射的错误从"is excluded from target"改为说明它是生成列、建议用作业级 `primaryKey`。
- **作业级 `primaryKey` 不在行标识里**（排查第 4 步时发现，和生成列无关，所有 PG 表都有）：PG 的 DELETE 只带行标识列，
  只改非标识列的 UPDATE 不带旧行。表有主键 `id`、作业覆盖成 `primaryKey: [k]` 时，DELETE 在目标上按 `k` 找不到行，
  **静默没删**（只有一条 "DELETE affected 0 rows" 警告）。MySQL 的 binlog 是整行镜像，没有这个问题。
  现在启动前检查：覆盖的主键列不全在行标识里（且行标识不是 FULL）就拒绝，提示设 `REPLICA IDENTITY FULL` 或
  `USING INDEX`；无主键表本来就设成 FULL，不受影响。运行中改行标识不在这个检查范围内。
- `ALTER COLUMN ... DROP EXPRESSION`（生成列变成普通列，已有行保留算好的值）：Relation 消息里的生成列标记是从已知结构抄来的，
  看不出变化；Relation 路径已有的目录比对加上生成列标记，变了就跟随（加列 + 按主键回填）。周期比对（标记消息路径）本来就能发现。

### 18.3 用例

`PostgresGeneratedColumnIntegrationTest`：

1. 默认 publication：目标只有普通列；快照、INSERT/UPDATE/DELETE 一致；运行期加 STORED、VIRTUAL 生成列，目标不变、作业不暂停；
   `DROP EXPRESSION` 后目标加列并回填（`schemaCheckIntervalMs: 0` 时也能跟随，只靠 Relation 路径）；
2. 同上，publication 设 `publish_generated_columns = stored`；
3. 行标识：主键是生成列 → 建映射失败；改用作业级主键 → 启动前拒绝，没有建 publication，源库 UPDATE 照常；无主键表带 VIRTUAL 生成列 →
   拒绝且没有设 FULL；DBA 建 `publish_generated_columns = stored` 的 publication 后，作业级主键 `a` 仍不在行标识 `k` 里 → 拒绝；
   DBA 设 `REPLICA IDENTITY USING INDEX`（a 上的唯一索引）后正常同步，DELETE、改 a 的 UPDATE 都对。

`PostgresNoPrimaryKeyIntegrationTest.primaryKeyOverrideOutsideTheReplicaIdentity`：普通表（主键 id，作业覆盖成 k）→ 拒绝，
源库行标识没被改；DBA 设 FULL 后 DELETE、只改 k 的 UPDATE 都同步。

### 18.4 限制

- 作业运行中给无主键表加生成列（或把主键换成含生成列的）：PG 立刻拒绝这张表的 UPDATE/DELETE，这是源库自己的规则，模块拦不住；文档提醒。

## 19. 分区表（第 3 节问题 11，2026-12-17）

### 19.1 原来的问题

`information_schema.tables` 把分区根表和每个分区都列成 `BASE TABLE`，`match: "app.*"` 会把根表和各分区都当成表同步：
根表的快照含全部分区的行，分区又各同步一份；publication 不按根表发布时流里是分区的名字，根表的目标收不到增量，
永远停在快照（静默不一致）。

### 19.2 PG 18 实测（pgoutput，`publish_via_partition_root = true`）

- INSERT/UPDATE/DELETE 都按根表的 relid 发；跨分区的 UPDATE 发成根表上的 DELETE + INSERT；各分区也会发 Relation 消息（模块忽略）；
- `TRUNCATE` 根表：发成根表的 Truncate；
- **`TRUNCATE` 单个分区：什么都不发**（pgoutput 跳过 `publish_as_relid` 不是自己的分区），整个事务从流里消失；
- `ATTACH`/`DETACH`/`DROP` 分区：DDL，流里本来就没有。

### 19.3 做法

- 建映射：规则选中的表里，上级（`pg_partition_ancestors`）也被选中的分区不单独同步；
- publication：作业有分区表时，派生的 publication 建成/改成 `publish_via_partition_root = true`；显式配置的没设就拒绝
  （改它会改变所有订阅收到的表名）。要在覆盖比对之前处理：不按根表发布时 `pg_publication_tables` 列的是分区；
- 拒绝：无主键的分区表（每个分区自己的行标识，新分区默认没有 FULL，源库会拒绝它的 UPDATE/DELETE）、外部表分区；
- 已知结构（`v$dbsync_schema`）里记下叶子分区（OID、名字、relfilenode），周期比对、续传前、跟随时与目录比：
  - 新分区里有 `age(xmin)` 比分区（及根表之下各层上级）`pg_class` 行更老的行 → ATTACH 了有数据的表 → 暂停；
  - 分区没了：不存在 → 删了 → 暂停；还在且非空 → DETACH 了有数据的 → 暂停；
  - relfilenode 变了、没有比分区 `pg_class` 行更老的行、同时没有列类型变化 → TRUNCATE 了这个分区 → 暂停；
  - 流里 TRUNCATE 了根表：提交时跟随（保存新的 relfilenode），该事务写的分区 `pg_class` 行（xmin = 它的 xid）不算；
  - 其余（新的空分区、DETACH 空分区、VACUUM FULL）按"layout only"跟随，保存新的分区表。

### 19.4 用例

`PostgresPartitionIntegrationTest`：

1. 两级分区（RANGE 下一层 HASH），`match: "schema.*"` → 目标只有根表；快照、跨分区 UPDATE、直接写分区一致；
2. 新建分区 + VACUUM FULL → 跟随，不暂停；TRUNCATE 新分区 → 暂停 → resync；
3. ATTACH 有数据的表 → 暂停；DETACH 有数据的分区 → 暂停；建空分区再 DETACH → 不暂停；删分区 → 暂停；每次 resync 后一致；
4. TRUNCATE 根表 → 同步，不暂停（修之前停机后续传会误报"分区被 TRUNCATE"）；
5. 停机期间 ATTACH 有数据的表 → 续传前暂停（"after the checkpoint"）；
6. DBA 建的 publication 没设按根表发布 → 拒绝、不改它；无主键分区表 → 拒绝，没进 publication。

### 19.6 目录比流超前时误报"分区被 TRUNCATE"（2026-12-18 修复）

跑全量集成测试时 `PostgresPartitionIntegrationTest` 偶发失败一次：resync 完成、作业刚连上复制流，用例马上 `TRUNCATE` 了根表，
作业报"m_2026_0、m_2026_1、m_2028 被 TRUNCATE"并暂停。原因：连上时（以及续传前、周期比对时）比对的是源库**当前**目录，
那个 TRUNCATE 已经提交、各分区换了 relfilenode，但流还没读到它，按"流里没有 TRUNCATE 根表"判断就成了"单独 TRUNCATE 了分区"。

同样的原因有一个必然出现的情况：**作业停着时 TRUNCATE 了根表，再启动作业，续传前的检查一定误报暂停**，
而那个 TRUNCATE 在检查点之后的流里，本来可以照常同步。补了这个用例，修复前必然失败。

修复：续传前、连上时、周期比对这三处（目录状态比流超前）不判断 relfilenode 的变化（`PgSchemaCheck.STREAM_NOT_READ`），
这种变化和其他结构变化一样写标记消息，流读到标记时再判断：那时之前的根表 TRUNCATE 都已跟随、保存了新的 relfilenode，
不会误报；单独 TRUNCATE 一个分区（流里没有）照样在标记处暂停（报错是 `changed in the WAL stream`）。
ATTACH 有数据、删分区、DETACH 有数据与流读到哪里无关，仍然马上暂停。

### 19.5 限制

见 README 第 9 节"分区表"：pg_repack 等用新事务重写分区会误判为 TRUNCATE；空分区被 TRUNCATE 也暂停；ATTACH 前同一事务里写进那张表的行看不出来；
删分区一律暂停（定期删旧分区的表每次都要 resync）。

## 20. 集群与 DuckLake 目标（第二阶段，2026-12-17）

### 20.1 发现并修复的问题

1. **DuckLake 上 PG 的普通 UPDATE 让作业暂停**（`INSERT found existing rows ... for 43 of 52 inserted keys`）：
   主键没变时 pgoutput 的 UPDATE 不带旧值，`before` 是空的；按主键归并净变化时 `mapRow(before, true)` 把它补成一行全 NULL，
   看上去是"从 NULL 主键改成新主键"，于是按插入记账，删到的行比"应当存在的"多，核对失败。
   MySQL 的 UPDATE 总有整行前镜像，所以 MySQL 第二阶段没碰到。带快照的作业几秒内必然暂停；只做 CDC 的作业只告警，结果是对的。
   修复：`before` 为空就不比主键。
2. **改主键的 UPDATE 丢 TOAST 大字段**：新行沿用旧的 TOAST 指针，pgoutput 把这一列标成"未变化"不下发。
   - 内嵌 DuckDB：先按改主键处理（删旧行、整行插新行），大字段被写成 `NULL`，**静默丢数据**；
   - DuckLake：按新主键做部分更新，找不到行，作业暂停。
   修复：缺列的 UPDATE 先看主键变没变，变了就按旧主键 `UPDATE ... SET 主键 = 新值, 其他下发的列`，未下发的列留在行里。
3. **旧主节点占着复制槽，新主节点接不上**（两节点实测，SIGSTOP 那一轮）：被冻住的旧主节点的 walsender 还在，
   `START_REPLICATION` 报 `replication slot ... is active for PID n`（SQLSTATE 55006），作业直接 `FAILED`。
   PostgreSQL 要等 `wal_sender_timeout`（默认 60 秒）收不到回应才断开它。kill -9 不会这样（进程死了 socket 立即关闭）。
   MySQL 没有这个问题：同一个 `server-id` 的新连接会顶掉旧的。
   修复：55006 时查 `pg_replication_slots.active_pid` 对应的 `pg_stat_activity`：
   - `application_name` 是本作业的（`slackerdb-dbsyncer/<作业名>`）→ `pg_terminate_backend` 后马上重连。同一个账号就有权限，
     旧主节点的写入在湖里已被 fence；
   - 只在本次运行还没连上过（刚接手）、或者占用者是本次运行自己以前的后端（断线后服务端残留）时终止；连上过之后
     遇到本作业的别的连接，多半是新主节点已经接手、自己还没发现降级，这时不抢，按 `reconnect` 等，避免两边来回终止；
   - 别的程序占着 → 不终止，按 `reconnect` 重试，用完后 `FAILED`，错误里有占用者的 PID、`application_name`、地址、连接时间。

4. **DuckLake 上缺列的 UPDATE 逐条执行，写入跟不上源库**（写测试机步骤时本机试跑发现）：源库每秒 100 个事务、
   约 1/11 是只改别的列的 TOAST 行更新，作业的落后一直涨（60 秒负载后落后 130 秒仍在涨）。jstack 看到写入线程一直在
   `updatePartialRow`：每个这样的事件一条 `UPDATE ... WHERE 主键 = ?`，DuckLake 没有索引，每条都扫一遍 20 万行的表。
   修复：这类 UPDATE 也归并成净变化；flush 时在 `DELETE` 之前，按主键一次 JOIN 读出缺的列（值按文本读、BLOB 按字节，
   插入时与其他行一样 `CAST` 回列类型），补进最终行。同一批里链式更新、先改主键再缺列、本批刚插入的行都从批内已知的值补；
   目标里没有旧行时按"应当存在"记账，带快照的作业照样核对失败、暂停。修复后同样的负载落后 0–1 秒，
   一次改 20 万行（溢出到磁盘）15 秒写完。内嵌 DuckDB 目标不变（仍按列 `UPDATE`，有主键索引）。

### 20.2 用例

- `PostgresLakeIntegrationTest`（目标是本地 DuckLake，数据内联开启；`-Ddbsyncer.it.lake.moraineExt=...` 时用 moraine 本地 catalog）：
  1. 进程内换主：有主键表（含超过 TOAST 阈值的 `big` 列）和 `REPLICA IDENTITY FULL` 的无主键表（有重复行），
     工作负载有多语句事务、`ON CONFLICT`、改主键、多行 UPDATE、只改别的列（`big` 不下发）、改 `big`、无主键表按 `ctid` 改一行；
     旧主节点 `demote()`，新主节点续传；逐行比对（`big` 比 md5）、无重复主键、检查点一行；
  2. 目标缺行：有主键表 UPDATE、无主键表 DELETE 都暂停，检查点不动；
  3. 运行期 DDL 在 DuckLake 上跟随：加带默认值的列（2500 行回填）、事务里旧结构写入 + DDL + 新结构写入、`USING` 改类型、
     没有 DML 的整表重写（标记消息）、改列名；换主期间再加一列，新主节点按湖里保存的结构跟随，再删一列。
  DuckLake 与 moraine 各跑通；moraine 又连跑 3 轮，都通过（本地 moraine 构建含 #672/#673 的修复）。
- `PostgresSlotTakeoverIntegrationTest`：用一个 `application_name` 与作业相同、开始复制后不再读的连接占住槽，作业 432 ms 接管、
  同步占用期间的写入，占用连接已被终止；换成 `someone-else` 占着 → 不终止，重试 3 次后 `FAILED`，错误里有它的 PID。
  旧代码立即 `FAILED`（`is active for PID`）。
- 单元测试：`DuckDbWriterLakeTest.postgresEventsWithoutAFullBeforeImage`、`postgresUpdatesWithUnchangedToastColumns`，
  `DuckDbWriterTest.keyChangeKeepsColumnsThatAreMissingFromTheEvent`，修复前都失败。
- 两节点实测：`tools/cluster-poc/dbsyncer-failover`（`SOURCE=postgres`），结果见 20.3。

### 20.3 两节点换主（moraine，本地租约）

`SOURCE=postgres CP=$CP java -cp "$CP" DbsyncerFailover.java $(mktemp -d) 6`：奇数轮 kill -9 主节点，偶数轮 SIGSTOP 9 秒。
表与工作负载同 `PostgresLakeIntegrationTest` 用例 1。

| 运行 | 结果 |
|---|---|
| 修复 3 之前，4 轮 | 第 1 轮 kill -9 后 b 5 秒续传；第 2 轮 SIGSTOP b：a 接手时 `replication slot "sdb_slot_fojob" is active for PID ...`，作业 `FAILED` |
| 修复后，6 轮 | `RESULT PASS`：12244 个源事务，源 959 行（131 行有 TOAST 值）、无主键表 1449 行，逐行一致、无重复主键、检查点一行；kill -9 轮 5–6 秒续传，SIGSTOP 轮新主节点 300 ms 内终止旧主节点的复制连接后续传；恢复后的旧主节点降级时没有去抢槽 |
| 修复后再跑 6 轮 | `RESULT PASS`：12347 个源事务，源 992 行（139 行有 TOAST 值）、无主键表 1416 行 |

### 20.4 未覆盖

- 无主键表在 DuckLake 上仍按 `rowid` 定位一行；moraine 没有 #672 修复时 rowid 会重叠，可能改错行（与 MySQL 相同，见 MySQL 计划 8.8）；
- 跨机器的网络分区（这里只有 SIGSTOP 和 kill -9）。

### 20.3 未查清：源库快速关机偶尔等满 60 秒

写测试机步骤时（2026-12-17）跑全量 PG 集成测试，`PostgresRestartIntegrationTest` 失败一次：第三次重启（`fast`，
紧接在 `immediate` 重启、作业重连后 1.5 秒）时 `pg_ctl -m fast -w stop` 60 秒内没停下来。之后单独连跑 8 次、
再和别的类一起跑 3 次都通过（合计 11 次失败 1 次）。

- 这个用例的目标是内嵌 DuckDB，20.1 第 4 条的改动走不到；第 16 节的空闲确认（keepalive 推进接收位置后写一个只含位点的
  检查点再确认）已经在；
- 日志里作业在关机期间一直是 `STREAMING`，没有 `cannot advance the idle position`；20:10:58 的 `schema check failed:
  shutting down` 只是作业启动 60 秒后的第一次结构比对；
- 当时 PG 的服务端日志随临时目录删掉了。现在 `PgLocalCluster` 打开了 `log_replication_commands`、带进程类型和
  `application_name` 的日志前缀，结束时把日志留在 `dbsyncer/target/pg-local-logs/`，再出现时能看到 walsender 在等什么。

对用户的影响：作业连着时源库 `pg_ctl stop -m fast` 偶尔要等到 `wal_sender_timeout`（默认 60 秒）才停下，数据不受影响
（检查点不越过已写入的事务）。测试机步骤 B4 会记下重启用时。

**2026-12-18 继续排查，仍未复现**：

| 方式 | 快速关机次数 | 卡住 |
|---|---|---|
| 单独连跑这个用例 10 次 | 20 | 0 |
| 专门的复现用例：同一个实例上快速、崩溃重启交替 25 轮，持续写入，快速关机 20 秒没停下就打出作业内部状态 | 50 | 0 |
| 同上，12 个核全部占满 | 50 | 0 |
| 全量 PG 集成测试 6 轮，PG 日志 `debug2`，这个用例卡住就打出作业状态、保存日志 | 12 | 0 |

对照源码（PG 18 `walsender.c`、pgjdbc 42.7.2 `V3PGReplicationStream`）确认的事实：

- 逻辑 walsender 收到关机信号后，要等客户端回报的 flush **等于**它已发送的位置（`sentPtr == flush`，不是大于等于）才退出；
  回复里的位置不做校验，直接记下；客户端一直在回复时 `wal_sender_timeout` 不会触发；
- pgjdbc 只在"显式确认过的位置不早于最后一条数据消息的起点"时，才在 keepalive 里把 flush 推到服务器位置；否则靠作业的
  空闲确认（第 16 节）推到 keepalive 的位置。逻辑复制的数据消息里，起点和 `walEnd` 都是同一个 LSN；
- 那一次的日志：关机期间作业没有记过断线，20:11:14 收到停止后读线程 4 毫秒内退出；`close()` 再停 PG 时 PID 文件已经没了。

两种解释都和现象吻合，代码里都没找到能走到那里的路径：(a) 客户端一直回报一个不等于 `sentPtr` 的位置；
(b) 读线程在某处等了一分钟没读流，walsender 按 `wal_sender_timeout` 退出（恰好和 `pg_ctl` 的 60 秒同时）。
`PgLocalCluster` 留下了排查手段：`-Ddbsyncer.it.pg.extraConf='log_min_messages = debug2'` 时日志里有客户端的每次回复，
结束时日志留在 `target/pg-local-logs/`。再出现时看卡住期间有没有 `write ... flush ...` 回复行：有，是 (a)，比较回复的 flush
和关机检查点的位置；没有，是 (b)，同时 `jstack` 作业进程看读线程停在哪里。

排查过程中顺带发现并修了一个分区表的误报（19.6 节）。

## 21. dbdesk 数据同步页（第三阶段，2026-12-17）

### 21.1 改动

页面本来就与源库无关（`/dbsyncer/*` 接口）。PG 作业上按 MySQL 写的文案改掉：

- 作业表的列名"检查点（GTID / 位点）"改为"检查点"（PG 显示 LSN，如 `5/C4748E30`）；
- 详情里"GTID 集合""失败的 DDL"只对 MySQL 作业显示（PG 的流里没有 DDL 语句，结构变化的原因在"最近错误"里）；
- 重新同步的确认说明按源库类型补一句：MySQL 短暂持有 FTWRL；PostgreSQL 临时多建一个复制槽导出快照，
  要等此刻正在运行的事务结束，快照期间多占一个复制槽和一个 walsender。

### 21.2 浏览器验收

环境：本机两节点 moraine 集群（同 `tools/cluster-poc/dbsyncer-failover` 的节点配置），作业 `pgdesk` 同步
`desk_pg.*`：有主键表 `orders`（200 行，每 10 行有一个超过 TOAST 阈值的 `note`）和无主键表 `events`；源库每 0.3 秒一个小事务
（INSERT、UPDATE、DELETE）。dbdesk 独立 jar 连各节点。

| 用例 | 结果 |
|---|---|
| `DbSyncerViewTest#primaryRunsAndControlsTheJob`：主节点上停止→启动→详情（表、运行历史、LSN 检查点，没有 GTID/失败的 DDL 行）→停止→resync 取消/确认（说明是 PG 的）→校验配置 | 通过 |
| `#memberShowsWhereTheSyncRuns`：成员上显示主节点、隐藏作业表 | 通过 |
| `#pausedJobShowsItsReasonAndResyncs`（新增，`-Ddbdesk.dbsyncer.pauseCommand`）：源表 `events` 改名 → 表格"已暂停"，详情的最近错误写明改名与 resync；页面上重新同步后恢复增量同步 | 通过 |
| `#memberPageFollowsAPrimaryChange`：页面开在成员上，kill -9 主节点 | 通过：页面切到主节点视图，作业续传到增量同步中 |
| 旧主节点作为成员拉起、角色互换后再跑主节点与成员用例 | 通过 |
| 两次换主、一次 resync 后源库与目标比对（行数、`sum(id)`、`sum(amount)`、整表 md5，含 `note` 的 md5） | 一致 |
| dbdesk 全部单元测试（i18n 键一致、无硬编码中文等） | 217 个，0 失败（101 个浏览器用例无环境时跳过） |

运行方式见 `DbSyncerViewTest` 类注释；本轮另加
`-Ddbdesk.dbsyncer.pauseCommand="psql ... -c 'ALTER TABLE desk_pg.events RENAME TO events2'" -Ddbdesk.dbsyncer.pauseText=renamed`。

