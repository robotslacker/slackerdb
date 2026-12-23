# SlackerDB 系统库设计

日期：2026-12-05

## 结论

服务端自己的元数据（`SQL_HISTORY`、`API_HISTORY`、dbdesk 的 `definitions`）从业务库的 `sysaux` schema 迁到一个单独的**系统库**，catalog 名为 `sys`。系统库与业务库分开挂载，且总是以读写方式挂载。

曾评估过 SlateDB 和 EclipseStore。SlateDB 需要升级到 JDK 25，而且它的 Java 绑定还不成熟。单独建一个系统库的方案用现有的 DuckDB / DuckLake 能力就能解决痛点，因此选用这一方案。SlateDB 留到以后自研 lake 元数据层时再考虑；到那时系统 lake 本身也是一个 lake，会随之受益。

## 解决的问题

| 痛点 | 处理 |
| --- | --- |
| 污染业务数据 | 元数据在 `sys` catalog 中，业务库里不再创建 `sysaux` |
| 业务库只读时不可用 | 只读是按 ATTACH 设置的；系统库总是以读写方式挂载，只读实例上照常记录审计、保存定义 |
| DuckLake 下短小读写 | 系统 lake 与业务 lake 分开；审计沿用批量写入（每批最多 1000 条） |
| 定义无法分享 | 定义不再跟着业务库走；DuckLake 模式下放在仓库存储中 |

## 系统库的位置

| 实例模式 | 系统库 |
| --- | --- |
| 本地文件实例 | `<data_dir>/<data>.sysaux.db`；如加密，使用与实例库相同的密钥 |
| 纯内存实例，或未指定 `data` | `ATTACH ':memory:'`，随实例消失 |
| DuckLake，本地元数据文件 | 元数据：同目录、扩展名前加 `_sys`（`meta.ducklake` → `meta_sys.ducklake`）；数据：`<ducklake_path>/_sys/` |
| DuckLake，网络元数据服务（quack / postgres / mysql） | 同一个服务，`METADATA_SCHEMA 'slackerdb_sys'`；数据：`<ducklake_path>/_sys/` |
| 本地文件实例，但 `data_dir` 不可写且系统库文件不存在 | 退回内存系统库，并输出告警 |

本地元数据文件不能复用：同一进程不能把一个 DuckLake 元数据文件挂载两次，DuckDB 会报 `Unique file handle conflict`。

表都建在 `"sys".main` 下：`SQL_HISTORY`、`API_HISTORY`、`definitions`。DuckLake 模式下不建主键，唯一性由应用层保证，与原来的做法一致。

## 挂载时机

- 系统库在 `DBInstance.attachDatabase` 中挂载：实例库挂载成功后紧接着挂系统库；没有 `data` 时直接挂内存系统库。
- 懒加载：系统库是本地文件（含 DuckLake 本地元数据文件）且文件还不存在时，启动时不创建，等到需要写入时才创建并挂载（`DBInstance.ensureSystemDatabase`）：开启 `sql_history` / `data_service_history` 时在启动阶段创建，否则在第一次保存定义时创建。创建之前 `sys` catalog 不存在，读取定义返回空。文件已存在则启动时直接挂载。内存、网络元数据服务、moraine 和集群模式仍在启动时挂载。
- 加密实例在等待密钥期间不挂系统库，拿到密钥、挂载实例库之后再一起挂上。
- 挂载逻辑在 `DBInstance.buildSystemAttachSql`，单元测试见 `SystemDatabaseAttachTest`。

## 不在本次范围内

| 数据 | 原因 |
| --- | --- |
| dbsyncer 的 `v$dbsync_*` | `SyncStateStore` 要求同步位点与目标数据在同一个 DuckDB 事务里提交，必须留在业务库 |
| scheduler 的 `v$scheduler_*` | 现在实际建在 DuckDB 内存主 catalog `memory.sysaux` 下（连接默认 catalog 是 `memory`），不在业务库里，也不持久化。迁入系统库需要先去掉主键以兼容 DuckLake，另行处理 |
| 历史查询 API | 暂不提供；历史数据可直接用 SQL 查询 `sys.main.SQL_HISTORY`、`sys.main.API_HISTORY` |
| 旧数据迁移 | 不考虑兼容：旧的 `<data>.sysaux.SQL_HISTORY` 等表不迁移，也不删除 |

## 影响

- PG 客户端的 catalog 列表里多出 `sys`。
- dbdesk 元数据页过滤掉 `sys` catalog，不展示系统表。
- 只读实例开启 `sql_history` / `data_service_history` 后会照常记录，原来是忽略并告警。

## 后续事项

- [ ] scheduler 元数据迁入系统库（去掉主键、改写 upsert 逻辑），使调度任务在重启后可恢复。
- [ ] 确认 quack 元数据服务支持 `METADATA_SCHEMA`；必要时增加配置项，单独指定系统 lake 的元数据地址。
- [ ] DuckLake 模式下系统 lake 的小文件合并策略，以及审计数据的保留期。
- [ ] 系统库的备份与恢复接入现有 `BackupService`。
