# dbInstall —— SlackerDB 安装器

基于 [installer-framework](https://gitee.com/RobotSlacker/javatools) **1.1.0**（独立仓库，坐标 `org.robotslacker.tools:installer-framework`，版本由根 `pom.xml` 的 `installer-framework.version` 决定；使用手册见其中 `installer-framework/docs/USER-GUIDE.md`）的 SlackerDB 安装与管理程序，设计见
[docs/DBINSTALL-DESIGN.md](../docs/DBINSTALL-DESIGN.md)。同一个程序完成全新安装和之后的全部管理操作，
由响应文件的 `operation` 决定（D2：一个响应文件只做一件事）：

| operation | 做什么 | 执行的节点 |
|---|---|---|
| `install` | 安装程序（含 JDK、离线扩展）；选了 dbdesk 时注册 `slackerdb-desk`；集群时在每个节点上探测共享存储与元数据库 | 全部 |
| `addNodes` | 新节点上安装程序，并复建参考节点上的全部 cluster-lake 库；输出 `<原名>.new.yaml` | `cluster.addNodes` |
| `removeNodes` | 注销被移除节点上的全部服务、删除安装目录（数据保留）；输出 `<原名>.new.yaml` | `cluster.removeNodes` |
| `createDatabase` | 生成 `databases/<库>/`，注册并启动 `slackerdb-<库>-server`（和 `-proxy`） | `database.nodes`，缺省全部 |
| `dropDatabase` | 注销服务，配置移到 `databases/.dropped/<库>-<时间>/`，数据一律保留 | `database.dropNodes`，缺省全部 |
| `alterDatabase` | 改 conf / instance.yaml / 服务参数，不重启，给出重启命令 | 全部（没有该库的节点跳过） |

示例响应文件在 [samples/](samples/)，`install.sh --print-sample` 输出包含全部字段的样例。

## 代码结构

```
src/main/java/org/slackerdb/dbinstall/
├── DbInstallApp.java        页面顺序；版本取自 dbinstall.properties（构建时写入）
├── Keys / Operation / DbType / Targets
├── pages/                   每页按 operation 决定是否显示
│   OperationPage → (DeploymentModePage → NodesPage) → DbTargetPage → DbComponentsPage
│   → SharedStoragePage → ConsolePage → DeploymentInfoPage → AddNodesPage / RemoveNodesPage
│   → DatabasePage → DbServerPage → ProxyPage → DbCheckPage → SummaryPage → DbInstallPage → DbFinishPage
├── actions/                 每个动作按 operation 决定是否执行（DbInstallPage 里的顺序即执行顺序）
├── checks/                  tmp.noexec、console.port、db.ports；OpCheck 让通用检查只在安装程序时执行
├── model/                   Instance（instance.yaml）、Inventory（读节点上的 databases/）、Parameters、SharedSettings
└── config/                  ConfFiles（生成 dbserver.conf / dbproxy.conf）、KvEditor（保留注释地改 conf）、DeskProfiles
src/main/resources/
├── components.yaml          组件清单（显示名在消息文件 component.<id>.name）
├── parameters.yaml          数据库参数元数据：新增参数只改这里和消息文件里的 param.<key>.help
├── probe/SharedProbe.java   在节点上用安装好的 JDK + DuckDB + 离线扩展执行的探针（单文件源码程序）
└── i18n/messages*.properties
```

节点上的布局（设计 4.3）：`databases/<库>/{instance.yaml,dbserver.conf,dbproxy.conf}`、`node/dbdesk.env`、
`node/dbdesk-profiles.json`、`service/`、`logs/<库>/`。`instance.yaml` 是实例在该节点上的唯一事实源
（不含任何敏感值），没有全局 Inventory（D6）。
cluster-lake 库在共享元数据库中各用一个 schema：`instance.yaml` 的 `metadataSchema`（新建时 = 库名），写入
`dbserver.conf` 的 `ducklake_metadata_schema`（dbserver 的系统 lake 随之用 `slackerdb_sys_<库名>`）。没有这一项的
`instance.yaml`（修复前创建的库）保持不设置，createDatabase 在更多节点上建同一个库时沿用已有节点的值。

## 安全要点

- 共享存储密钥、元数据库口令用密码字段：保存的响应文件里不写明文，可以写 `${env:变量名}`（D13）。
- 含口令的 `dbserver.conf`（`ducklake_meta`）和含 S3 凭据的服务环境变量文件 `service/<服务>.env` 权限为 600；
  S3 凭据不写进 systemd unit（unit 在 /etc 下，644）。
- 探针的凭据通过一个 600 权限的临时文件传入，不出现在命令行上，用完即删。
- 数据目录、共享存储和元数据库中的数据，任何操作都不删除（D11）。

## 构建、测试与打包

```bash
# installer-framework 在 javatools 仓库，先安装一次（<javatools> 为其检出目录，需要包含 1.1.0）
mvn -f <javatools>/pom.xml install -Dvaadin.skip=true

# 测试（离线；-Dvaadin.skip 跳过前端构建）
mvn -o test -pl dbInstall -Dvaadin.skip=true
# Windows 平台路径/服务 XML 由 DbInstallTest.windowsInstallAndCreate 覆盖；
# 真实 Windows 本机安装/建库/改库/删库已用 LocalTarget 手工验证（非管理员时服务命令写入 .bat）

# 安装器 jar：dbInstall/target/dbinstall.jar
mvn -pl dbInstall -am package -DskipTests

# 离线安装包（需要先构建 dist/slackerdb-dist_<版本>.zip，并准备 resource/）
<javatools>/installer-framework/pack/pack.sh --conf pack/pack.conf --host linux-x64 --targets linux-x64,linux-aarch64
```

`resource/`（不入库）由发布者准备：

```
dbInstall/resource/
├── linux-x64/{jdk/, extensions/v<DuckDB版本>/linux_amd64/*.duckdb_extension}
├── linux-aarch64/{jdk/, extensions/v<DuckDB版本>/linux_arm64/...}
└── windows-x64/{jdk/, winsw/WinSW-x64.exe, extensions/v<DuckDB版本>/windows_amd64/...}
```

`pack/pack-hook.sh` 从 dbserver 的 jar 识别 DuckDB 版本，扩展目录版本不一致、缺少 httpfs / ducklake /
postgres_scanner / autocomplete 时打包失败（可以用 `DUCKDB_VERSION=x.y.z` 指定版本）。
`autocomplete` 给 dbDesk 的 SQL 控制台用（补全的 `sql_auto_complete`、格式化的 `duckdb_format_sql`）；
服务端缺它时 dbDesk 的补全退回只用 information_schema，格式化按钮置灰。

## 与设计文档的差异

| 设计 | 实现 | 原因 |
|---|---|---|
| 响应文件 `action:` + `deployment:` 段 | `operation:`，部署信息在框架的 `install.*`、`shared.*`、`console.*` | 响应文件结构由框架的字段（key = 变量 = 响应文件路径）决定 |
| `databases/<库>/jvm.env` | JVM 参数放在服务的环境变量里（systemd：`service/<服务>.env`；WinSW：xml） | 由框架的服务托管统一生成，S3 凭据也走同一处 |
| `shared.fs.visibility` POST 检查失败即回滚、做完删除探针 | 完成页提示（不回滚）；探针文件保留在 `<storage.path>/_install_probe/` | 各节点探针是独立执行的，可见性只能在全部节点完成后核对 |
| `time.sync` 检查 | 未实现 | 需要比较各节点时钟，框架目前没有跨节点检查 |
| `mem.total` 按堆 + memory_limit 计算、`disk.space` 按 payload × 1.5 | 固定阈值：内存 8GB（警告）、磁盘 2GB | 安装时还没有数据库实例 |
| S3 `url_style` 等更多 S3 选项 | 只支持 DuckDB httpfs 读取的环境变量（AWS_*、DUCKDB_S3_ENDPOINT、DUCKDB_S3_USE_SSL） | dbserver 没有 S3 secret 配置项 |
| 管理操作时部署页面隐藏 | 模式、节点、目录页仍显示（管理操作检查已有安装） | 需要用它们连接节点 |

已知限制：

- 代理通过组播发现后端（`advertise_address` = `listener_address`，缺省 `239.255.66.66:<服务端口>`），节点之间需要允许组播。
- addNodes 时新节点的组件沿用响应文件中的 `install.components`（与原有节点一致）。
- 测试中的“集群节点”共用本机文件系统，多节点场景只检查各节点的结果和命令；SSH 集群需要实机验证。
- Windows 本机安装/建库/改库/删库已用真实 `LocalTarget` 验证（非管理员时服务注册命令写入 root `.bat`）。
  WinSW 服务本身还没有在真实 Windows 服务管理器里注册/启动过；Windows 上敏感文件仍依赖目录 ACL，
  `writePrivate` 没有像 POSIX 那样显式设置 600。
- Windows 的 dbdesk/数据库服务路径、WinSW XML 由 `DbInstallTest.windowsInstallAndCreate` 覆盖；
  真实 Windows 的共享存储探针不属于支持范围（集群只支持 Linux 节点）。
