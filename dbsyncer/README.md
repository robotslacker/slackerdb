# slackerdb-dbsyncer

`slackerdb-dbsyncer` 是内置于 dbserver 的 CDC 数据同步模块：

- **源**：PostgreSQL 逻辑复制（WAL / `pgoutput`）或 MySQL ROW binlog；
- **目标**：当前实例的**内嵌 DuckDB 实例库**；
- **方式**：先做存量快照，再持续应用 `INSERT / UPDATE / DELETE`；
- **配置**：一份 YAML 描述同步要求与逻辑；
- **控制**：`/dbsyncer/*` HTTP API 启动、停止、查看状态、热加载、重同步。

完整示例见 [dbserver/conf/dbsyncer.example.yml](../dbserver/conf/dbsyncer.example.yml)。

---

## 1. 能力与边界

### 支持

- PostgreSQL 10+（建议 12+）：publication / slot 自动维护，快照 + WAL 增量，LSN 检查点；
- MySQL 8.0 / 8.4：ROW binlog，快照 + binlog 增量，`(file, position)` 检查点；
- 表/列映射：include/exclude、目标表名、列裁剪、列改名、常量列、类型覆盖、主键覆盖；
- 冲突策略：`upsert` / `append` / `delete-insert` / `auto`；
- DDL：PG 启动校验目标结构，运行期不处理 DDL，结构变化即放弃该表直到重启；MySQL 随 binlog 自动应用 DDL；
- 断点续传：检查点与目标数据同事务提交；至少一次投递 + 幂等写入；
- 可观测：状态、位点、lag、行数、最近错误、最后失败 DDL；
- 热加载：`reload` 只新增作业、更新当前未运行的作业；运行中的作业保持旧定义，日志提示跳过。

## 2. 启用

前提：管理端口已启用（`port_x >= 0`），实例可写。

`dbserver.conf`：

```properties
plugin-dbsyncer.config=conf/dbsyncer.example.yml

# 可选
plugin-dbsyncer.autoStart=false
plugin-dbsyncer.maxJobs=16
plugin-dbsyncer.stopTimeoutMs=10000
```

### 2.1 `dbserver.conf` 配置项

| 键                               | 类型     | 默认      | 说明                                      |
|---------------------------------|--------|---------|-----------------------------------------|
| `plugin-dbsyncer.config`        | string | 无       | YAML 路径，相对 dbserver 工作目录或绝对路径；不配置则不启用模块 |
| `plugin-dbsyncer.autoStart`     | bool   | `false` | 模块启动时是否自动拉起 `autoStart=true` 的作业        |
| `plugin-dbsyncer.maxJobs`       | int    | `16`    | 同时运行的作业数上限                              |
| `plugin-dbsyncer.stopTimeoutMs` | long   | `10000` | 停止作业时等待读/写线程退出的超时                       |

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
    autoStart: true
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

| 键                          | 类型     | 默认          | 说明                                                     |
|----------------------------|--------|-------------|--------------------------------------------------------|
| `batch.maxRows`            | int    | `2000`      | 单个 SQL 块最多行数；所有块仍在同一目标事务内，不会中间提交                       |
| `reconnect.maxAttempts`    | int    | `10`        | 源库断线连续重连次数                                             |
| `reconnect.intervalMs`     | long   | `3000`      | 重连间隔                                                   |
| `snapshot.mode`            | enum   | `replace`   | `replace` 清空重灌 / `append` 追加 / `skipIfExists` 非空则跳过    |
| `snapshot.fetchSize`       | int    | `10000`     | 快照 JDBC fetch size                                     |

> PG 快照一致性固定为 `transaction`，MySQL 固定为 `per-table`，不可配置。

### 3.3 `connections.<name>`

| 键             | 类型     | 必填 | 说明                                                               |
|---------------|--------|----|------------------------------------------------------------------|
| `type`        | enum   | 是  | `postgres`/`postgresql` 或 `mysql`                                |
| `url`         | string | 是  | JDBC URL；MySQL 建议带 `useCursorFetch=true&useServerPrepStmts=true` |
| `username`    | string | 是  | 源库账号                                                             |
| `password`    | string | 否  | 仅支持明文                                                            |
| `properties`  | map    | 否  | 额外 JDBC 属性，值为字符串                                                 |
| `replication` | object | 否  | 仅 PostgreSQL，见下表                                                 |
| `binlog`      | object | 否  | 仅 MySQL，见下表                                                      |

`replication`（PostgreSQL）：

| 键                   | 默认         | 说明                                 |
|---------------------|------------|------------------------------------|
| `publication`       | 按作业名派生     | publication 名，`[a-z0-9_]{1,63}`    |
| `slot`              | 按作业名派生     | 复制槽名，`[a-z0-9_]{1,63}`             |
| `statusIntervalMs`  | `10000`    | LSN 反馈/状态刷新间隔                      |

> PostgreSQL 固定使用 `pgoutput` / protocol 1，始终自动创建/更新 publication 和 slot；
> 无主键表自动执行 `REPLICA IDENTITY FULL`；TRUNCATE 始终同步。这些均不可配置。

`binlog`（MySQL）：

| 键                             | 默认      | 说明                                            |
|-------------------------------|---------|-----------------------------------------------|
| `serverId`                    | 自动派生    | 复制客户端 server-id；同一源实例内必须唯一且不等于源 `@@server_id` |
| `snapshotLock`                | `true`  | 预留；当前快照实现未使用 FTWRL                            |
| `heartbeatIntervalMs`         | `30000` | 预留                                            |
| `allowPartialRowImage`        | `false` | 为 true 才允许 `binlog_row_image=MINIMAL`         |

> MySQL 首次位点固定取当前 binlog 末尾；不支持配置起始文件/位点或 GTID 集。

### 3.4 `targets.<name>`

目标固定为宿主内嵌 DuckDB，**不再配置 `type`**。

| 键                  | 类型     | 必填    | 默认             | 说明                                                         |
|--------------------|--------|-------|----------------|------------------------------------------------------------|
| `schema`           | string | **是** | —              | 目标 schema，显式配置，无默认值                                        |
| `createSchema`     | bool   | 否     | `true`         | schema 不存在时自动创建                                            |
| `createTable`      | bool   | 否     | `true`         | 目标表不存在时自动创建                                                |
| `conflict`         | enum   | 否     | `upsert`       | 默认冲突策略：`upsert`/`append`/`delete-insert`/`auto`            |
| `includeMetadata`  | bool   | 否     | `false`        | 追加 `_cdc_op VARCHAR`、`_cdc_ts TIMESTAMP`                   |
| `updateMissingRow` | enum   | 否     | `fetch-source` | UPDATE 未命中：`fetch-source` 回源补齐 / `fail` / `insert-partial` |

### 3.5 `jobs[]`

| 键             | 类型     | 必填      | 默认             | 说明                                              |
|---------------|--------|---------|----------------|-------------------------------------------------|
| `name`        | string | 是       | —              | 唯一；`[A-Za-z0-9_-]{1,64}`；用于 API 路径、slot 默认名、线程名 |
| `description` | string | 否       | 空              | 展示用                                             |
| `source`      | string | 是       | —              | 引用 `connections` 的 key                          |
| `target`      | string | 是       | —              | 引用 `targets` 的 key；一个作业只能一个                     |
| `mode`        | enum   | 否       | `snapshot+cdc` | `snapshot+cdc` / `snapshot` / `cdc`             |
| `autoStart`   | bool   | 否       | `true`         | 模块启动时自动拉起；仍受 `plugin-dbsyncer.autoStart` 总开关约束  |
| `replication` | object | PG 否    | 继承连接           | 覆盖 `publication`/`slot`/`statusIntervalMs`      |
| `binlog`      | object | MySQL 否 | 继承连接           | 覆盖 `serverId`/`snapshotLock` 等                  |
| `tables`      | object | 是       | —              | 表匹配、目标映射、列规则                                    |
| `conflict`    | object | 否       | 继承 target      | `strategy` 覆盖目标默认策略                             |
| `snapshot`    | object | 否       | 继承 defaults    | 快照参数覆盖                                          |
| `tags`        | list   | 否       | `[]`           | 仅展示/过滤                                          |

### 3.6 `tables` 与 `columns`

| 键                             | 说明                                                                          |
|-------------------------------|-----------------------------------------------------------------------------|
| `tables.include[]`            | 有序规则；`match` 支持精确、glob（`*`/`?`）、内联正则 `schema.table{.*}`、完整正则 `/^...$/`；命中即用 |
| `tables.include[].target`     | 目标表名模板：`{table}`、`{$1}`/`${1}`/`$1`；默认 `{table}`                            |
| `tables.include[].primaryKey` | 覆盖源主键（列名列表）；不写则用源库主键                                                        |
| `tables.include[].columns`    | 列规则，见下表                                                                     |
| `tables.include[].conflict`   | 该表冲突策略，优先级最高                                                                |
| `tables.exclude[]`            | 排除模式，优先于 include；支持 `*`/`?`                                                 |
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
- `replication` / `binlog`：连接级给默认值，作业级只覆盖显式出现的键；
- 冲突策略：`tables.include[].conflict` > `jobs[].conflict.strategy` > `targets.<name>.conflict`；
- `batch.maxRows` 目前只有全局 `defaults.batch`，作业级没有 batch 覆盖；
- `defaults.target` 当前不自动合并到 `targets`，目标值请直接写在 `targets.<name>`；
- `defaults.target` 已移除，目标配置直接写在 `targets.<name>`。

---

## 4. API

Base：`http://<host>:<port_x>/dbsyncer`

| 方法   | 路径                              | 说明                                            |
|------|---------------------------------|-----------------------------------------------|
| GET  | `/status`                       | 模块状态、配置路径/哈希、作业数                              |
| GET  | `/jobs`                         | 作业列表                                          |
| GET  | `/jobs/{name}`                  | 作业详情：状态、位点、lag、计数、表状态、lastError、lastFailedDdl |
| POST | `/jobs/{name}/start`            | 启动（幂等）                                        |
| POST | `/jobs/{name}/stop`             | 停止（幂等）                                        |
| POST | `/jobs/{name}/restart`          | 重启                                            |
| POST | `/jobs/{name}/resync`           | 整作业重做快照，需 `{"confirm":"<jobName>"}`           |
| POST | `/jobs/{name}/checkpoint/reset` | 清检查点，需 `confirm`，不删目标数据                       |
| POST | `/validate`                     | 校验 YAML（可传 `content`，不落盘）                     |
| POST | `/reload`                       | 从磁盘热加载：仅新增/更新未运行作业；运行中作业跳过并日志提示               |

作业详情中的 `lastError` 是最近一次失败原因，`lastFailedDdl` 是最近一次 DDL 应用失败的 SQL 文本；
失败只记录日志和这两个字段，不提供 `/errors`、`/ddl`、`/ddl/ack` 接口。

示例：

```bash
BASE=http://127.0.0.1:8080/dbsyncer

curl -s $BASE/jobs
curl -s -X POST $BASE/jobs/pg_orders/start -d '{"wait":true}'
curl -s -X POST $BASE/jobs/pg_orders/stop  -d '{"wait":true}'
curl -s -X POST $BASE/jobs/pg_orders/resync -d '{"confirm":"pg_orders"}'
```

响应统一为：

```json
{"retCode":0,"retMsg":"OK","data":{}}
```

状态码：`200` 成功、`202` 过渡中、`400` 参数/配置非法、`404` 作业不存在、
`409` 状态冲突、`500` 内部/源/目标错误。管理口**无鉴权**，只应暴露在内网。

---

## 5. 作业状态

```text
STOPPED → STARTING → SNAPSHOT → STREAMING → STOPPING → STOPPED
                ↘ RETRYING ↗          ↘ PAUSED / FAILED
snapshot-only: SNAPSHOT → COMPLETED
```

- `start` 对运行中作业幂等；`STOPPING` 时返回 409；
- 停止时先停读、排空/提交队列，再关闭连接；
- 源库断开按 `defaults.reconnect` 重连；连续失败后 `FAILED`；
- 应用错误不重试、不跳过，记录日志并停止该作业。

---

## 6. 检查点与一致性

- 检查点表位于 `"<实例库>".sysaux.v$dbsync_*`，**与目标数据同库**；
- 增量批的所有 SQL 块与检查点写在同一个 DuckDB 事务里，**中间块不提交**；任一块失败会整批回滚；
- 大事务按 `defaults.batch.maxRows` 拆成多个 SQL 块，仅用于控制单条语句大小，不会产生中间提交或半个事务；
- PG 只从已提交 LSN 反馈 `setAppliedLSN/forceUpdateStatus`；
- MySQL 使用事务提交后的 `(binlog file, next position)`；
- 快照失败只重做未完成的表；快照起点写进检查点，重启不会重新取当前位点。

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
| `numeric(p,s)` / `decimal(p,s)`                 | `DECIMAL(p,s)`             | `p > 38` 截到 38        |
| `numeric` / `decimal`（无精度）                      | `DECIMAL(38,9)`            | 避免默认精度丢小数             |
| `float4` / `real`                               | `FLOAT`                    |                       |
| `float8` / `double precision`                   | `DOUBLE`                   |                       |
| `money`                                         | `DECIMAL(19,2)`            | 需要更高精度时用 `types` 覆盖   |
| `char` / `varchar` / `text` / `bpchar` / `name` | `VARCHAR`                  | 不保留长度                 |
| `bytea`                                         | `BLOB`                     |                       |
| `date`                                          | `DATE`                     |                       |
| `time`                                          | `TIME`                     |                       |
| `timetz`                                        | `VARCHAR`                  | 保留时区偏移文本              |
| `timestamp`                                     | `TIMESTAMP`                | 源库墙钟时间                |
| `timestamptz`                                   | `TIMESTAMP WITH TIME ZONE` | 按 UTC 瞬时值处理           |
| `interval`                                      | `VARCHAR`                  | 避免 DuckDB 类型兼容问题      |
| `uuid`                                          | `UUID`                     |                       |
| `json` / `jsonb`                                | `JSON`                     | 文本写入                  |
| `bit(1)`                                        | `BOOLEAN`                  | 位串单 bit               |
| `bit(n)` / `varbit`                             | `VARCHAR`                  | 位串文本                  |
| `inet` / `cidr` / `macaddr` / `xml`             | `VARCHAR`                  |                       |
| 数组（`int4[]` 等）                                  | `VARCHAR`                  | v1 保留 PostgreSQL 文本形式 |
| enum / 复合 / range / 几何                          | `VARCHAR`                  | 以文本落库                 |

### 7.2 MySQL → DuckDB

| MySQL 类型                                                 | DuckDB 类型       | 说明                                              |
|----------------------------------------------------------|-----------------|-------------------------------------------------|
| `tinyint` / `tinyint(1)`                                 | `TINYINT`       | 需要布尔语义时用 `types` 覆盖为 `BOOLEAN`                  |
| `tinyint unsigned`                                       | `SMALLINT`      | 0..255                                          |
| `smallint`                                               | `SMALLINT`      |                                                 |
| `smallint unsigned` / `mediumint` / `mediumint unsigned` | `INTEGER`       |                                                 |
| `int` / `integer`                                        | `INTEGER`       |                                                 |
| `int unsigned`                                           | `BIGINT`        | 0..2^32-1                                       |
| `bigint`                                                 | `BIGINT`        |                                                 |
| `bigint unsigned`                                        | `DECIMAL(20,0)` | 超出 BIGINT，保精度                                   |
| `decimal(p,s)`                                           | `DECIMAL(p,s)`  | `p > 38` 截到 38                                  |
| `numeric` / `decimal`（无精度）                               | `DECIMAL(38,9)` | 避免默认精度丢小数                                       |
| `float`                                                  | `FLOAT`         |                                                 |
| `double`                                                 | `DOUBLE`        |                                                 |
| `bit(1)`                                                 | `BOOLEAN`       |                                                 |
| `bit(n)`                                                 | `VARCHAR`       | 位串文本                                            |
| `date`                                                   | `DATE`          | 零日期需驱动参数 `zeroDateTimeBehavior=CONVERT_TO_NULL` |
| `datetime` / `timestamp`                                 | `TIMESTAMP`     |                                                 |
| `time`                                                   | `VARCHAR`       | MySQL TIME 可为负/超过 24h；需要时 `types` 覆盖            |
| `year`                                                   | `SMALLINT`      |                                                 |
| `char` / `varchar` / `text` / `enum` / `set`             | `VARCHAR`       | enum/set 已解码为成员文本                               |
| `binary` / `varbinary` / `*blob`                         | `BLOB`          |                                                 |
| `json`                                                   | `JSON`          | 解码 JSON 后文本                                     |
| `geometry` / `point` / `polygon` 等                       | `BLOB`          | WKB 原样                                          |
| `vector`（MySQL 9+）                                       | `VARCHAR`       | 未识别类型按文本兜底                                      |

### 7.3 通用规则

- 数值精度最多 38 位；`numeric/decimal` 精度超过 38 会截断，scale 不会大于 precision。
- 无符号 MySQL 整数会向上选择能容纳范围的类型，避免溢出。
- `time`、`timetz`、`interval`、`bit(n)`、数组等以 `VARCHAR` 保留文本，避免有损转换；需要类型化时用 `columns.types` 覆盖。
- 未识别类型按 JDBC 类型兜底，最终通常是 `VARCHAR`；不会拼接源库原始类型。
- `columns.types` 的 key 是**目标列名**（先按 `columns.rename` 转换），value 必须是合法 DuckDB 类型表达式。
- 常量列类型由 `columns.types` 或字面量推导；`includeMetadata` 固定追加 `_cdc_op VARCHAR`、`_cdc_ts TIMESTAMP`。

## 8. DDL 行为

不再支持 `ddl.policy` / `ddl.schemaEvolution` 配置。行为固定如下。

### 8.1 启动时结构校验（PG / MySQL）

作业启动、建立快照前，逐表比较源表（按 `tables` 规则映射后的目标结构）与目标 DuckDB 实际结构：

| 情况         | 行为                                   |
|------------|--------------------------------------|
| 源有、目标表不存在  | 记录 INFO，**强制执行全量快照**（即使检查点/表状态显示已完成） |
| 源有、目标结构一致  | 继续按检查点增量同步；需要时补快照                    |
| 源有、目标结构不一致 | 记录 **WARN**，本次运行**放弃该表**，不写入、不应用后续变更 |

结构比较至少覆盖列名和列类型；目标多列、少列、类型不一致都算不一致。
被放弃的表在下次作业重启时会重新检查；修好目标结构（或调整 `tables` 配置）后重启即可恢复。
如果一个作业的所有表都被放弃，作业进入 `PAUSED`。

### 8.2 PostgreSQL 运行期

PostgreSQL 逻辑复制不传 DDL。运行期通过 `Relation` 消息发现源表结构变化：

- 新增列、删除列、改类型：记录 **WARN**，该表本次运行内**放弃**，后续行事件全部忽略；
- 不自动 `ADD COLUMN`，不暂停等待，也不做任何目标结构修改；
- 唯一恢复方式：停止作业，修正目标表结构或调整 `tables` 配置，然后重新启动。

### 8.3 MySQL 运行期

MySQL DDL 在 binlog 中，模块**自动应用**，不需要配置策略，也不设白名单：

- `ALTER TABLE ... ADD / DROP / MODIFY / CHANGE / RENAME COLUMN`
- `CREATE TABLE`：按 `match` 动态解析并建目标表，注册映射
- `RENAME TABLE`：新表名仍命中 `match` 时保留映射，并按 `target` 模板重命名目标表
- `DROP TABLE`
- `TRUNCATE TABLE`
- 常见表选项（ENGINE/CHARSET/COLLATE/COMMENT）忽略

`CREATE TABLE` 只保证建表后的 binlog 行事件；表内已有行不会自动补快照。`RENAME TABLE`
新名不再命中 `match` 时移除映射；冲突/重名不额外校验，由用户自行保证。

自动应用失败时记录 ERROR 日志并暂停，作业详情的 `lastFailedDdl` 保留失败的 DDL；
人工修正目标结构后重启作业恢复。不提供待决 DDL/ack 接口。

## 9. 源库准备

### PostgreSQL

```sql
ALTER SYSTEM SET wal_level = 'logical';
-- 按需调整 max_replication_slots / max_wal_senders
-- 修改后重启
SHOW wal_level;

ALTER ROLE sync_user WITH REPLICATION;
GRANT USAGE ON SCHEMA public TO sync_user;
GRANT SELECT ON ALL TABLES IN SCHEMA public TO sync_user;
```

账号需要能创建 publication/slot；模块始终自动管理。无主键表自动执行 `REPLICA IDENTITY FULL`。

### MySQL

```sql
-- my.cnf: binlog_format=ROW, binlog_row_image=FULL, log_bin=ON
SHOW VARIABLES LIKE 'binlog_format';
SHOW VARIABLES LIKE 'binlog_row_image';

GRANT SELECT, RELOAD, SHOW VIEW ON appdb.* TO 'sync_user'@'%';
GRANT REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'sync_user'@'%';
```

**重要**：如果源端配置了 `binlog_do_db`，被同步的库必须在列表内，否则 binlog
根本不会记录该库的 DML，连接器表现为“没有事件”而不是报错。

---

## 10. 构建与测试

```bash
# 模块单测（不连接外部库）
mvn -o -pl dbsyncer -am test

# 打包 dbserver（含 dbsyncer）
mvn -o -pl dbserver -am -DskipTests package
```
