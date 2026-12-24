# ChangeLog

## 0.2.3 (2026-12-24)

### 重点更新

- **多节点集群**：多个 dbserver 共享一份 DuckLake 数据，每个节点都能读写。元数据库可以用 moraine（放在对象存储上，自动选主和换主）、PostgreSQL 或 Quack。
- **安装程序 dbInstall**：Web 向导或响应文件安装单机和集群，可同时部署 silo 对象存储，支持建库、增删节点和卸载。
- **Flink 写入 dbflink-sinker**：Flink 2.x 的 exactly-once 写入，支持追加和按主键更新。
- **数据同步 dbsyncer**：支持 MySQL 8.4（GTID 续传）和 PostgreSQL 18，可以在集群中运行，换主后自动续传。
- **dbDesk 控制台**：仪表板和门户设计器、组件联动、SQL 补全，新增数据服务、数据同步和 MCP 页面。
- **MCP**：数据服务自动成为 MCP 工具，参数可以声明类型和说明。
- **客户端兼容性**：改进 PostgreSQL JDBC、DBeaver、psycopg2/3、psqlODBC 和 postgres_fdw 的支持。

### 升级注意

- 系统库文件由 `<库名>.sys.db` 改为 `<库名>.sysaux.db`，需要写入时才创建；旧文件中的内容不会自动迁移。
- dbDesk 旧格式的仪表板和门户定义不能继续使用，需要重新创建。
- 单独的“MCP 服务”注册已取消，`mcp_config` 中的 `services` 段会被忽略，请改用数据服务。
- dbsyncer 的 PostgreSQL 源库必须是 PostgreSQL 18。

### Highlights

- **Multi-node clusters**: several dbservers share one DuckLake and every node can read and write. The metadata database can be moraine (on object storage, with automatic election and failover), PostgreSQL or Quack.
- **dbInstall**: installs single machines and clusters from a web wizard or a response file, optionally with silo object storage; also creates databases, adds and removes nodes, and uninstalls.
- **dbflink-sinker**: an exactly-once sink for Flink 2.x, append or upsert by primary key.
- **dbsyncer**: MySQL 8.4 (resumes by GTID) and PostgreSQL 18 sources; runs in a cluster and resumes after a failover.
- **dbDesk**: dashboard and portal designers, linked widgets, SQL completion, and new pages for data services, data sync and MCP.
- **MCP**: data services become MCP tools automatically; their parameters can declare types and descriptions.
- **Client compatibility**: better support for PostgreSQL JDBC, DBeaver, psycopg2/3, psqlODBC and postgres_fdw.

### Upgrade notes

- The system database file is now `<name>.sysaux.db` instead of `<name>.sys.db` and is only created when something has to be written. The contents of an old file are not migrated.
- Dashboards and portals in the old dbDesk format no longer work and have to be created again.
- The separate "MCP service" registry is gone and the `services` section of `mcp_config` is ignored; use data services instead.
- dbsyncer requires PostgreSQL 18 for PostgreSQL sources.
