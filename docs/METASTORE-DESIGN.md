# SlackerDB 系统元数据存储（MetaStore）设计

日期：2026-12-05

## 背景与问题

结论：把控制面元数据（审计历史、dbdesk 定义、调度状态）从业务库的 `sysaux` schema 迁到独立的 MetaStore，后端选用 SlateDB；dbsyncer 的同步位点继续留在业务库。

目前服务端和各模块把自己的元数据建在实例库的 `<库名>.sysaux` 下：

| 表 | 所属模块 | 写入方 | 特点 |
| --- | --- | --- | --- |
| `SQL_HISTORY` | dbserver | `AuditHistoryWriter` 后台线程，批量 1000 条一个事务 | 只增，量大，只读实例上不启用 |
| `API_HISTORY` | dbserver | 同上 | 只增，量大 |
| `definitions` | dbserver / dbdesk | `DefinitionService` | 量小，读多写少，需要分享和复用 |
| `v$scheduler_run` / `v$scheduler_task` / `v$scheduler_task_history` | scheduler | `SchedulerMeta` | 控制面状态 + 运行流水 |
| `v$dbsync_*` | dbsyncer | `SyncStateStore` | 位点必须与目标数据同事务提交 |

这种做法带来四个问题：

1. **污染业务数据**：用户的库里多出一个不属于业务的 schema，备份、导出、权限、统计都要额外处理。
2. **只读实例不可用**：库以只读方式打开时，审计、dbdesk 配置、调度都写不进去。
3. **DuckLake 下性能差**：每次短小写入都要提交一次 lake 快照，审计这类高频小写入代价很高。
4. **定义无法分享**：dbdesk 仪表板等定义跟着业务库走，换一个库就看不到，没法在实例之间复用。

设计受两个前提约束：

- **计算节点无状态**：lake 模式下，元数据不能落在计算节点本地磁盘，必须放在仓库存储（对象存储）上。
- **与未来的 lake 元数据层统一**：计划自研 lake 元数据层，同样放在仓库存储上，希望两者共用一套存储栈。

## 方案评估

选择方案 2：JDK 升级到 25（仅服务端），引入 SlateDB。它是三个方案里唯一同时解决四个痛点、并满足两个前提的。

| 评估项 | ① 保持现状 | ② SlateDB | ③ EclipseStore |
| --- | --- | --- | --- |
| 污染业务数据 | 不解决 | 解决 | 解决 |
| 只读实例可用 | 不解决 | 解决 | 解决 |
| DuckLake 下短小读写 | 不解决 | 解决：写入按批落 WAL，读有缓存，适合 KV 点查和前缀扫描 | 本地解决；放在对象存储上表现一般 |
| 定义的分享与复用 | 不解决 | 解决：值用 JSON 存，可跨实例、跨语言读取 | 部分：数据和 Java 类结构绑定，类重构要做类型映射，难以跨工具复用 |
| 计算节点无状态 | 不满足 | 满足：为对象存储而设计 | 部分：能接 S3，但要求单进程独占存储，对象图常驻内存，后台清理会重写文件 |
| 与未来 lake 元数据层统一 | 不满足 | 满足：同一套存储栈和运维 | 不满足，日后需再迁移一次 |
| 审计流水这种只增数据 | — | 适合：LSM 天然支持，按时间前缀扫描 | 不适合：对象图持续膨胀 |
| 主要代价 | 无 | 0.x 版本、单写者、无 SQL、需 JDK 25 | 与长期方向相反 |

- **方案 ① 排除**：不解决任何痛点，只作为过渡期的兜底实现保留。
- **方案 ③ 排除**：能解决眼前问题，但与「无状态」「lake 元数据放仓库存储」的长期方向相反，数据形态也不适合审计流水。
- **方案 ② 的代价可控**：通过接口隔离 SlateDB、按节点拆分写入、补查询入口来化解，见「风险与对策」。

## 范围

原则：业务库里只留与业务数据有事务一致性要求的状态，其余控制面元数据全部迁入 MetaStore。

| 数据 | 处理 | 原因 |
| --- | --- | --- |
| `SQL_HISTORY` | 迁出 | 四个痛点在它身上最明显；只读实例上也需要审计 |
| `API_HISTORY` | 迁出 | 同上 |
| `definitions`（dbdesk 仪表板、查询等定义） | 迁出 | 分享和复用的载体 |
| `v$scheduler_task` / `v$scheduler_run` | 迁出 | 调度配置和运行状态属于控制面 |
| `v$scheduler_task_history` | 迁出 | 与审计同类的流水数据 |
| `v$dbsync_*` | **保留在业务库** | `SyncStateStore` 要求「整批数据 + 位点」在同一个 DuckDB 事务里原子提交；迁出会破坏原子性，导致重复写入或丢数据 |

不在本次范围内：插件自建的 sysaux 表。MetaStore 提供公共 API 后，由各插件自行决定是否迁移。

## 总体架构

各模块只依赖 `MetaStore` 接口，不直接依赖 SlateDB 或 sysaux；后端由配置选择，存储位置由实例模式决定。

```
  ┌────────────┐  ┌────────────┐  ┌──────────────┐        ┌────────────┐
  │  dbserver  │  │   dbdesk   │  │  scheduler   │        │  dbsyncer  │
  │SQL·API 历史│  │definitions │  │任务与运行历史│        │  同步位点  │
  └─────┬──────┘  └─────┬──────┘  └──────┬───────┘        └─────┬──────┘
        ▼               ▼                ▼                      │
  ┌──────────────────────────────────────────────────┐          │
  │        MetaStore 接口（common，JDK 21）          │          │
  │      ConfigStore（配置） · EventLog（流水）      │          │ 同事务提交
  └──────────┬────────────────────────────┬──────────┘          │
             ▼                            ▼                     │
  ┌──────────────────────┐   ┌───────────────────────┐          │
  │ SlateMetaStore(目标) │   │SysauxMetaStore（兜底）│ - 兜底 - ┐│
  │SlateDB · 服务端JDK 25│   │现有 sysaux 表，过渡期 │          ││
  └──────────┬───────────┘   └───────────────────────┘          ▼▼
             ▼                                            ┌────────────┐
  ┌──────────────────────────────────────────────────┐    │   业务库   │
  │ _meta/ · lake 模式在仓库存储，本地模式在 data_dir│    │sysaux.     │
  │ ┌──────────────┐ ┌──────────────┐ ┌────────────┐ │    │v$dbsync_*  │
  │ │节点库        │ │共享库 shared/│ │归档        │ │    │位点与数据  │
  │ │node/<id>     │ │单写者+只读副本│ │archive/    │ │    │同事务      │
  │ │审计·调度历史 │ │definitions   │ │Parquet按天 │ │    └────────────┘
  │ └──────────────┘ └──────────────┘ └────────────┘ │
  └──────────────────────────────────────────────────┘
```

三个控制面模块只经过 MetaStore 接口读写；dbsyncer 绕开 MetaStore，位点与目标数据在业务库同事务提交。

### MetaStore 接口

接口放在 `common` 模块（保持 JDK 21 可编译），实现放在服务端模块。按数据形态分为两类：

- **`ConfigStore`（配置类）**：`get` / `put` / `delete` / `list(prefix)` / `compareAndPut(key, expectedVersion, value)`。用于 definitions、scheduler 任务定义。值带版本号，支持乐观并发。
- **`EventLog`（流水类）**：`append(batch)` / `scan(from, to, filter)` / `purgeBefore(time)`。用于 SQL_HISTORY、API_HISTORY、scheduler 运行历史。只增，按时间有序。

实现：

| 实现 | 用途 | JDK |
| --- | --- | --- |
| `SysauxMetaStore` | 把现有 sysaux 读写收进接口，行为不变；过渡期默认值和兜底 | 21 |
| `SlateMetaStore` | 基于 SlateDB，目标实现 | 25 |

### 存储位置

| 实例模式 | MetaStore 根路径 | 说明 |
| --- | --- | --- |
| 本地磁盘实例 | `<data_dir>/.meta/` | SlateDB 使用本地文件系统作为 object store |
| DuckLake 实例 | `<仓库存储根>/_meta/` | 与 lake 数据同一个桶，计算节点不落盘；本地磁盘只作可丢弃的缓存 |
| 纯内存实例 | 内存 object store | 随实例消失，与现在一致 |
| 只读实例 | 同上三种 | 业务库只读不影响 MetaStore 可写 |

### 库的划分与多节点写入

SlateDB 同一个库只允许一个写者，第二个写者打开时会通过 fencing 把第一个踢掉。因此按写入模式拆成两类库：

- **节点库** `_meta/node/<node-id>/`：每个计算节点独占一个，存本节点产生的 EventLog（审计、调度运行历史）。不存在写冲突。`node-id` 由配置指定，未指定时用主机名加端口。
- **共享库** `_meta/shared/`：存 ConfigStore（definitions、调度任务定义）。同一时刻只有一个节点以写者身份打开，其余节点用只读方式打开并定期刷新；写请求转发给写者节点。

单节点部署时，共享库的写者就是该节点自己，没有额外成本。

## 数据模型

key 用「类别 / 命名空间 / 有序部分」的分段结构，时间戳一律用大端编码的 8 字节毫秒数，保证字节序等于时间序；value 统一为带 schema 版本号的 JSON。

| 数据 | 所在库 | key | value |
| --- | --- | --- | --- |
| SQL_HISTORY | 节点库 | `sql/<startTime>/<id>` | 现有 `SQLHistoryRecord` 字段的 JSON |
| API_HISTORY | 节点库 | `api/<startTime>/<id>` | 现有 `APIHistoryRecord` 字段的 JSON |
| 调度运行历史 | 节点库 | `sched_hist/<startTime>/<runId>` | 运行记录 JSON |
| 调度运行状态 | 节点库 | `sched_run/<taskId>` | 当前运行状态 JSON（覆盖写） |
| definitions | 共享库 | `def/<type>/<name>` | `{schemaVersion, version, owner, updatedAt, body}` |
| 调度任务定义 | 共享库 | `sched_task/<taskId>` | 任务定义 JSON，含 `version` |
| 库元信息 | 每个库 | `_sys/format` | MetaStore 格式版本，用于升级检测 |

设计要点：

- **SQL_HISTORY 的更新**：现在的实现先 INSERT、执行结束后 UPDATE 同一个 ID。KV 下改为同一个 key 覆盖写；key 中的 `startTime` 在开始时就已确定，所以 key 不变。
- **ID 分配**：保持服务端单调分配；节点库互不相交，跨节点用 `<node-id, id>` 唯一标识一条记录。
- **二级查询**：按用户、按会话查历史属于低频操作，第一版用时间范围扫描加过滤实现，不建二级索引。
- **definitions 的可移植性**：`body` 不含实例库名等环境相关信息，导出后可直接导入其他实例，这是「分享与复用」的基础。

## 查询与归档

SlateDB 只存热数据并服务点查；用户仍然通过 SQL 查审计，长期分析走归档到 lake 的 Parquet。

### SQL 查询入口

- 服务端提供系统视图 `sys.sql_history`、`sys.api_history`、`sys.scheduler_task_history`，内部由 Java 侧扫描 MetaStore，以 Arrow 或 `VALUES` 结果集交给 DuckDB。
- 视图下推时间范围条件（`StartTime >= ? AND StartTime < ?`）；未给时间条件时默认只扫最近 24 小时，避免全量扫描。
- 多节点时视图合并所有节点库（只读打开），结果增加 `node_id` 列。
- 兼容：迁移后 `sysaux.SQL_HISTORY` 不再存在；过渡期在 sysaux 后端下继续可用，发版说明中提示改用 `sys.*`。

### 归档

- 后台任务按天把节点库中超过热数据期的审计写成 Parquet：`<归档根>/audit/<kind>/dt=<yyyy-mm-dd>/node=<node-id>/part-*.parquet`。
- 归档成功后再 `purgeBefore` 删除 SlateDB 中对应数据；归档失败不删，下次重试。
- 归档根在 lake 模式下默认为仓库存储，本地模式下默认为 `<data_dir>/.meta/archive/`。
- 归档后的数据用 `read_parquet` 直接查，或由用户自行挂到 lake 表。

### 保留期配置

| 配置项 | 默认 | 含义 |
| --- | --- | --- |
| `meta_hot_retention` | 7d | SlateDB 中保留多久的审计 |
| `meta_archive` | ON | 超期数据是否归档；OFF 则直接删除 |
| `meta_archive_retention` | 不限 | 归档文件保留多久 |

## 兼容与迁移

由新配置项 `meta_store` 选择后端：第一个发布版默认 `sysaux`，稳定后切换为默认 `slatedb`。现有 `sql_history`、`data_service_history` 开关含义不变。

### 配置项

| 配置项 | 取值 | 说明 |
| --- | --- | --- |
| `meta_store` | `sysaux` / `slatedb` | 后端选择 |
| `meta_location` | 路径或对象存储 URI | 不填则按「存储位置」表推导 |
| `meta_node_id` | 字符串 | 节点库名，不填则用主机名加端口 |
| `meta_shared_writer` | `auto` / `true` / `false` | 是否担任共享库写者；单节点为 `auto` |

### 旧数据迁移

1. 以 `slatedb` 启动时，若业务库可写且存在 sysaux 旧表，则把 `definitions` 和调度任务定义一次性导入共享库，在 `_sys/migrated` 记录完成标记。
2. 审计历史不导入 SlateDB，直接导出为归档 Parquet，避免启动时间受历史量影响。
3. 旧表不自动删除，提供 `CALL sys.drop_legacy_sysaux()` 由管理员确认后清理。
4. 业务库只读时跳过迁移，只读旧表作为只读来源，并在日志提示。

### JDK 版本

- 只有服务端模块升到 JDK 25：dbserver、dbdesk、scheduler、plugin 及发行包。
- `dbdriver`（JDBC 驱动）和 `offline-package-maven-plugin` 保持 17，`common` 中的接口保持 21 可编译，不把客户端用户逼到新 JDK。
- 第三方插件需要在 JDK 25 下重新验证，`plugin-example` 同步升级。

## 风险与对策

最大的风险是 SlateDB 及其 Java 绑定的成熟度；接口隔离和 sysaux 兜底实现让任何时候都能退回。

| 风险 | 影响 | 对策 |
| --- | --- | --- |
| SlateDB 为 0.x 版本，存储格式和 API 可能变化 | 升级时旧数据不可读 | 锁定版本；`_sys/format` 记录格式版本；升级前用 MetaStore 导出/导入工具做逻辑迁移 |
| Java 绑定不成熟，或与 DuckDB JNI 在同一进程冲突 | 崩溃或内存问题 | 第二阶段前做技术验证；崩溃、内存、长时间压测不达标则停在 sysaux 后端 |
| 对象存储写入延迟高 | 审计队列积压 | 审计写入本来就是异步批量；不等待持久化确认的写入配置仅用于审计，配置类写入必须等待持久化 |
| 共享库写者被 fencing 踢掉 | 配置写入失败 | 捕获 fencing 错误后降级为只读并告警；写请求返回明确错误，不静默丢弃 |
| 审计不再能用普通 SQL 直接查 | 现有脚本和习惯失效 | 提供 `sys.*` 系统视图；发版说明给出迁移对照 |
| JDK 25 升级影响第三方依赖或插件 | 编译或运行失败 | 只升服务端；在 macOS 和 Linux 基线上跑完整测试集 |
| 归档任务失败导致 SlateDB 无限增长 | 存储成本上升 | 归档延迟超过阈值时告警；提供手动归档和强制清理命令 |

## 实施计划

分四个阶段，每个阶段单独可发布、可回退；阶段一不依赖技术选型，可以立即开始。

1. **阶段一：抽接口（JDK 21）**
    - 定义 `ConfigStore` / `EventLog`，实现 `SysauxMetaStore`。
    - 改造 `AuditHistoryWriter`、`DefinitionService`、`SchedulerMeta`、dbdesk `MetadataReader`，去掉对 sysaux 的直接 SQL。
    - 验收：现有 `SqlHistoryCoverageTest`、`HistoryQueueTest`、`AuditHistoryPlacementTest`、scheduler 测试全部通过；行为无变化。
2. **阶段二：技术验证与 JDK 25**
    - 服务端模块升 JDK 25，驱动保持 17。
    - 验证 SlateDB Java 绑定：与 DuckDB 同进程稳定性、本地文件系统和 S3 兼容存储下的写入吞吐与延迟、fencing 行为。
    - 验收：压测指标达到预定门槛（见待决问题），否则停在阶段一。
3. **阶段三：`SlateMetaStore` 上线（默认关闭）**
    - 实现节点库、共享库、`sys.*` 系统视图、旧数据迁移。
    - 验收：只读实例上审计和 dbdesk 可用；DuckLake 实例下审计写入不产生 lake 快照；重启后数据完整。
4. **阶段四：归档与切换默认值**
    - 实现 Parquet 归档、保留期、多节点合并查询、共享库写请求转发。
    - `meta_store` 默认值改为 `slatedb`，`sysaux` 后端保留一个大版本后移除。
    - 验收：双节点共享同一仓库存储时，两个节点都能看到对方的审计和同一份 definitions。

自研 lake 元数据层在阶段四之后立项，复用本项目的 SlateDB 封装、单写者机制和运维经验。

## 待决问题

- [ ] 阶段二的压测门槛：审计写入吞吐（条/秒）、配置写入延迟上限、连续运行时长。
- [ ] 多节点时共享库写者如何产生：静态配置指定，还是基于对象存储条件写的租约自动选举。
- [ ] 写请求转发通道：复用现有管理 API，还是新增内部接口。
- [ ] definitions 的分享粒度：只在同一仓库存储内共享，还是另外提供导出/导入文件格式。
- [ ] SlateDB 的 Java 绑定选择：官方绑定的实际状态和 JDK 要求需在阶段二确认，不满足时是否自行用 FFM 封装。
- [ ] 纯内存实例是否仍需要 MetaStore，还是直接用内存 Map 实现。
