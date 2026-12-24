# slackerdb-dbsyncer

`slackerdb-dbsyncer` 是内置于 dbserver 的 CDC 数据同步模块：

- **源**：PostgreSQL 逻辑复制（WAL / `pgoutput`）或 MySQL ROW binlog；
- **目标**：当前实例的**实例库**：单机是内嵌 DuckDB，moraine 集群是 DuckLake（见第 10 节）；
- **方式**：先做存量快照，再持续应用 `INSERT / UPDATE / DELETE`；
- **配置**：一份 YAML 描述同步要求与逻辑；
- **控制**：`/dbsyncer/*` HTTP API 启动、停止、查看状态、热加载、重同步；dbdesk 的"数据同步"页面提供同样的操作（见第 11 节）。

完整示例见 [dbserver/conf/dbsyncer.example.yml](../dbserver/conf/dbsyncer.example.yml)。

---

## 1. 能力与边界

### 支持

- PostgreSQL 18（必须是 18，在 18.7 上验证）：publication / slot 自动维护（也可用 DBA 预建的 publication，同步账号只读），快照 + WAL 增量，LSN 检查点；
- MySQL 8.4 系列（只支持 8.4，在 8.4.13 上验证）：ROW binlog，快照 + binlog 增量；源库开了 GTID 时按 GTID 集合续传，
  否则按 `(file, position)`（见 6.1）；
- 表/列映射：include/exclude、目标表名、列裁剪、列改名、常量列、类型覆盖、主键覆盖；
- DML：INSERT 一律 append；有主键的 UPDATE/DELETE 按主键执行；无主键表（MySQL、PostgreSQL）按前镜像定位一行执行；
  源表没有主键时可以用 `tables.include[].primaryKey` 指定业务主键，此时 UPDATE/DELETE 照常生效；
- DDL：MySQL 随 binlog 自动应用 DDL；PG 的流里没有 DDL，发现源表结构变化（运行期或停机期间）后自动改目标表，
  并按主键从源库回填值可能被 DDL 改写的列；跟随不了的变化（改表名、删表、主键变化等）暂停，需要 resync（见 8.2）；
- 断点续传：检查点与目标数据同事务提交；PG 的检查点取事务结束 LSN（重启不会重放刚提交的事务）；
- resync：整作业粒度（清检查点、`DROP/CREATE` 全部目标表、全量快照）；不支持只重灌某张表（见 4.1）；
- 可观测：状态、位点、lag、行数、最近错误、最后失败 DDL；
- 热加载：`reload` 处理新增作业、更新当前未运行的作业；
- moraine 集群：只在主节点运行，换主后新主节点从检查点续传；目标写入不依赖主键约束（见第 10 节）。

### 不支持

- MySQL 8.0 及更早版本、9.x；
- PostgreSQL 18 以外的版本（17 及更早、19）；
- 集群的直连模式（元数据服务允许多个写者，没有主节点）：dbsyncer 会在每个节点上运行，同一份 binlog 被重复消费；
- 目标表的其他写入者：dbsyncer 必须是它的目标表的唯一写入者（外部改动会与增量冲突，DuckLake 上会让核对失败、作业暂停）；

## 2. 启用

前提：管理端口已启用（`port_x >= 0`），实例可写。

`dbserver.conf`：

```properties
plugin-dbsyncer.config=conf/dbsyncer.example.yml

# 可选
plugin-dbsyncer.autoStart=false
plugin-dbsyncer.maxJobs=16
plugin-dbsyncer.stopTimeoutMs=10000
plugin-dbsyncer.queryTimeoutMs=600000
```

### 2.1 `dbserver.conf` 配置项

| 键                                | 类型     | 默认       | 说明                                                           |
|----------------------------------|--------|----------|--------------------------------------------------------------|
| `plugin-dbsyncer.config`         | string | 无        | YAML 路径，相对 dbserver 工作目录或绝对路径；不配置则不启用模块                      |
| `plugin-dbsyncer.autoStart`      | bool   | `false`  | 模块启动时是否自动拉起 `autoStart=true` 的作业                             |
| `plugin-dbsyncer.maxJobs`        | int    | `16`     | 同时运行的作业数上限（1..1024）                                          |
| `plugin-dbsyncer.stopTimeoutMs`  | long   | `10000`  | 停止**全部**作业的总超时（毫秒，1000..3600000）                             |
| `plugin-dbsyncer.queryTimeoutMs` | long   | `600000` | 目标 DuckDB 单条语句上限（毫秒，`0` = 不限）；通过会话变量 `max_execution_time` 生效 |

未在上面列出的 `plugin-dbsyncer.*` 键会被当作配置错误（避免 `autoStart` 拼错后静默不生效）。
所有属性在读取 YAML、建状态表之前校验，非法配置不会留下副作用。

---

## 3. YAML 最小示例

```yaml
version: 1

connections:
  pg_app:
    type: postgres
    url: jdbc:postgresql://127.0.0.1:5432/appdb
    username: app_user
    password: change_me

targets:
  duck:
    schema: sync          # 目标Schema

jobs:
  - name: pg_orders
    source: pg_app
    target: duck
    mode: snapshot+cdc    # snapshot+cdc | snapshot | cdc
    autoStart: false
    replication:
      publication: sdb_pub_pg_orders
      slot: sdb_slot_pg_orders
    tables:
      include:
        - match: "public.orders"          # 精确；也支持 glob 或正则
          target: "orders"
          primaryKey: [id]
        - match: "public.orders{.*}"      # 动态表：orders_2026、orders_eu ...
          target: "orders{$1}"            # 分别写入 orders_2026、orders_eu ...
          primaryKey: [id]
          columns:
            exclude: [internal_note]
            rename:
              order_no: order_number
```

### 3.1 顶层结构

| 键             | 类型     | 必填 | 说明                                  |
|---------------|--------|----|-------------------------------------|
| `version`     | int    | 否  | 当前只支持 `1`                           |
| `defaults`    | object | 否  | 全局默认值（批、重连、快照等）                     |
| `connections` | map    | 是  | 源连接，key 为连接名；作业通过 `source` 引用       |
| `targets`     | map    | 是  | 目标预设，key 为目标名；作业通过 `target` 引用；至少一个 |
| `jobs`        | list   | 是  | 同步作业列表；至少一个                         |

### 3.2 `defaults`

| 键                         | 类型   | 默认         | 说明                                                  |
|---------------------------|------|------------|-----------------------------------------------------|
| `batch.maxRows`           | int  | `2000`     | 单个 SQL 块最多行数；所有块仍在同一目标事务内，不会中间提交                    |
| `batch.flushIntervalMs`   | long | `10000`    | 跨多个源事务攒批窗口；到点后统一提交并推进到最后一个事务位点                      |
| `batch.maxBufferedEvents` | int  | `100000`   | 缓冲事件上限；达到上限立即 flush，避免高吞吐时内存无限增长                    |
| `batch.maxBufferedBytes`  | long | `67108864` | 缓冲字节上限（按行值估算）；达到上限立即 flush。单个源事务（MySQL、PostgreSQL）超过它时溢出到临时文件（`java.io.tmpdir`），整体仍在一个目标事务里提交，见第 6 节 |
| `batch.maxAttempts`       | int  | `3`        | 单批写入失败后的最大尝试次数；用尽即暂停作业（不推进检查点）                      |
| `batch.retryIntervalMs`   | long | `1000`     | 两次尝试之间的间隔                                           |
| `reconnect.maxAttempts`   | int  | `10`       | 源库断线连续重连次数                                          |
| `reconnect.intervalMs`    | long | `3000`     | 重连间隔                                                |
| `snapshot.mode`           | enum | `replace`  | `replace` 清空重灌 / `append` 追加 / `skipIfExists` 非空则跳过 |
| `snapshot.fetchSize`      | int  | `10000`    | 快照 JDBC fetch size，同时也是每次提交的行数（越大提交次数越少、越占内存）       |
| `snapshot.lockWaitTimeoutSeconds` | int | `10` | MySQL：`FLUSH TABLES WITH READ LOCK` 最多等多久（会话 `lock_wait_timeout`） |
| `snapshot.longQueryGuardSeconds`  | int | `10` | MySQL：源库上有运行超过这么久的语句时先不加锁（`0` 不检查；需要 `PROCESS` 权限） |
| `snapshot.lockAttempts`           | int | `5`  | MySQL：加锁尝试次数，间隔 5 秒；用尽后作业 FAILED 并给出原因 |

### 3.3 `connections.<name>`

| 键             | 类型     | 必填 | 说明                                                               |
|---------------|--------|----|------------------------------------------------------------------|
| `type`        | enum   | 是  | `postgres`/`postgresql` 或 `mysql`                                |
| `url`         | string | 是  | JDBC URL；MySQL 建议带 `useCursorFetch=true&useServerPrepStmts=true` |
| `username`    | string | 是  | 源库账号                                                             |
| `password`    | string | 否  | 源库密码                                                             |
| `properties`  | map    | 否  | 额外 JDBC 属性，值为字符串                                                 |
| `replication` | object | 否  | 仅 PostgreSQL，见下表                                                 |

* MySQL 要求 `binlog_row_image=FULL`。
* `resync` 快照会执行 `FLUSH TABLES WITH READ LOCK` 来对齐"一致性快照点"和"binlog 位点"，
因此同步账号**必须**有 `RELOAD` 权限（README 第 9 节的授权已包含）。
锁只在"开一致性快照 + 读位点"期间持有（毫秒级），但**等锁**期间源库这些表的写入会被堵住，
而且 FTWRL 要等正在执行的语句结束——即使它超时放弃，新写入也要等那条长语句结束。所以加锁前先检查源库上
有没有运行超过 `snapshot.longQueryGuardSeconds` 的语句，有就推迟（日志与最终错误里列出这些语句）；
加锁本身用 `snapshot.lockWaitTimeoutSeconds` 限时。检查需要 `PROCESS` 权限，没有时只告警、只靠超时。
* PostgreSQL 的 `resync` 快照用一个临时复制槽导出的快照读表，增量从这个槽的一致点开始，两者严格对齐。
因此 resync 期间多占一个复制槽和一个 walsender（`max_replication_slots`、`max_wal_senders` 各要多留 1 个，
临时槽名是作业槽名加 `_snap`，连接断开即自动删除）；建槽时要**等当时正在运行的事务结束**，
源库上有长事务时快照会一直等到它提交或回滚（日志里有 `creating temporary slot ... waits for transactions`）。
* `binlog_transaction_compression` 必须为 `OFF`、`binlog_row_value_options` 必须为空，否则作业会在启动时直接报错。
* 源端配置了 `--binlog-do-db` / `--binlog-ignore-db` 时，被同步的库必须在允许范围内，否则启动直接报错
（而不是"连上但永远收不到事件"）。
* JDBC URL 建议带 `useCursorFetch=true`：没有它时驱动会把整个结果集读进内存，大表快照可能 OOM（模块只告警）。
* 同一个连接上不能有两个作业落到同一个 publication / 复制槽（派生名会归一化大小写和标点，
`a-b` 与 `a_b` 会撞名），配置校验阶段直接拒绝。

`replication`（PostgreSQL）：

| 键                   | 默认         | 说明                                 |
|---------------------|------------|------------------------------------|
| `publication`       | 按作业名派生     | publication 名，`[a-z0-9_]{1,63}`    |
| `slot`              | 按作业名派生     | 复制槽名，`[a-z0-9_]{1,63}`             |
| `statusIntervalMs`  | `10000`    | LSN 反馈/状态刷新间隔                      |
| `schemaCheckIntervalMs` | `60000` | 多久比对一次源表结构，发现没有 DML 的表的结构变化（见 8.2），`0` 关闭 |
| `failover`          | `true`     | 复制槽设 `failover`，备库开了 `sync_replication_slots` 时同步到备库，主备切换后可续传（见 6.2） |

### 3.4 `targets.<name>`

| 键                  | 类型     | 必填    | 默认             | 说明                                                         |
|--------------------|--------|-------|----------------|------------------------------------------------------------|
| `schema`           | string | **是** | —              | 目标 schema                                                  |

DML 固定（单机内嵌 DuckDB）：INSERT 一律 append（`INSERT INTO`，不做主键冲突检查）；有主键的 UPDATE 使用
`INSERT OR REPLACE INTO`；DELETE 按主键 `DELETE FROM`。目标是 DuckLake 时写法不同，见第 10 节。

无主键表：UPDATE/DELETE 按前镜像的全部列匹配（MySQL 由 `binlog_row_image=FULL`、PostgreSQL 由 `REPLICA IDENTITY FULL` 保证前镜像是整行），
用 `rowid` 只改**一行**——与源库一致（两行完全相同时源库删一行，binlog 里也只有一个事件）。
每个事件都要扫一遍目标表，大表上大量 UPDATE/DELETE 会慢，建议给表加主键或配置 `primaryKey`。
找不到匹配行时 DELETE 告警、UPDATE 补插新行。
PostgreSQL：作业启动时给无主键表设 `REPLICA IDENTITY FULL`（TOAST 大字段也在前镜像里）；运行期被改成别的设置
（如 `USING INDEX`）后，WAL 里的 UPDATE/DELETE 不再带整行旧值，作业**暂停**并提示改回 FULL 后 resync，不会跳过。

写入失败语义：整批目标事务回滚后按 `batch.maxAttempts` 重试同一批（失败不提交，重试安全）；
重试用尽则**不推进检查点**、清空内存缓冲并暂停作业（`PAUSED`）。修复后重新 `start` 会从上一个成功提交的
检查点重放，**不会丢数据**；`lastError` 里能看到失败批次与原因。

UPDATE 里带有"未下发列"（PostgreSQL 未变化的 TOAST 值）时改为只更新事件里的列，
不会把目标表里未随事件下发的列写成 `NULL`；目标行不存在时按可用列补插一行。
改主键的 UPDATE 也会缺这些列（新行沿用旧的 TOAST 指针）：按旧主键找到行，连主键一起改，未下发的列从旧行带过来。

### 3.5 `jobs[]`

| 键             | 类型     | 必填   | 默认             | 说明                                                     |
|---------------|--------|------|----------------|--------------------------------------------------------|
| `name`        | string | 是    | —              | 唯一；`[A-Za-z0-9_-]{1,64}`；用于 API 路径、slot 默认名、线程名        |
| `description` | string | 否    | 空              | 展示用                                                    |
| `source`      | string | 是    | —              | 引用 `connections` 的 key                                 |
| `target`      | string | 是    | —              | 引用 `targets` 的 key；一个作业只能一个                            |
| `mode`        | enum   | 否    | `snapshot+cdc` | `snapshot+cdc` / `snapshot` / `cdc`；`cdc` 不做快照、也不重建目标表 |
| `autoStart`   | bool   | 否    | `false`        | 模块启动时自动拉起；仍受 `plugin-dbsyncer.autoStart` 总开关约束         |
| `appendOnly`  | bool   | 否    | `false`        | 声明源表只有 INSERT：DuckLake 上增量 INSERT 直接追加，不按主键归并、不先 DELETE；来了 UPDATE/DELETE 时整批回滚、作业暂停 |
| `replication` | object | PG 否 | 继承连接           | 覆盖 `publication`/`slot`/`statusIntervalMs`             |
| `tables`      | object | 是    | —              | 表匹配、目标映射、列规则                                           |
| `snapshot`    | object | 否    | 继承 defaults    | 快照参数覆盖                                                 |

### 3.6 `tables` 与 `columns`

| 键                             | 说明                                                                          |
|-------------------------------|-----------------------------------------------------------------------------|
| `tables.include[]`            | 有序规则；`match` 支持精确、glob（`*`/`?`）、内联正则 `schema.table{.*}`、完整正则 `/^...$/`；命中即用 |
| `tables.include[].target`     | 目标表名模板：`{table}`、`{$1}`/`${1}`/`$1`；默认 `{table}`                            |
| `tables.include[].primaryKey` | 覆盖源主键（列名列表）；不写则用源库主键                                                        |
| `tables.include[].columns`    | 列规则，见下表                                                                     |
| `tables.exclude[]`            | 排除模式，优先于 include；与 `match` 使用同一套语法（`*`/`?`/`{}`/`/.../`）                    |
| `tables.caseSensitive`        | 默认 `false`；PG 存在大小写混用表名时设 `true`                                            |

`columns`：

| 键           | 说明                                            |
|-------------|-----------------------------------------------|
| `include`   | 只同步这些源列（保留源列顺序）                               |
| `exclude`   | 排除列；与 include 同时出现时先 include 再 exclude；不能排除主键 |
| `rename`    | 源列名 → 目标列名                                    |
| `constants` | 目标列名 → 常量值（只写目标，不回源）                          |
| `types`     | 目标列名 → DuckDB 类型覆盖；key 用改名后的目标列名              |

### 3.7 继承与优先级

- `snapshot`：作业级覆盖 `defaults`；
- `replication`：连接级给默认值，作业级只覆盖显式出现的键；
- `batch` 只有全局 `defaults.batch`，作业级没有 batch 覆盖；
- 目标配置只写在 `targets.<name>`，没有全局 `defaults.target`。

---

## 4. API

Base：`http://<host>:<port_x>/dbsyncer`

| 方法   | 路径                   | 参数                                       | 说明                                                                 |
|------|----------------------|------------------------------------------|--------------------------------------------------------------------|
| GET  | `/status`            | 无                                        | 模块状态、配置路径/哈希、作业数；本节点没有运行 dbsyncer 时也应答，见下文 |
| GET  | `/jobs`              | 无                                        | 作业列表                                                               |
| GET  | `/jobs/{name}`       | 路径 `name`                                | 作业详情：状态、位点、lag、计数、表状态、lastError、lastFailedDdl                      |
| GET  | `/jobs/{name}/runs`  | 路径 `name`；query 可选 `limit`（默认 20，1..200） | 最近运行历史（`v$dbsync_run`，新到旧）                                         |
| POST | `/jobs/{name}/start` | 路径 `name`；body 可选 `resync`               | **异步启动**，立即返回 `202`；`resync` 默认 `false`                            |
| POST | `/jobs/{name}/stop`  | 路径 `name`；body 可选 `wait`、`timeoutMs`     | 停止（幂等）                                                             |
| POST | `/validate`          | body 可选 `content`                        | 校验 YAML；不传 `content` 则校验配置文件；合法 `200` / 非法 `400`（body 带结构化 errors） |
| POST | `/reload`            | 无                                        | 从磁盘热加载：仅新增/更新未运行作业；运行中作业跳过并日志提示                                    |

参数说明：

- 路径 `{name}`：作业名，必填；不存在返回 `404`。
- `start`：**不等待、无 `timeoutMs`**，固定异步；返回 `202 Accepted`。
  - `body` 可省略，或传 `{"resync":true}`。
  - `resync=false`：首次启动或缺少检查点时自动执行 resync；已有检查点则续传。
  - `resync=true`：删除并重建所有目标表，重新拉取全量快照，再进入增量同步。
  - resync 失败后检查点保持为空，下次 `start` 会自动重新 resync。
  - 运行中的作业再次传 `resync=true` 返回 `409`。
- `stop`：`body` 可省略。`wait` 默认 `true`；`timeoutMs` 默认 `10000`，最小 `1000`。
- `validate`：`content` 为 YAML 文本；为空时读取当前配置文件。
- `reload`：不需要请求体。

`/status` 是唯一在 dbsyncer 未启用时仍存在的接口（其余 `/dbsyncer/*` 返回 404）：

```json
{"retCode":0,"retMsg":"OK","data":{"enabled":false,"contractVersion":1,
 "reason":"cluster member; dbsyncer runs on the primary node"}}
```

`reason` 的取值：`cluster member; dbsyncer runs on the primary node`（集群成员）、
`read-only instance (access_mode=READ_ONLY)`、`plugin-dbsyncer.config is not configured`。
管理口关闭（`port_x=-1`）时没有任何接口。启用时 `data.enabled` 为 `true`。

作业详情中的 `lastError` 是最近一次失败原因，`lastFailedDdl` 是最近一次 DDL 应用失败的 SQL 文本。
`startedAt` / `stoppedAt` 是本次运行的时间（未运行过为 `null`），`uptimeSeconds` 在运行结束后冻结、不再增长。

`/jobs` 与 `/jobs/{name}` 会访问源库取样 lag，因此**串行执行**：同一时刻只处理一个状态查询，
同时到达的请求最多等待 5 秒，仍排不上返回 `503`（避免轮询把源库连接数打满）。

`lag`（运行中才有）：

| 字段        | 说明 |
|-----------|----|
| `bytes`   | 检查点与源库当前位点的差。PG 为 WAL 字节；MySQL 只在同一个 binlog 文件内可算，跨文件时省略 |
| `seconds` | `STREAMING` 时：最早一个尚未写入目标的事务在源库提交至今的秒数；目标已包含读到的全部事务、且读取端已追平时为 `0`。提交时间：MySQL 取自 binlog（GTID 事件的 original commit timestamp，经从库复制时也是最初写入的时间）；PostgreSQL 取自 pgoutput 的 Begin 消息。追平：MySQL 看 binlog 心跳（周期 5 秒）；PostgreSQL 看 walsender 等新 WAL 时发的 keepalive，源库完全空闲时再查本作业 walsender 的 `pg_stat_replication.sent_lsn` 是否已到当前 WAL（同一账号能看到自己的 walsender；看不到时只靠 keepalive，空闲时可能要十几秒才回到 0）。与 dbserver 本机时钟相减，两边时钟不同步会有偏差。数值包含攒批等待（`batch.flushIntervalMs`） |

### 4.1 resync

`resync` 提供整作业粒度：`POST /jobs/{name}/start {"resync":true}`，或首次启动、缺少检查点、
有表状态缺失（新增表、快照中途崩溃）、目标表被删除时自动触发。行为是：
清检查点 → `DROP/CREATE` 该作业全部目标表 → 全量快照 → 进入增量同步。

- 作业新增/删除表（`reload` 后重启）；
- 某张表快照未完成（进程崩溃、写入失败、`stop` 中断）；
- 目标表被外部删除或结构不一致（含 MySQL 停机期间的 DDL）；
- PostgreSQL 源表有跟随不了的结构变化（作业因此暂停，见 8.2）；
- 需要重建某张大表或换 `snapshot.mode`。

失败与中断：resync 失败时检查点保持为空，下次 `start` 会自动重新 resync（先 DROP/CREATE，
不会残留半张表）；进程崩溃同理，重启时 `recoverInterruptedJobs()` 把作业标 `FAILED`，再次 `start` 重来。
检查点早于 binlog/WAL 保留期时只能整作业 resync；`mode: cdc` 没有快照，需要快照请改配置后整作业重建。

示例：

```bash
BASE=http://127.0.0.1:8080/dbsyncer

# 重建某个作业的全部目标表
curl -s -X POST $BASE/jobs/pg_orders/start -H 'Content-Type: application/json' -d '{"resync":true}'
```

其它调用示例：

```bash
BASE=http://127.0.0.1:8080/dbsyncer

curl -s $BASE/jobs
curl -s -X POST $BASE/jobs/pg_orders/start -H 'Content-Type: application/json' -d '{"resync":true}'
curl -s -X POST $BASE/jobs/pg_orders/stop  -H 'Content-Type: application/json' -d '{"wait":true}'
```

响应统一为：

```json
{"retCode":0,"retMsg":"OK","data":{}}
```

状态码：`200` 成功、`202` 过渡中、`400` 参数/配置非法、`404` 作业不存在、`409` 状态冲突、
`500` 内部/源/目标错误、`503` 停机中或状态查询排队超时。

---

## 5. 作业状态

```text
STOPPED → STARTING → SNAPSHOT → STREAMING → STOPPING → STOPPED
                              ↘ PAUSED / FAILED
snapshot-only: SNAPSHOT → COMPLETED
```

- `start` 对运行中作业幂等；`STOPPING` 时返回 409；
- 停止时先停读、停止攒批线程，再 flush 缓冲并关闭连接；
- 源库断开按 `defaults.reconnect` 重连，状态保持 `STREAMING`；连续失败后 `FAILED`。PostgreSQL 按 SQLSTATE 判断能否重连（连接异常 `08xxx`、源库关闭/重启中 `57P01`/`57P02`/`57P03`、连接数满 `53300`），不依赖消息语言；槽不存在或已失效不重连，直接 `FAILED` 并提示 resync；
- DML 批次失败：整批回滚 → 按 `batch.maxAttempts` 重试 → 仍失败则**不推进检查点**、清空缓冲、`PAUSED`；
- 目标语句卡住：DuckDB `max_execution_time`（`plugin-dbsyncer.queryTimeoutMs`）会中断它，
  这次写入按失败处理（重试 / 暂停），不会把作业线程永久挂住。

---

## 6. 检查点与一致性

- 检查点表位于 `"<实例库>".sysaux.v$dbsync_*`，**与目标数据同库**；
- 增量事件先按 `defaults.batch.flushIntervalMs`（默认 10 秒）攒批，跨多个源事务统一提交；检查点推进到该批最后一个事务位点；
- 增量批的所有 SQL 块与检查点写在同一个 DuckDB 事务里，**中间块不提交**；任一块失败会整批回滚；
- 回滚后按 `batch.maxAttempts` 重试；重试用尽则暂停并且**检查点停在上一个成功批次**（不跳位点、不丢数据）；
- 大事务按 `defaults.batch.maxRows` 拆成多个 SQL 块，仅用于控制单条语句大小，不会产生中间提交或半个事务；
- 快照失败只重做未完成的表；快照起点写进检查点，重启不会重新取当前位点。
- 源库上与本作业无关的事务也会推进检查点（随定时 flush 写一次只含位点的检查点；PG 同时 ACK 复制槽）：
  同步的表长期不变时，重启不需要重放大量无关日志，也不会因为检查点早于 binlog/WAL 保留期而被迫 resync；
- 单个源事务（MySQL、PostgreSQL）的变更超过 `batch.maxBufferedBytes` 时溢出到临时文件，写入目标时按 `batch.maxRows`
  分块读回，仍在**一个**目标事务里与检查点一起提交；内存只与块大小有关。作业状态 `metrics.spilledTransactions`
  是本次运行溢出过的事务数。临时文件在 `java.io.tmpdir`，大小约为事务行数据的数倍，注意磁盘空间；
  停作业、断线重连时未写完的事务的临时文件会删除，重启后从检查点重放整个事务。
  PostgreSQL 实测：单事务 100 万行 INSERT、100 万行 UPDATE，JVM 堆限制 384 MB 下正常同步（改动前同样条件 OutOfMemoryError）；
- 检查点是"已应用到的结束位置"：PG 用事务结束 LSN（不是 commit LSN），MySQL 用事件的
  `next position`。这样重启从检查点继续时**不会重放刚提交的事务**（INSERT 是 append，重放会撞主键）。
- 任何需要快照的情形（显式 resync、无检查点、有表状态缺失、目标表被删）都走**整作业重建**；
  不做逐表补快照（会与重放重叠）。

### 6.1 MySQL：GTID 与 file/position

源库 `gtid_mode=ON` 时，检查点除了 `binlog_file`/`binlog_pos`，还记录**已应用的 GTID 集合**
（`gtid_set`，与 `@@gtid_executed` 同格式）和源库的 `server_uuid`，续传按 GTID 集合定位：

- **主从切换**：把作业的 `url` 改到新主库（或任一开了 GTID 的从库），停止后重新 `start`（不需要 resync）
  即可从断点接上，不丢不重。新源库必须已经包含检查点里的全部事务，否则启动时报错
  （"the checkpoint contains transactions this source does not have"）；
- **binlog 已清理**：检查点之后的事务已不在源库（`gtid_purged` 不在已应用集合内）时，启动直接 FAILED，
  提示 `resync=true`，不会连上后才报 1236，也不会跳过数据；
- `GET /jobs/{name}` 的 `checkpoint` 里有 `gtidSet` 与 `serverUuid`。

源库未开 GTID 时按 `binlog_file`/`binlog_pos` 续传，这个位点**只对写它的那台源库有效**：
`server_uuid` 变了（换了实例、主从切换）或检查点所在的 binlog 文件已被清理时，启动直接 FAILED 并要求 resync。

升级：0.2.2 及更早版本写的检查点没有 GTID 集合，升级后继续按 file/position 续传（启动日志会提示）；
想切到 GTID 续传，做一次 `resync=true`。源库从 GTID 改回 `OFF` 时自动退回 file/position。

### 6.2 PostgreSQL：主备切换（failover 槽）

逻辑复制槽只在主库上。PG 17 起槽可以设 `failover`，由物理备库的槽同步进程复制过去；提升这个备库后，新主库上有同一个槽，
作业不需要 resync，按检查点续传。模块建槽时默认设 `failover`（`replication.failover: false` 关闭），已有的槽启动时按配置改过来。

备库与主库需要的配置：

```ini
# 备库
sync_replication_slots = on
hot_standby_feedback = on
primary_slot_name = 'standby1'          # 备库用物理槽连主库
primary_conninfo = '... dbname=postgres' # 必须带 dbname

# 主库（强烈建议）
synchronized_standby_slots = 'standby1'
```

`synchronized_standby_slots` 让作业只收到备库已经收到的 WAL：不设时，作业可能已经把一个事务写进目标，而这个事务还没到备库，
切换后新主库上没有它，目标比源库多。

连接串写多个主机并要求主库，切换后重连自动落到新主库：

```text
jdbc:postgresql://pg1:5432,pg2:5432/app?targetServerType=primary
```

`reconnect.maxAttempts × reconnect.intervalMs` 要大于切换所需时间。检查备库上的槽是否已同步：
`SELECT slot_name, synced, confirmed_flush_lsn FROM pg_replication_slots;`（备库上执行，`synced = t`）。

- 备库上的槽落后于作业的检查点是正常的（同步有间隔）：续传从检查点开始，切换前已写进目标的事务不会重复；
- 槽不是 failover 槽、或切换前还没同步到备库时，新主库上没有这个槽，作业 `FAILED`，错误说明原因并提示 `resync=true`；
- 源库空闲时作业也会按 `statusIntervalMs`（至少 1 秒）确认 keepalive 推进的位置（写一个只含位点的检查点）。
  否则主库 `pg_ctl stop -m fast` 要等 walsender 确认关机检查点，会卡到 `wal_sender_timeout`（默认 60 秒）。

本机一主一备的切换由 `PostgresFailoverIntegrationTest` 覆盖（需要 `-Ddbsyncer.it.pg.bin=<PG 18 bin 目录>`，测试自己 initdb）。

---

## 7. 类型映射

目标表类型由 `TypeMapper` 从源库元数据推导，只输出受控的 DuckDB 类型，不会把源库原始类型字符串直接拼进 DDL。

优先级：`tables.include[].columns.types`（按目标列名覆盖） > `TypeMapper` 默认映射 > JDBC 类型兜底。

### 7.1 PostgreSQL → DuckDB

| PostgreSQL 类型                                   | DuckDB 类型                  | 说明                    |
|-------------------------------------------------|----------------------------|-----------------------|
| `bool`                                          | `BOOLEAN`                  |                       |
| `int2` / `smallint`                             | `SMALLINT`                 |                       |
| `int4` / `integer` / `serial`                   | `INTEGER`                  |                       |
| `int8` / `bigint` / `bigserial`                 | `BIGINT`                   |                       |
| `numeric(p,s)` / `decimal(p,s)`，`p ≤ 38`        | `DECIMAL(p,s)`             |                       |
| `numeric(p,s)`，`p > 38`                          | `VARCHAR`                  | 精确文本（与 MySQL 相同）；`NaN`/`Infinity` 放不进 DECIMAL，写入报错、作业暂停 |
| `numeric` / `decimal`（无精度）                      | `DECIMAL(38,9)`            | 避免默认精度丢小数             |
| `float4` / `real`                               | `FLOAT`                    |                       |
| `float8` / `double precision`                   | `DOUBLE`                   |                       |
| `money`                                         | `DECIMAL(19,2)`            | 按数值同步，与 `lc_monetary` 的货币符号、分隔符无关 |
| `char` / `varchar` / `text` / `bpchar` / `name` | `VARCHAR`                  | 不保留长度                 |
| `bytea`                                         | `BLOB`                     |                       |
| `date`                                          | `DATE`                     | `infinity`、`-infinity`、公元前原样保留 |
| `time`                                          | `TIME`                     | 保留小数秒与 `24:00:00` |
| `timetz`                                        | `VARCHAR`                  | 保留时区偏移文本              |
| `timestamp`                                     | `TIMESTAMP`                | 源库墙钟时间；`infinity`、公元前原样保留 |
| `timestamptz`                                   | `TIMESTAMP WITH TIME ZONE` | 按 UTC 瞬时值处理           |
| `interval`                                      | `VARCHAR`                  | 避免 DuckDB 类型兼容问题      |
| `uuid`                                          | `UUID`                     |                       |
| `json` / `jsonb`                                | `JSON`                     | 文本写入                  |
| `bit(1)`                                        | `BOOLEAN`                  | 位串单 bit               |
| `bit(n)` / `varbit`                             | `VARCHAR`                  | 位串文本                  |
| `inet` / `cidr` / `macaddr` / `xml`             | `VARCHAR`                  |                       |
| 数组（`int4[]` 等）                                  | `VARCHAR`                  | v1 保留 PostgreSQL 文本形式 |
| enum / 复合 / range / 几何（`point` 等）              | `VARCHAR`                  | 以文本落库                 |
| 域类型（`CREATE DOMAIN`）                           | 按基础类型                   | 例如 `DOMAIN ... AS integer` → `INTEGER` |

### 7.2 MySQL → DuckDB

| MySQL 类型                                                 | DuckDB 类型       | 说明                                              |
|----------------------------------------------------------|-----------------|-------------------------------------------------|
| `tinyint` / `tinyint(1)`                                 | `TINYINT`       | 按整数同步（不受驱动 `tinyInt1isBit` 影响）；需要布尔语义时用 `types` 覆盖为 `BOOLEAN` |
| `tinyint unsigned`                                       | `SMALLINT`      | 0..255                                          |
| `smallint`                                               | `SMALLINT`      |                                                 |
| `smallint unsigned` / `mediumint` / `mediumint unsigned` | `INTEGER`       |                                                 |
| `int` / `integer`                                        | `INTEGER`       |                                                 |
| `int unsigned`                                           | `BIGINT`        | 0..2^32-1                                       |
| `bigint`                                                 | `BIGINT`        |                                                 |
| `bigint unsigned`                                        | `DECIMAL(20,0)` | 超出 BIGINT，保精度                                   |
| `decimal(p,s)`，`p ≤ 38`                                  | `DECIMAL(p,s)`  | 不写精度即 MySQL 的 `decimal(10,0)`                     |
| `decimal(p,s)`，`p > 38`（如 `decimal(65,30)`）               | `VARCHAR`       | 超出 DuckDB 上限，按精确文本保存（不带指数）；需要数值时用 `types` 覆盖为 `DOUBLE` 或 `DECIMAL(38,x)`（放不下的值会写失败，不会变 NULL） |
| `float`                                                  | `FLOAT`         |                                                 |
| `double`                                                 | `DOUBLE`        |                                                 |
| `bit(1)`                                                 | `BOOLEAN`       |                                                 |
| `bit(n)`                                                 | `VARCHAR`       | n 位 `0/1` 文本，高位在前、补足 n 位（`b'101'` → `0000000101`） |
| `date`                                                   | `DATE`          | 零日期、含零的月/日、非法日期 → `NULL`                    |
| `datetime`                                               | `TIMESTAMP`     | 墙钟时间，不做时区换算，保留微秒；零值 → `NULL`               |
| `timestamp`                                              | `TIMESTAMP WITH TIME ZONE` | 绝对时刻（MySQL 按 UTC 存储）；与源库、dbserver 的时区设置无关；零值 → `NULL` |
| `time`                                                   | `VARCHAR`       | MySQL 文本 `[-]HH:MM:SS[.f]`（可为负、可超过 24h，小数位数同列定义） |
| `year`                                                   | `SMALLINT`      |                                                 |
| `char` / `varchar` / `text` / `enum` / `set`             | `VARCHAR`       | enum/set 已解码为成员文本                               |
| `binary` / `varbinary` / `*blob`                         | `BLOB`          |                                                 |
| `json`                                                   | `JSON`          | 紧凑 JSON 文本（去掉结构空白；快照与增量一致）                  |
| `geometry` / `point` / `polygon` 等                       | `BLOB`          | WKB 原样                                          |
| `vector`（MySQL 9+）                                       | `VARCHAR`       | 未识别类型按文本兜底                                      |

### 7.3 通用规则

- 数值精度最多 38 位（DuckDB 上限）：MySQL `decimal` 精度超过 38 时映射为 `VARCHAR` 精确文本；
  PG `numeric` 精度超过 38 时截到 38，scale 不会大于 precision。值放不下目标类型时写入报错、作业暂停，
  不会静默写成 NULL（DuckDB JDBC 绑定超过 38 位的数会变 NULL，写入端按文本绑定避免这一点）。
- 无符号 MySQL 整数会向上选择能容纳范围的类型，避免溢出。
- PostgreSQL：快照按列取服务端的文本输出，与 pgoutput 增量的文本走同一个转换器，所以快照值与增量值相同
  （`PostgresTypeMatrixIntegrationTest` 逐类型校验 44 种类型，覆盖 Vancouver / Shanghai / UTC 三种 JVM 时区）；
  类型按 `pg_attribute`/`pg_type` 判断，域类型换成基础类型。
- MySQL 的类型按列定义（`information_schema.columns.column_type`）判断，不依赖 JDBC 驱动报告的类型名；
  快照与 binlog 增量对同一个值产出同一个目标值（`MySqlTypeMatrixIntegrationTest` 逐类型校验，
  覆盖 Vancouver / Shanghai / UTC 三种 JVM 时区）。
- 字符列按列字符集解码；MySQL 的 `latin1` 按 cp1252 处理（与 MySQL 一致）。
- `time`、`timetz`、`interval`、`bit(n)`、数组等以 `VARCHAR` 保留文本，避免有损转换；需要类型化时用 `columns.types` 覆盖。
- 未识别类型按 JDBC 类型兜底，最终通常是 `VARCHAR`；不会拼接源库原始类型。
- `columns.types` 的 key 是**目标列名**（先按 `columns.rename` 转换），value 必须是合法 DuckDB 类型表达式。
- 类型覆盖请写 DuckDB 的规范名（`DECIMAL(10,2)`、`TIMESTAMP WITH TIME ZONE`）：启动结构校验按
  `information_schema.columns.data_type` 逐字比较，写 `NUMERIC(10,2)` 会被判定为"类型不一致"并放弃该表。
- 常量列类型由 `columns.types` 或字面量推导：`true/false` → `BOOLEAN`、整数 → `BIGINT`
  （超出 long 用 `DECIMAL(38,0)`）、小数 → `DECIMAL(p,s)`、科学计数法 → `DOUBLE`，其余 → `VARCHAR`。

## 8. DDL 行为

### 8.1 启动时结构校验（PG / MySQL）

作业启动、建立快照前，逐表比较源表（按 `tables` 规则映射后的目标结构）与目标 DuckDB 实际结构：

| 情况         | 行为                                                                       |
|------------|--------------------------------------------------------------------------|
| 源有、目标表不存在  | 记录 INFO；`snapshot+cdc`/`snapshot` 升级为整作业 `resync`（清检查点、重建全部表），`cdc` 只建空表 |
| 源有、目标结构一致  | 继续按检查点增量同步                                                               |
| 源有、目标结构不一致 | MySQL：记录 **WARN**，本次运行**放弃该表**，不写入、不应用后续变更；PostgreSQL：作业 **PAUSED**，需要 resync |

`mode: cdc` 从源端当前位点开始，不读快照、也不 `DROP` 目标表；第一次启动时目标表为空。

结构比较覆盖列名、列类型**和主键**；目标多列、少列、类型不一致、主键不一致都算不一致。
主键不一致必须重建（配置的 `primaryKey` 与目标表上的约束不一致时，upsert/delete 的定位假设不成立）。
MySQL 被放弃的表在下次作业重启时会重新检查；如果一个作业的所有表都被放弃，作业进入 `PAUSED`。
注意放弃期间检查点照常前进，这张表在放弃期间的变更不会补回来：修好目标结构后应 resync，而不是直接重启。
PostgreSQL 不放弃表，直接暂停（原因见 8.2）。

**MySQL 续传按检查点时刻的源表结构**：每次 DDL 与检查点同一事务保存当时的源表结构
（`sysaux.v$dbsync_schema`）。续传（不 resync）时用这份结构解码 binlog、与目标表比较，而不是源库当前结构——
作业停止期间源库执行的 DDL 还在 binlog 里，会按顺序重放，DDL 之前写入的行仍按旧结构解码：

- 停机期间的 `ADD/DROP/MODIFY/CHANGE COLUMN`、`RENAME TABLE`、`DROP TABLE`、`CREATE TABLE` 都随 binlog 重放，不触发 resync、不放弃表；
- 停机期间新建或改名而来的表（没有保存结构、目标表不存在、作业配置未变）先不纳入，由重放的 DDL 加入；
  改了作业配置后新命中规则的表仍按上表处理（snapshot 模式整作业 resync）；
- 从 0.2.2 及更早版本升级后第一次启动还没有保存的结构，按源库当前结构比较（与以前相同），之后开始保存。

### 8.2 PostgreSQL 运行期

PostgreSQL 逻辑复制（pgoutput）不传 DDL：表结构变化只在这张表下一次增删改之前，以一条 `Relation` 消息出现；
而且 `ADD COLUMN ... DEFAULT`、易变默认值、`ALTER COLUMN TYPE ... USING` 会改掉已有行的值，却**不产生任何行变更**。
所以只改目标表结构是不够的：模块**自动跟随**结构变化，并对值可能被改写的列**按主键从源库回填**。

**怎么发现**：都与"检查点时刻的源表结构"比较（`sysaux.v$dbsync_schema`，进入增量同步时保存，每次跟随时与检查点一起更新）。

| 时机 | 怎么发现 | 什么时候跟随 |
|---|---|---|
| 表上有增删改 | 流里的 `Relation` 消息与已知结构不同；再查一次源库目录（删一列再加回同名同类型的列，消息看不出来） | 这个事务提交时 |
| 表上一直没有增删改 | 每 `replication.schemaCheckIntervalMs`（默认 60 秒）比对一次源库目录 | 流读到标记消息时（见下） |
| 作业停止期间 | 连上复制流时比对一次源库目录 | 同上；期间有增删改的表，流里重放到它的 Relation 消息时就跟随 |

比较的内容：表 OID 与表名、列名与顺序、列号、类型、类型修饰（`varchar(20)`、numeric 精度）、生成列、主键、分区表的分区（见第 9 节"分区表"）。
`SET DEFAULT`、`SET NOT NULL` 等不改变行值的变化不比较。

**怎么跟随**：先写完之前的事务，再在**一个目标事务**里：改目标表（加列、删列、改类型）→ 写入带结构变化的那个源事务 →
回填 → 保存新结构和检查点。中途失败或进程退出整体回滚，重启后从上一个检查点重新跟随。

- 回填的列：新增的列、类型或类型修饰变了的列、删了再加回的列；改列名在消息里与"删一列再加一列"无法区分，按删列、加列、回填处理（结果正确）。
  只放宽修饰（`varchar` 加长、numeric 同 scale 加精度、时间类型加精度、去掉修饰）不改值，不回填；
- 新加的列，如果在"DDL 之后没被写过的行"里全是 NULL（没有默认值的 `ADD COLUMN`），不回填；
- 要回填且目标类型变了的列：删掉重建再回填（值全部来自源库，不依赖 DuckDB 能否转换旧值）；不回填的只改类型；
- 回填读源库**当前**值、按主键 `UPDATE` 目标。之后流里这张表的每个行事件都带新结构的整行，会覆盖回填值；之后没再改过的行，
  回填读到的就是最终值。所以结果与源库一致；
- **代价**：回填整列读源表、整列写目标，大表一次 `ADD COLUMN ... DEFAULT` 就是一次全表读写；期间这个作业的写入停顿
  （同一个目标库的其他作业也要等它的写入事务）。

**标记消息**：没有 DML 的表不能一发现就跟随——流可能还没读到这个 DDL，之后还有按旧结构编码的行事件，先回填再应用它们
会用旧值覆盖 DDL 改写过的值。模块在源库写一条逻辑解码消息（`pg_logical_emit_message`，前缀 `slackerdb.dbsyncer.schema`，
不进任何表），流读到它时，DDL 之前提交的事务都已经读完，再跟随。订阅时带 `messages 'true'`。

**跟随不了的变化：暂停**（`PAUSED`，`lastError` 说明哪张表、为什么），检查点停在变化之前，需要 **resync**：

- 改表名（目标表名按模板生成，自动改名容易撞名）；删表（流里没有任何消息，周期比对或下次启动时发现）；主键变化；
- 主键列被改写（如 `ALTER COLUMN k TYPE bigint USING k + 100`）或主键列改类型（DuckDB 不能改主键列类型）；
- 没有主键的表上要回填（如 `ADD COLUMN ... DEFAULT`）：无法按行对应；
- 一个列在流的当前位置之后又被改过一次（流里之间的行事件还是旧类型）；
- DuckDB 执行失败（例如目标改类型失败）。

**不要手工修目标表再重启**：DDL 改掉的已有行（如新列的默认值）没有行变更，补不回来。

其他：
- `CREATE TABLE`：不会自动纳入（publication 是表清单）；修改作业配置后 resync；
- 规则里排除的列（`columns.exclude` 等）上的变化只更新保存的结构，不动目标表；
- 同类型、同修饰的 `ALTER COLUMN TYPE ... USING`（如 `int` 改成 `int USING a * 2`）在目录和流里都看不出来，**发现不了**；
- 从旧版本升级后第一次启动还没有保存的结构，无从比较（记一条 INFO），进入增量同步时开始保存。

### 8.3 MySQL 运行期

MySQL DDL 在 binlog 中，模块**自动应用**，不需要配置策略，也不设白名单：

- `ALTER TABLE ... ADD / DROP / MODIFY / CHANGE / RENAME COLUMN`，含 `FIRST` / `AFTER <col>` 的位置（列顺序会同步，行事件按位置解码）
- `ALTER TABLE ... RENAME TO new_table`
- `CREATE TABLE`：按 `match` 动态解析并建目标表，注册映射
- `RENAME TABLE`：新表名仍命中 `match` 时保留映射，并按 `target` 模板重命名目标表
- `DROP TABLE`（支持逗号分隔多表）
- `TRUNCATE TABLE`
- 索引/约束相关：`ADD/DROP INDEX|KEY|PRIMARY KEY|FOREIGN KEY|CONSTRAINT|CHECK` 忽略
- 非表对象：`CREATE/DROP/ALTER INDEX|VIEW|DATABASE|TRIGGER|FUNCTION|PROCEDURE|EVENT`、`USER|ROLE|TABLESPACE|SERVER|RESOURCE GROUP|SPATIAL REFERENCE SYSTEM|DIRECTORY`、`ALTER INSTANCE` 等一律忽略
- 列默认值/可空性：`ALTER COLUMN ... SET/DROP DEFAULT` 忽略
- 字符集：列定义里的 `CHARACTER SET`/`CHARSET`/`COLLATE` 决定该列的解码字符集，没写时继承表的默认字符集；
  `ALTER TABLE ... [DEFAULT] CHARACTER SET|CHARSET|COLLATE` 更新表默认字符集，
  `CONVERT TO CHARACTER SET` 改写所有字符列（目标仍是 `VARCHAR`，只影响解码）
- 常见表选项（ENGINE/COMMENT/PARTITION/ALGORITHM/LOCK 等）忽略

**只有"命中被同步表、但子句无法翻译"的 DDL 才会抛错并暂停作业**；与本作业无关的对象级 DDL
（例如同实例里别的业务执行 `CREATE USER`）只记日志，不会影响同步。

DDL 应用期间会**暂停目标 flush**（先提交 DDL 之前的行事件），避免 DDL 与增量写入并发修改同一份目标结构。
binlog 里服务端追加的 `/* generated by server */` 注释会被忽略。

DuckDB 不允许修改**主键列**的类型：MySQL 对主键列做 `MODIFY`/`CHANGE` 会导致 DDL 失败并按上一条暂停，
需要先调整配置或手工重建目标表。

`CREATE TABLE` 按**语句里的列定义**建映射（列、类型、字符集、主键、生成列），不回源库读当前结构：
binlog 落后于源库时（停机后续传，或迁移脚本里 `CREATE` 后紧跟 `ALTER`），当前结构可能已经包含后面的 `ALTER`。
`CREATE TABLE ... LIKE` / `... AS SELECT` 没有列清单，回退为读源库当前结构并记 WARN。

`CREATE TABLE` 只保证建表后的 binlog 行事件；表内已有行不会自动补快照。`RENAME TABLE`新名不再命中 `match` 时移除映射；冲突/重名不额外校验，由用户自行保证。

自动应用失败时记录 ERROR 日志并暂停，作业详情的 `lastFailedDdl` 保留失败的 DDL；
如果是"DDL 之前的行事件写入失败"导致的暂停，`lastFailedDdl` 不会被污染，`lastError` 保留真正的写入原因。

## 9. 源库准备

### PostgreSQL 18

源库必须是 PostgreSQL 18。

```sql
ALTER SYSTEM SET wal_level = 'logical';
-- 按需调整 max_replication_slots / max_wal_senders：每个作业 1 个，resync 期间再多 1 个（临时槽）
-- 修改后重启
SHOW wal_level;

ALTER ROLE sync_user WITH REPLICATION;            -- 复制连接、建/删复制槽
GRANT USAGE ON SCHEMA public TO sync_user;
GRANT SELECT ON ALL TABLES IN SCHEMA public TO sync_user;
GRANT pg_read_all_stats TO sync_user;             -- 推荐：见下文"落后秒数"
```

publication 和无主键表的 `REPLICA IDENTITY FULL` 都要求**表的属主**（建 publication 还要库的 `CREATE` 权限），
`REPLICATION` 和 `SELECT` 不够。两种做法任选其一：

1. **同步账号是表的属主**（或是属主角色的成员）：publication 由模块自动建、自动维护，无主键表自动设 `FULL`。
2. **DBA 事先建好，同步账号只读**（推荐给生产库）：由表属主或超级用户执行

   ```sql
   CREATE PUBLICATION sync_pub FOR TABLE public.orders, public.items;   -- 或 FOR TABLES IN SCHEMA public
   ALTER TABLE public.items REPLICA IDENTITY FULL;                       -- 只对没有主键的表
   ```

   再在连接或作业里配置 `replication.publication: sync_pub`。

启动时模块先比对、不够才修改：

- publication 已覆盖作业的全部表时不做任何修改（可以多覆盖别的表，作业之外的表的变更会被忽略）；
  缺表时，显式配置的 publication 只 `ADD TABLE`（可能和别的订阅共用，从不删表），自动派生的按作业的表 `SET TABLE`。
- publication 必须发布 `insert, update, delete, truncate` 四种操作，不能对作业的表带行过滤（`WHERE`）或列清单（之后加的列也不会被发布），
  否则目标会悄悄少数据，启动直接失败。
- 无主键表已是 `FULL` 时不再执行 `ALTER TABLE`。
- 权限不足时作业失败，错误里给出要请 DBA 执行的完整语句。

不要在作业运行期间改掉 `REPLICA IDENTITY`（见第 3 节）。

**分区表**：按**分区根表**同步成一张目标表。规则同时匹配根表和它的分区（比如 `match: "app.*"`）时，分区不再单独同步；
只匹配某个分区（根表没被选中）时，这个分区按普通表同步。publication 要设 `publish_via_partition_root = true`
（分区的行事件按根表发）：自动派生的 publication 由模块设好；显式配置的 publication 没设时拒绝启动并给出语句——
改它会影响这个 publication 的所有订阅，由 DBA 决定。不支持的分区表（启动前拒绝，源库不做改动）：没有主键的
（PG 按每个分区自己的行标识决定 UPDATE/DELETE 带不带旧行，每个新分区都得先设 FULL，否则源库拒绝它的 UPDATE/DELETE）、
带外部表分区的（变更不在 WAL 里）。

逻辑复制流里**没有**下面这些操作的行事件，模块比对源库目录里的分区（每 `replication.schemaCheckIntervalMs`、续传前）发现它们：

| 源库操作 | 处理 |
|---|---|
| `CREATE TABLE ... PARTITION OF`（新分区）、`ATTACH` 空表、`DETACH` 空分区、`VACUUM FULL`/`CLUSTER` 分区 | 照常跟随 |
| `TRUNCATE` 根表（包括作业停着时） | 流里有，照常同步 |
| `ATTACH` 有数据的表 | 暂停：这些行从没进过流 |
| `DETACH` 有数据的分区、删分区（`DROP TABLE` 分区） | 暂停：这些行目标里还在 |
| `TRUNCATE` 单个分区 | 暂停：按根表发布时 PG 不发单个分区的 TRUNCATE。分区换了 relfilenode 时先写标记消息，流读到标记（之前的根表 TRUNCATE 都已跟随）再判断，所以要等流追到那里才暂停 |

暂停后 resync。判断依据是行的 `xmin` 与分区 `pg_class` 行的 `xmin`，有几种误判或漏判：pg_repack 这类用新事务重写分区的工具会被当成
TRUNCATE（暂停，resync 即可）；空分区被 TRUNCATE 也暂停；`ATTACH` 之前、在同一个事务里写进那张表的行看不出来；
删掉的分区要是在上次比对后才有数据，也照样暂停（删分区一律暂停）。定期删旧分区的表，每次删都要 resync——
这种表不适合直接同步，可以只同步需要的分区，或改用别的方式归档。

**生成列**：STORED 和 VIRTUAL（PG 18 默认）生成列都不同步到目标表。PG 18 规定：表在 publication 里时，行标识
（主键；无主键表是 FULL，即全部列）里不能有未发布的生成列，否则**源库上这张表的 UPDATE/DELETE 会直接报错**。所以下面的表启动前就被拒绝，
源库不做任何改动：主键含生成列的表、带生成列的无主键表。改法：加一个不含生成列的主键（或 `REPLICA IDENTITY USING INDEX`），
或把表排除出作业；只含 STORED 生成列时也可以由 DBA 建 `WITH (publish_generated_columns = stored)` 的 publication（VIRTUAL 列不能发布）。
作业运行中给无主键表加生成列，源库会立刻拒绝它的 UPDATE/DELETE，这是 PG 的规则，模块拦不住。

**作业级 `primaryKey` 要在行标识里**：PG 的 DELETE 只带行标识列（默认是主键），只改其它列的 UPDATE 不带旧行。
用 `tables.include[].primaryKey` 把有主键的表覆盖成别的列时，这些列必须在行标识里，否则作业拒绝启动
（不然 DELETE 在目标上找不到行）：由 DBA 执行 `ALTER TABLE ... REPLICA IDENTITY FULL`，或 `REPLICA IDENTITY USING INDEX`
指向这些列上的唯一索引。无主键表不受影响（本来就设成 FULL）。

**落后秒数**：源库空闲时，模块查本作业 walsender 在 `pg_stat_replication` 里的 `sent_lsn` 判断是否已追平。
没有 `pg_read_all_stats` 的非超级用户连自己的 walsender 也看不到 `sent_lsn`（是 NULL），模块退而比较接收位置，
记一次 WARN；源库上有别的库或作业之外的表在写时，`lag.seconds` 可能要等一个 walsender keepalive 周期才归 0。

**删除作业**时删掉自动派生的复制槽和 publication；显式配置的名称不删（只配了 publication 时，派生的槽照样删）。

非超级用户（不是表属主、没有库的 `CREATE` 权限，DBA 预建 publication）的快照、增量、无主键表、运行期 DDL 跟随
（标记消息 `pg_logical_emit_message` 对所有用户开放）、重启续传、resync 和删除作业，由
`PostgresPermissionIntegrationTest` 覆盖。

**复制槽与 WAL 保留**：作业停着或落后时，复制槽让源库一直保留 WAL。两个参数会让槽失效：

| 参数 | 失效原因 | 说明 |
|---|---|---|
| `max_slot_wal_keep_size` | `wal_removed` | 槽保留的 WAL 超过这个大小，下一次 checkpoint 时删掉 WAL、槽失效；默认 `-1` 不限（磁盘可能被占满） |
| `idle_replication_slot_timeout`（PG 18 新增） | `idle_timeout` | 槽不活动（作业停着、暂停、重连间隙）超过这么久，下一次 checkpoint 时失效；默认 `0` 不限 |

建议设 `max_slot_wal_keep_size` 防止磁盘被占满，值按"作业最长可能停多久 × WAL 产生速度"估。槽失效后，检查点之后的变更再也读不出来：

- 启动（或运行中重连）时发现槽已失效，作业 `FAILED`，错误里给出失效原因并提示 `resync=true`；
- `resync=true` 删掉失效的槽重建，从新快照开始；
- 槽保留的 WAL 已超过 `max_slot_wal_keep_size`（`wal_status = 'unreserved'`，下一次 checkpoint 就会失效）时，启动记 WARN。

```sql
SELECT slot_name, active, wal_status, safe_wal_size, invalidation_reason,
       pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), restart_lsn)) AS retained
FROM pg_replication_slots;
```

> PostgreSQL 不支持把逻辑复制槽创建在历史 LSN，也不能把已有槽回退。若槽丢失且已有检查点，模块直接失败，不会新建槽或静默从新位点启动；用户必须显式 `start` 并传 `resync=true` 重建目标后继续。

### MySQL 8.4

源库 `my.cnf`（8.4 的默认值大多已满足，逐项确认）：

```ini
server_id = 1                    # 建议小于 100000：作业的 binlog server-id 由连接串和作业名派生到 100000..900099999，
                                 # 与源库相同时启动报错；同一源库的从库也避开这个范围
log_bin = binlog                 # 8.4 默认开启
binlog_format = ROW              # 8.4 默认
binlog_row_image = FULL          # 默认；MINIMAL/NOBLOB 会被拒绝
binlog_transaction_compression = OFF   # 默认；ON 会被拒绝
binlog_row_value_options =       # 默认为空；PARTIAL_JSON 会被拒绝
gtid_mode = ON                   # 建议：主从切换后可续传（6.1）
enforce_gtid_consistency = ON
binlog_expire_logs_seconds = 604800    # binlog 至少保留到"作业可能停多久"，否则检查点过期只能 resync
```

检查：

```sql
SELECT @@version, @@server_id, @@log_bin, @@binlog_format, @@binlog_row_image,
       @@binlog_transaction_compression, @@binlog_row_value_options,
       @@gtid_mode, @@binlog_expire_logs_seconds;
```

同步账号（8.4 默认 `caching_sha2_password`）：

```sql
CREATE USER 'sync_user'@'%' IDENTIFIED BY '...';
GRANT SELECT, RELOAD, SHOW VIEW ON appdb.* TO 'sync_user'@'%';
GRANT REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'sync_user'@'%';
-- 建议：resync 加锁前检查源库长语句（snapshot.longQueryGuardSeconds）
GRANT PROCESS ON *.* TO 'sync_user'@'%';
```

- `RELOAD` 是必需的：resync 的快照用 `FLUSH TABLES WITH READ LOCK` 对齐快照点与 binlog 位点（3.3）。
- JDBC URL 建议：`useCursorFetch=true&useServerPrepStmts=true&characterEncoding=UTF-8`；不开 SSL 时要加
  `allowPublicKeyRetrieval=true`（否则 `caching_sha2_password` 首次认证失败）。
- binlog 连接不使用 SSL，也不读 URL 里的 SSL 参数；`caching_sha2_password` 下认证缓存为空时（源库刚重启）
  binlog 连接也能认证，已验证。源库与 dbserver 之间不可信时请走专线或隧道。
- 源端配置了 `binlog_do_db` / `binlog_ignore_db` 时，被同步的库必须在允许范围内，否则启动直接报错。
- 源库与 dbserver 的时钟要同步（NTP）：`lag.seconds` 用源库提交时间与本机时间相减（PostgreSQL 同样适用）。

---

## 10. 集群模式（moraine）

dbserver 以 moraine 集群运行时（见用户手册"多节点与集群"一章），dbsyncer 的配置写在**每个节点**的
`dbserver.conf` 里（各节点同一份 YAML），但只在**主节点**上运行：

- 成员节点不创建 dbsyncer：没有作业接口，`/dbsyncer/status` 返回 `enabled:false`、原因
  `cluster member; dbsyncer runs on the primary node`，启动日志同样记录；
- 主节点上的 dbsyncer 启动时，把湖里仍处于运行态（`STARTING`/`SNAPSHOT`/`STREAMING`）的作业接着跑，
  从检查点续传，不受 `autoStart` 影响——这些是上一任主节点没来得及停的作业；
  `STOPPED`/`PAUSED`/`FAILED` 的作业保持原样；
- 节点降级（租约丢失、被 fence）时作业立即停下：最多等 2 秒，不 flush、不写任何状态，
  内存里未提交的批次丢弃，作业在湖里保持运行态，由新主节点续传。降级期间的写入已被 fence，不会落进湖里；
- 换主的时间约 5–10 秒；加上作业恢复连接，源库到目标的延迟在换主时会多出十几秒，之后很快追平。

**目标写入（DuckLake）**

DuckLake 没有主键约束，也没有 `INSERT OR REPLACE`，所以目标是 DuckLake 时：

- 目标表与状态表不建主键约束，主键只记在作业的表映射里；启动结构校验不比较主键；
- 有主键的表：一批里的事件按主键归并成净变化，flush 时每张表一条 `DELETE`（删掉涉及的所有主键）加一条
  最终行的 `INSERT`；一张表的净变化超过 3 万个主键时先写一次。无主键表仍按前镜像逐条定位；
  PostgreSQL 带"未下发列"（未变化的 TOAST）的 UPDATE 也归并：flush 时在 `DELETE` 之前按主键一次读出这些行的旧值
  （每张表一条查询），补进最终行；目标里没有旧行时，带快照的作业同样核对失败、暂停；
- PostgreSQL 源的运行期结构跟随（第 9 节）：改目标表、带变化的源事务、按主键回填、检查点在同一个 DuckLake 事务里提交；
- 带快照的作业（`snapshot`、`snapshot+cdc`）在写入时**核对**：`DELETE` 删到的行数必须等于这一批开始前应当
  存在的主键数。少了（UPDATE/DELETE 找不到行）或多了（INSERT 的主键已存在）都让整批回滚、作业 `PAUSED`、
  检查点不前进，`lastError` 列出缺的主键。只做 CDC 的作业（目标里本来可能没有旧行）只告警；
- DuckLake 的小数据内联（inlined data）保持开启：这正是小 OLTP 事务需要的写法；
- 检查点表在 DuckLake 上按"先 UPDATE、0 行再 INSERT"更新；同一作业出现多于一行检查点时报错（说明有第二个写者）。

**提交失败的处理**（按 SQLSTATE）

| SQLSTATE | 含义 | 处理 |
|---|---|---|
| `25006` | 本节点已不是写者（被 fence） | 停止作业、不写状态，等新主节点续传 |
| `40003` | 提交结果未知 | 之后每次重试前先读检查点：已是这一批的位点就当作已提交，不重写（INSERT 是 append，重写会重复） |
| `40001`、`08xxx`、`57P03` | 冲突、连接断开、正在启动 | 按 `batch.maxAttempts` 重试同一批 |
| 核对失败（缺行/多行） | 目标与检查点不一致 | 立即暂停，不重试 |

**限制**

- 只支持 moraine 集群（有租约、有主节点）；直连模式不支持（第 1 节）；
- 成员节点上不能管理作业；dbdesk 在成员上显示主节点的地址，需要连到主节点操作；
- 降级的旧主节点在作业停下前 binlog 连接可能还连着；新主节点用同一个 binlog `server-id` 连接，MySQL 会断开旧的；
- PostgreSQL 一个复制槽同时只能有一个读者。旧主节点被冻住（`SIGSTOP`、长 GC、网络分区）时它的复制连接还挂着，
  PostgreSQL 要等 `wal_sender_timeout`（默认 60 秒）才断开。新主节点接手时，如果槽被本作业的连接占着
  （`application_name` 是 `slackerdb-dbsyncer/<作业名>`），就用 `pg_terminate_backend` 终止它再连（同一个账号就有权限）；
  被别的程序占着时不终止，按 `reconnect` 重试，用完后作业 `FAILED`，错误里有占用者的 PID、`application_name` 与地址。
  已经连上过的一次运行只终止自己以前的连接，不抢新主节点的连接；
- 目标表只能由 dbsyncer 写入。

## 11. dbdesk

dbdesk 连接实例（需要管理端口）后，菜单"数据同步"在实例启用了 dbsyncer、或实例属于集群时可用：

- 顶部说明本节点的角色与同步在哪里运行：单机、集群主节点（任期）、集群成员（主节点的 id 与 PG 地址）、选主中；
- 作业表：状态、模式、源库、落后秒数和字节数、读取/写入事件、检查点（MySQL 有 GTID 时显示 GTID 集合，PostgreSQL 显示 LSN）、
  最近错误或失败的 DDL；每行有启动、停止、重新同步（二次确认，说明按源库类型给出：MySQL 短暂持有 FTWRL，
  PostgreSQL 临时多建一个复制槽、等进行中的事务结束）；
- 点选作业显示详情：目标、启停时间、位点（MySQL 另有 GTID 集合与失败的 DDL）、变更计数、各表快照进度、最近 20 次运行；
- 刷新、每 5 秒自动刷新（默认开）、校验配置、重新加载配置（二次确认）；
- 页面每次刷新都重读 `/cluster` 与 `/dbsyncer/status`：在成员上打开的页面，等本节点接任主节点后会自动显示作业。

dbdesk 用到的接口就是第 4 节的 `/dbsyncer/*`，加上 dbserver 的 `GET /cluster`（用户手册"多节点与集群"）。

---

## 12. 构建与测试

```bash
# 模块单测（不连接外部库；端到端测试默认被排除）
mvn -o -pl dbsyncer -am test

# 端到端测试（需要可连的 PostgreSQL / MySQL，会建/删自己的 schema、库、slot）
mvn -o -pl dbsyncer test -Ddbsyncer.it.excludedGroups=none

# 打包 dbserver（含 dbsyncer）
mvn -o -pl dbserver -am -DskipTests package
```

端到端测试默认指向内网测试实例，可用系统属性覆盖：

| 属性                                              | 默认                                                                        |
|-------------------------------------------------|---------------------------------------------------------------------------|
| `dbsyncer.it.pg.url` / `.user` / `.password`    | `jdbc:postgresql://192.168.183.147:5432/postgres` / `postgres` / `123456` |
| `dbsyncer.it.mysql.host`                        | `192.168.183.147:3406`（测试连接与作业 URL 都由它推导）                          |
| `dbsyncer.it.mysql.user` / `.password` / `.db`  | `root` / `123456` / `jtls_sdc`                                            |
| `dbsyncer.it.mysql.allowRestart`                | `false`：跳过源库重启用例。为 `true` 时用例会对源库执行 `RESTART`（需要 mysqld_safe/systemd 守护），不要指向共享环境 |
| `dbsyncer.it.mysql.replicaHost`                 | 空：跳过 GTID 用例。主库的 GTID 复制从库（`SOURCE_AUTO_POSITION=1`），用例会在它上面 `PURGE BINARY LOGS` |

MySQL 用例要求 8.4、`gtid_mode=ON`。

例如：`mvn -o -pl dbsyncer test -Ddbsyncer.it.excludedGroups=none -Ddbsyncer.it.pg.url=jdbc:postgresql://127.0.0.1:5432/postgres`。
