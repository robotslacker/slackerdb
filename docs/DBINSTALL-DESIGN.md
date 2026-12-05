# dbInstall 设计方案（v1）

> 状态：设计稿，待评审。本文只描述设计，不含实现代码。
> 目标读者：实现者，以及今后要基于本框架定制其他产品安装程序的开发人员。

---

## 0. 已对齐的决策

| # | 决策 |
|---|---|
| D1 | 框架层与产品层拆为两个模块：`installer-framework`（通用）与 `dbInstall`（slackerdb 应用）。 |
| D2 | 安装程序内置完整 JDK，不依赖外部 JDK；JDK、WinSW、DuckDB 扩展由**发布者**放入 `resource/` 目录，不进 Maven、不自动下载。 |
| D3 | 多平台发布包由独立脚本根据 `resource/` 目录打包，不使用 Maven profile。`offline-package-maven-plugin` 与本功能无关。 |
| D4 | 集群只支持 Linux，且所有节点 os/arch 必须相同；目标平台不必与安装机平台相同。Windows 只支持本机单机安装（因此 Windows 不涉及 SSH）。 |
| D5 | 只有一种节点：计算节点，且**无状态**。不存在存储节点和控制节点。共享存储（S3 或共享文件系统）和 DuckLake 元数据库（外部 PostgreSQL 或 quack 地址）由客户自行提供，安装器只填写参数并检查连通性。 |
| D6 | **不使用 Inventory**。响应文件就是唯一的状态来源：扩缩容和数据库管理必须提供当前的响应文件，否则不处理。 |
| D7 | SSH 只用密钥认证，不支持口令；不校验主机指纹，连不上就报错。不保存任何 SSH 口令。 |
| D8 | 不强制 root。没有 root 或免密 sudo 权限时，安装器不处理服务注册，最后列出需要 root 执行的脚本和命令，由用户手工执行。 |
| D9 | 不支持终端交互问答。CLI 模式只接受完整的响应文件。 |
| D10 | Web 端不做认证和 token（安装是短时作业）。 |
| D11 | 绿色安装、可重复执行；卸载放到后期。删除数据库默认保留数据。 |
| D12 | 分期：P1 框架核心 + 本机单机 + CLI → P2 Vaadin 向导 → P3 SSH 多节点与集群 → P4 扩缩容与数据库管理。 |

---

## 1. 总体架构

```
                 ┌────────────────────────────┐
  install.sh ──▶ │ InstallerMain (参数分发)     │
  install.bat    └──────┬──────────────┬──────┘
                -f xxx.yaml │              │ 无 -f
                        ▼              ▼
               ┌──────────────┐  ┌────────────────────────┐
               │ CLI Runner   │  │ Web Wizard (Vaadin)     │
               │ (不启动 Spring) │  │ 回答问题 → 生成响应文件   │
               └──────┬───────┘  └──────────┬─────────────┘
                      │   ResponseFile (同一模型)  │
                      ▼                         ▼
               ┌─────────────────────────────────────┐
               │ Engine：Action → Plan → Steps         │
               │  · 每节点一个 Target（Local / SSH）       │
               │  · Check / Step / ServiceManager / Journal │
               │  · ExecutionListener → 控制台 / Web 进度   │
               └─────────────────────────────────────┘
```

原则：

- **Web 只是前端。**Web 向导唯一的产物就是响应文件；点"执行"等价于用这个响应文件跑 CLI，走同一个 Engine。
- **先全部检查，再改动。**所有不修改目标机的工作（连接、平台识别、预检查）对全部节点做完并通过后，才开始改动任何节点。
- **框架不认识 slackerdb。**`installer-framework` 中不出现 dbserver、dbproxy、duckdb 等字样；这些都在 `dbInstall` 里。

---

## 2. 模块划分

```
slackerdb/
├── installer-framework/        # 通用框架（可被其他产品复用）
│   └── org.slackerdb.installer.framework
│       ├── engine/      Engine、Action、Plan、ExecutionListener、并行调度
│       ├── target/      Target、LocalTarget、SshTarget、Platform、Privilege
│       ├── step/        Step 基类与通用 Step（目录、复制解压、模板渲染、标记文件）
│       ├── check/       Check SPI 与通用检查（磁盘、端口、目录权限、OS、命令存在性…）
│       ├── service/     ServiceManager SPI、SystemdServiceManager、WinswServiceManager
│       ├── journal/     Journal（失败清理）
│       ├── response/    响应文件加载/保存/校验、${env:X} 引用解析
│       ├── component/   ComponentManifest（组件树、依赖、必选/可选）
│       ├── payload/     Payload 定位（按平台）
│       ├── cli/         CLI Runner、控制台输出
│       └── ui/          Vaadin 向导框架 + 通用对话框/页面（见第 9 节）
│
├── dbInstall/                  # slackerdb 安装与数据库管理（产品层）
│   ├── src/main/java/org/slackerdb/dbinstall
│   │   ├── DbInstallApplication   注册组件、检查项、Action、向导页
│   │   ├── action/      Install / AddNodes / RemoveNodes / CreateDatabase / DropDatabase / AlterDatabase
│   │   ├── check/       slackerdb 专用检查（glibc、/tmp noexec、共享存储探针…）
│   │   ├── database/    数据库实例模型、参数元数据、配置渲染
│   │   ├── probe/       在节点上执行的探针（用节点上的 JDK + DuckDB 运行）
│   │   └── ui/          产品专用向导页
│   ├── src/main/resources
│   │   ├── components.yaml        组件清单
│   │   ├── parameters.yaml        数据库参数元数据（可改/需重启/只读）
│   │   ├── templates/             conf、systemd unit、WinSW xml 模板
│   │   └── samples/               响应文件示例
│   ├── pack/                       打包脚本与启动脚本（不在 Maven 中）
│   │   ├── pack.sh
│   │   ├── install.sh
│   │   └── install.bat
│   └── resource/                   发布者准备的平台资源（.gitignore，不入库）
```

构建：两个模块都在 Maven reactor 中正常编译（Java 21）。`dbInstall` 用 Vaadin 生产模式 + Spring Boot 打成一个可执行 jar（与 `dbdesk` 技术栈一致，Vaadin 和 Spring Boot 版本沿用根 POM）。**打发布包不经过 Maven**，见第 11 节。

---

## 3. 框架核心抽象

以下是接口草图，用来说明职责，最终签名在实现时细化。

### 3.1 Target —— 统一本机与远程

```java
public interface Target extends AutoCloseable {
    String name();                       // 节点标识（主机名/IP 或 "local"）
    Platform platform();                 // LINUX_X64 / LINUX_AARCH64 / WINDOWS_X64，连接后探测
    Privilege privilege();               // ROOT / SUDO_NOPASSWD / USER / WINDOWS_ADMIN
    ExecResult exec(List<String> cmd, Duration timeout);
    ExecResult execPrivileged(List<String> cmd, Duration timeout); // 无权限时抛 NoPrivilegeException
    void upload(Path local, String remotePath);                   // SFTP / 本地复制
    boolean exists(String path);
    String readText(String path);
    void writeText(String path, String content);
}
```

- `LocalTarget`：Windows 与 Linux 本机安装用，不走 SSH。
- `SshTarget`：基于 Apache MINA SSHD（纯 Java，含 SFTP）。只用密钥认证；主机指纹不校验（`AcceptAll`）；连接失败直接报错（D7）。
- 权限探测：Linux 先看 `id -u`，再试 `sudo -n true`；Windows 本机检查是否为管理员。

### 3.2 Action / Plan / Step

```java
public interface Action<R> {                // R = 该动作对应的响应文件模型
    String name();                          // install / addNodes / createDatabase ...
    void validate(R response, ValidationErrors errors);    // 纯静态校验，不连节点
    Plan plan(R response, PlanContext ctx);                // 生成每个节点的 Check 与 Step 列表
}

public abstract class Step {
    public abstract String id();
    public abstract String describe(StepContext ctx);      // 用于预览与日志
    public abstract void execute(StepContext ctx) throws StepException;
    // 回滚不由各 Step 自己实现，统一通过 Journal（3.5）完成
}
```

`Plan` 的执行顺序固定：

1. **Connect**：并行连接所有节点，探测平台和权限。
2. **Pre-check**：并行执行 `Phase.PRE` 检查，任何 ERROR 都终止，此时目标机没有任何改动。
3. **Execute**：每个节点按顺序执行 Step。节点之间可以并行（`parallelism` 可配，默认 4）。
4. **Post-check**：执行 `Phase.POST` 检查（需要程序到位后才能做的检查，比如共享存储探针）。
5. **Privileged 汇总**：把因为没有权限而跳过的操作汇总成脚本（见第 6 节）。
6. **Report**：按节点给出成功或失败，列出日志路径。

**部分失败的语义：**某个节点失败时，只回滚这个节点本次的 Journal，其他节点不受影响。修正问题后用同一个响应文件重跑即可（幂等，见第 7 节）。

### 3.3 Check —— 检查策略

```java
public interface Check {
    String id();                     // 如 "disk.space"、"port.free"
    Phase phase();                   // PRE / POST
    Severity severity();             // ERROR（阻断）/ WARN（提示，可继续）/ INFO
    boolean appliesTo(CheckContext ctx);   // 按平台、动作、组件过滤
    CheckResult run(CheckContext ctx);     // 结果包含：通过与否、实测值、修复建议
}
```

- 用 `ServiceLoader` 注册，同时也可以在 `DbInstallApplication` 里显式注册。
- 修改检查策略有两种方式：改实现；或者在响应文件 `checks.override` 里把某个 WARN 级检查调成 `ignore`。ERROR 级检查不允许被响应文件跳过。

### 3.4 ServiceManager —— 服务托管扩展口子

```java
public interface ServiceManager {
    boolean supports(Platform p);
    void install(Target t, ServiceSpec spec);   // 存在则更新，不存在则创建
    void uninstall(Target t, String serviceName);
    void start(Target t, String name);  void stop(Target t, String name);
    ServiceStatus status(Target t, String name);
    /** 没有权限时：把上面这些操作渲染成脚本/命令文本，供用户手工执行 */
    PrivilegedScript render(ServiceSpec spec, ServiceOp op);
}

public record ServiceSpec(String name, String description, String user,
                          List<String> command, String workDir,
                          Map<String,String> env, List<String> after,
                          Duration stopTimeout, long limitNofile) {}
```

- `SystemdServiceManager`：生成 `/etc/systemd/system/<name>.service`，`Type=simple`，前台运行，`Restart=on-failure`。
- `WinswServiceManager`：使用 `resource/windows-x64/winsw/` 下的 WinSW 可执行文件，生成 `<name>.xml`。
- 以后要支持 launchd、OpenRC 等，只需新增实现并注册，Action 代码不用改。

### 3.5 Journal —— 失败清理

- 每个节点每次运行写一份 Journal：`<installDir>/.install/journal-<时间戳>.log`。安装目录本身就是本次新建的情况下，先写到安装机本地，建好目录后再同步过去。
- 只记录**本次新建**的对象：`CREATED_DIR`、`CREATED_FILE`、`REGISTERED_SERVICE`。"新建"的判定是：执行前不存在。
- 失败时逆序回滚：注销本次注册的服务、删除本次新建的文件和目录。
- **红线（框架层写死，应用层无法关闭）：**
  - 任何被标记为数据目录的路径（`PathKind.DATA`），无论是否本次新建，都不删除。
  - 删除目录前检查该目录必须是本次 Journal 记录的 `CREATED_DIR`，否则拒绝删除。
- 覆盖已有的程序文件不算"新建"，失败时也不还原。绿色安装的恢复方式是"重新执行"，不是"还原"。

### 3.6 响应文件

- 格式为 YAML（项目里已有 SnakeYAML），映射到强类型模型，校验错误要精确到字段路径。
- 支持 `${env:NAME}` 引用，用于 S3 密钥、元数据库口令等敏感值。Web 向导保存时，如果字段里填的是明文，给出提示。
- 每个 Action 对应一个顶层 `action` 字段。一个响应文件只做一件事。
- 加载时字段必须完整（D9）：缺少必填项直接报错，不做交互补问。

### 3.7 ComponentManifest —— 组件树

`dbInstall/src/main/resources/components.yaml`：

```yaml
components:
  - id: runtime
    name: Java 运行时
    description: 内置 JDK，所有组件依赖它
    required: true
    platforms: [linux-x64, linux-aarch64, windows-x64]
    payload: [jdk/**]
  - id: dbserver
    name: 数据库服务
    description: SlackerDB 核心服务
    required: true
    dependsOn: [runtime]
    payload: [jlib/slackerdb-dbserver-*-standalone.jar, extensions/**, bin/dbserver.*, conf/dbserver.conf]
  - id: dbproxy
    name: 代理服务
    dependsOn: [dbserver]
    payload: [jlib/slackerdb-dbproxy-*.jar, bin/dbproxy.*, conf/dbproxy.conf]
  - id: dbdesk
    name: Web 控制台
    dependsOn: [dbserver]
    payload: [...]
  - id: dbcli
    name: 命令行客户端
    payload: [...]
  - id: tools
    name: 工具
    children:            # 树状层级只用于界面分组
      - id: jdbc-driver
        payload: [jlib/slackerdb-dbdriver-*.jar]
```

框架负责的规则：勾选组件时自动勾选它的依赖；必选组件不能取消勾选；不能取消一个被其他已选组件依赖的组件。Web 树和 CLI 校验用的是同一套规则。

角色（role）在框架里保留为可选字段（`roles: [...]`），slackerdb 不使用。

---

## 4. 目录约定

### 4.1 发布者准备的 `resource/`（不入库）

```
dbInstall/resource/
├── linux-x64/
│   ├── jdk/                       # 完整 JDK，必须有 bin/java
│   └── extensions/                # DuckDB 扩展，保持 DuckDB 的原生目录结构
│       └── v<duckdb版本>/linux_amd64/*.duckdb_extension
├── linux-aarch64/
│   ├── jdk/
│   └── extensions/v<duckdb版本>/linux_arm64/...
└── windows-x64/
    ├── jdk/
    ├── winsw/WinSW-x64.exe
    └── extensions/v<duckdb版本>/windows_amd64/...
```

`pack.sh` 打包前会校验：`jdk/bin/java` 存在；扩展目录不为空；扩展的版本目录与 dbserver 打包的 DuckDB 版本一致（不一致直接失败）；Windows 平台存在 WinSW。

### 4.2 发布包结构（解压后）

```
slackerdb-installer-<ver>-<host>/
├── install.sh | install.bat
├── installer/
│   └── dbinstall.jar               # 安装器本身（与平台无关）
├── payload/
│   ├── common.tar.gz               # 与平台无关的部分：jlib/bin/conf/docs/LICENSE（来自 release 产出的 dist）
│   ├── linux-x64.tar.gz            # 该平台的 jdk + extensions
│   └── linux-aarch64.tar.gz        # （可选，按打包参数决定包含哪些平台）
├── samples/                        # 响应文件示例
└── README.txt
```

- `<host>` 表示**运行安装器的平台**。安装器本身用 `payload/<host>` 里的 JDK 运行，用时临时解压到 `.runtime/`，不在包里重复存放一份 JDK。
- Linux 包用 `tar.gz`（保留执行权限），Windows 包用 `zip`。
- Windows 包只包含 `windows-x64` payload（D4）。Linux 包可以包含一个或多个 Linux 平台的 payload。

### 4.3 节点上的安装目录

```
<installDir>/                     # 例如 /opt/slackerdb
├── .installed                    # 标记文件：版本、平台、组件列表、安装时间（YAML）
├── .install/                     # journal、每次运行的日志、生成的 root 脚本
├── jdk/
├── jlib/  bin/  extensions/  plugins/  docs/
├── conf/                         # 产品自带的配置模板（只作为参考，运行时不读）
├── databases/
│   └── <dbname>/                 # 每个数据库实例一个目录
│       ├── dbserver.conf  dbproxy.conf  dbdesk.conf
│       ├── jvm.env               # SLACKERDB_JAVA_OPTS 等
│       └── instance.yaml         # 实例元信息：类型、组件、端口、创建时间
├── service/                      # 生成的 systemd unit / WinSW xml（注册时复制到系统位置）
└── logs/<dbname>/
```

数据目录由用户指定，**建议不要放在 `installDir` 下面**。如果放在下面，`PathKind.DATA` 标记同样会保护它。

---

## 5. 动作（Action）与流程

所有动作共享 `deployment` 段，描述"装在哪里"。每次执行都必须提供这一段（D6）。

### 5.1 响应文件示例

```yaml
apiVersion: dbinstall/v1
action: install                 # install | addNodes | removeNodes | createDatabase | dropDatabase | alterDatabase

deployment:
  mode: cluster                 # local | cluster（Windows 只能是 local）
  platform: linux-x64           # 集群所有节点必须是这个平台，连接后核对
  installDir: /opt/slackerdb
  components: [runtime, dbserver, dbproxy, dbdesk, dbcli]
  ssh:                          # 只在 cluster 模式下使用
    user: slacker               # 也是服务的运行用户（见第 6 节）
    port: 22
    privateKey: ~/.ssh/id_ed25519
  nodes:
    - 10.0.0.11
    - 10.0.0.12
  shared:                       # 只在 cluster 模式下使用，且必填
    storage:
      type: s3                  # s3 | fs
      path: s3://lake-bucket/slackerdb/
      endpoint: http://10.0.0.50:9000
      region: us-east-1
      accessKey: ${env:S3_ACCESS_KEY}
      secretKey: ${env:S3_SECRET_KEY}
    metadata:
      url: "postgres:dbname=lake host=10.0.0.60 port=5432"
      password: ${env:LAKE_META_PASSWORD}
  options:
    parallelism: 4

checks:
  override:
    selinux.enforcing: ignore   # 只能用于 WARN 级检查
```

数据库相关动作在此基础上增加 `database` 段：

```yaml
action: createDatabase
deployment: { ... 同上 ... }
database:
  name: sales
  type: cluster-lake            # standalone | standalone-lake | cluster-lake
  nodes: [10.0.0.11, 10.0.0.12] # 省略表示全部节点；standalone 类型只能写 1 个
  server:
    port: 4309
    portX: 4310
    dataDir: /data/slackerdb/sales     # standalone / standalone-lake 使用
    memoryLimit: 8G
    jvmOpts: "-Xms8g -Xmx8g"
    params:                     # 其余 dbserver.conf 参数，键名与 conf 一致，按 parameters.yaml 校验
      threads: 8
  proxy:
    enabled: true
    port: 4320
  desk:
    enabled: true
    port: 8080
```

### 5.2 各动作流程

| 动作 | 主要 Step | 约束 |
|---|---|---|
| **install** | 创建 installDir → 上传并解压 `common` 和 `<platform>` payload → 按组件裁剪 → 写 `.installed` → POST 检查 | **不注册服务**，服务属于数据库实例。可重复执行（见第 7 节）。 |
| **addNodes** | 参数是当前响应文件加新节点列表。对新节点执行 install，然后从一个已有节点（参考节点）读取 `databases/*/instance.yaml` 和 conf，在新节点上复建 `cluster-lake` 实例并注册服务 | 新节点平台必须与 `deployment.platform` 一致。执行后**输出更新后的响应文件**（`<原名>.new.yaml`）。 |
| **removeNodes** | 停止并注销被移除节点上的所有实例服务，删除 installDir（只删除带 `.installed` 标记的目录） | 移除后每个 `cluster-lake` 数据库至少保留 1 个节点。数据目录不动。输出更新后的响应文件。 |
| **createDatabase** | 端口和名称冲突检查 → 渲染 `databases/<name>/` → 注册服务 → 按 server、proxy、desk 的顺序启动 → 健康检查 | `cluster-lake` 的 storage 和 metadata 取自 `deployment.shared`，`ducklake_path` 为 `<storage.path>/<dbname>/`。 |
| **dropDatabase** | 停止服务 → 注销服务 → 把 `databases/<name>/` 改名为 `databases/.dropped/<name>-<时间戳>/` | **数据一律保留**（D11）。可以只在部分节点上删除，但剩余节点数要么是 0（删除整个库），要么不少于 1。 |
| **alterDatabase** | 按 `parameters.yaml` 校验 → 改写所有相关节点上的 conf → 提示重启 | 只读参数（存储相关）不允许修改。不自动重启，只列出重启命令。 |

**为什么没有 Inventory 也能扩缩容：**节点上的 `databases/` 目录就是该节点自己的配置。addNodes 从参考节点复制配置，removeNodes 只操作被移除的节点。全局拓扑由用户保存的响应文件描述，安装器每次执行后都输出最新的响应文件，请用户妥善保存。

### 5.3 数据库参数元数据（parameters.yaml）

```yaml
- key: data_dir
  mutability: readonly           # readonly | restart | online
  appliesTo: [standalone, standalone-lake]
- key: ducklake_meta
  mutability: readonly
- key: ducklake_path
  mutability: readonly
- key: memory_limit
  mutability: restart
  type: size
- key: threads
  mutability: restart
  type: int
  min: 1
```

Web 页面和 CLI 校验都由这份元数据驱动。新增参数只需要改这个文件，参数说明从 `dbserver.conf` 的注释整理而来。

---

## 6. 服务启停与权限策略

**运行用户（统一）：**
- Linux：服务以 SSH 登录用户运行（本机安装时就是执行 `install.sh` 的用户）。安装目录和数据目录都归这个用户所有，不需要 chown，因此安装本身永远不需要 root。
- Windows：服务以 LocalSystem 运行。

**unit 形态（Linux）：**

```ini
[Unit]
Description=SlackerDB server (sales)
After=network-online.target

[Service]
Type=simple
User=slacker
WorkingDirectory=/opt/slackerdb
EnvironmentFile=/opt/slackerdb/databases/sales/jvm.env
ExecStart=/opt/slackerdb/jdk/bin/java $SLACKERDB_JAVA_OPTS -jar jlib/slackerdb-dbserver-standalone.jar --conf databases/sales/dbserver.conf start
Restart=on-failure
TimeoutStopSec=60
LimitNOFILE=65536

[Install]
WantedBy=multi-user.target
```

- 必须以**前台方式**运行（`daemon=false`）。实现前要先确认 dbserver、dbproxy、dbdesk 都支持前台运行，以及停止时的优雅退出语义。
- proxy 和 desk 的 unit 用 `After=` 加 `Wants=` 依赖同一实例的 server。
- 服务命名：`slackerdb-<db>-server`、`slackerdb-<db>-proxy`、`slackerdb-<db>-desk`。

**权限分流（D8）：**

| 节点权限 | 行为 |
|---|---|
| ROOT / SUDO_NOPASSWD | 直接安装 unit，执行 `daemon-reload`、`enable --now` |
| USER | 生成 `<installDir>/.install/root-actions-<时间戳>.sh`（内容幂等）。结束时汇总输出"请在以下节点上以 root 执行：`sudo sh /opt/slackerdb/.install/root-actions-xxx.sh`"，同时列出脚本里的具体命令 |
| Windows 非管理员 | 同理，生成 `root-actions-<时间戳>.bat`，提示以管理员身份运行 |

没有服务托管时也能用：`bin/*.sh` 仍可手工启动，这一点与现有发行包保持一致。

**启动后的健康检查：**在超时时间内能连上 server 的端口即视为成功。失败时取最后 50 行服务日志写入报告。

---

## 7. 绿色安装与可重复执行

| 对象 | 规则 |
|---|---|
| installDir 不存在 | 新建，记入 Journal |
| installDir 存在且有 `.installed` | 允许覆盖程序文件（jdk/jlib/bin/extensions），更新标记 |
| installDir 存在、不为空、且没有 `.installed` | **拒绝**，ERROR |
| `.installed` 里的平台与本次不同 | **拒绝**，ERROR |
| `conf/` 模板 | 每次覆盖（只作参考） |
| `databases/<db>/` | install 和 addNodes 不覆盖；只有 createDatabase、alterDatabase 会写 |
| 服务注册 | 存在就更新，不存在就创建 |
| 数据目录 | 永远不删除，不覆盖已有文件 |

同一个响应文件重复执行，结果一致。createDatabase 遇到同名实例且配置一致时跳过；配置不一致时报错，提示改用 alterDatabase。

---

## 8. JDK 策略

- **安装器自身**：`install.sh` / `install.bat` 只使用包里 `payload/<host>` 解压出的 JDK，不查找 `JAVA_HOME` 或 PATH。
- **产品运行时**：使用 `<installDir>/jdk`。systemd unit 和 WinSW 配置里都写绝对路径。
- **`bin/*.sh` 启动脚本**：查找顺序改为 `SLACKERDB_JAVA_HOME` → `<APP_HOME>/jdk` → `JAVA_HOME` → `java`。安装后的目录里一定有 `jdk/`，所以实际上固定使用内置 JDK。保留后两项回退，是为了让不带 JDK 的现有 dist zip 继续可用。这是对现有脚本的**唯一改动**。

---

## 9. Web 向导与通用对话框（installer-framework/ui）

**向导框架：**
- `WizardPage<M>`：绑定响应文件模型的一部分，提供 `validate()` 和 `isApplicable(model)`（用于条件跳页）。
- `Wizard`：页面导航、页面级校验、最后一页为"摘要/预览"，内容包括 YAML 预览和 Plan 预览。
- 保存与加载响应文件：浏览器下载、上传，或填写服务端路径。

**通用页面与组件（产品层直接复用）：**

| 组件 | 用途 |
|---|---|
| `NodeListPage` | 节点增删、SSH 参数，"测试连接"后显示平台和权限 |
| `ComponentTreePage` | 基于 ComponentManifest 的勾选树，联动依赖和必选 |
| `DirectoryField` | 服务端路径输入，带存在性和可写性校验（浏览器无法浏览远端文件系统，因此不做文件选择器） |
| `CheckResultPage` | 按节点和检查项的结果表格，显示 ERROR/WARN 并给出修复建议 |
| `ExecutionPage` | 按节点显示进度和实时日志（通过 Vaadin Push 订阅 ExecutionListener） |
| `SummaryPage` | 成功/失败汇总、root 脚本提示、下载更新后的响应文件 |
| `Dialogs` 工具类 | `confirm`、`confirmByTyping(name)`（危险操作需输入名称确认）、`error(msg, details)`、`info` |

**slackerdb 产品向导：**
- 安装：模式 → 节点 → 组件 → 目录 → 共享存储与元数据 → 检查 → 执行。
- 创建数据库：节点 → 类型 → proxy → server → desk → 检查 → 执行。
- 删除数据库、修改配置：各自一个短向导。

**启动方式：**Web 默认监听 `0.0.0.0:8088`（可用 `--port` 修改），控制台打印本机所有 IP 对应的访问地址。有图形环境时自动打开浏览器（Linux 看 `DISPLAY`，Windows 用 `start`）。

---

## 10. 检查项（slackerdb）

| ID | 阶段 | 级别 | 说明 |
|---|---|---|---|
| `os.platform` | PRE | ERROR | 节点平台与 `deployment.platform` 一致；集群内所有节点平台相同；包里有对应的 payload |
| `os.glibc` | PRE | ERROR | glibc 版本满足 DuckDB 原生库的要求（阈值写在配置里） |
| `dir.install` | PRE | ERROR | 第 7 节的目录规则；父目录可写 |
| `dir.data` | PRE | ERROR | 数据目录可创建、可写 |
| `disk.space` | PRE | ERROR | 安装目录剩余空间 ≥ payload 解压大小 × 1.5 |
| `mem.total` | PRE | WARN | 物理内存 ≥ 堆 + memory_limit + 余量 |
| `port.free` | PRE | ERROR | 端口在节点上未被监听（`ss -ltn`），且与本节点其他实例的配置不冲突 |
| `tmp.noexec` | PRE | WARN | `/tmp` 挂载了 noexec 时，提示必须设置 `temp_dir` |
| `ulimit.nofile` | PRE | WARN | 打开文件数 < 65536 |
| `selinux.enforcing` | PRE | WARN | SELinux 状态 |
| `time.sync` | PRE | WARN（集群） | 各节点之间的时钟偏差 |
| `privilege` | PRE | INFO | 显示权限级别，以及是否会生成 root 脚本 |
| `shared.fs.visibility` | POST | ERROR（集群 + fs） | 节点 A 写入的探针文件，节点 B 能读到；做完后删除探针 |
| `shared.probe` | POST | ERROR（集群） | 在每个节点上**用安装好的 JDK + DuckDB + 离线扩展**执行探针：`ATTACH` DuckLake 元数据库，对共享存储写入并读回探针文件 |

`shared.probe` 走的就是真实运行路径，一次就能验证元数据库连通性、S3/共享存储读写，以及离线扩展是否齐全，因此安装器不需要引入 S3 SDK。探针文件统一放在 `<storage.path>/_install_probe/` 下。

---

## 11. 多平台发布包构建

```
# 1. 正常构建（产生 release 的 dist zip 和 dbinstall.jar）
mvn -q clean package

# 2. 发布者准备 dbInstall/resource/<平台>/...（见 4.1）

# 3. 打包
dbInstall/pack/pack.sh --host linux-x64 --targets linux-x64,linux-aarch64
dbInstall/pack/pack.sh --host linux-aarch64 --targets linux-aarch64
dbInstall/pack/pack.sh --host windows-x64            # Windows 只打 windows-x64
```

`pack.sh` 的步骤：

1. 校验 `resource/` 的完整性（见 4.1），找到 `release/target` 下的 dist zip 和 `dbInstall/target/dbinstall.jar`。
2. 把 dist zip 转成 `payload/common.tar.gz`；把每个 target 的 `jdk` 和 `extensions` 打成 `payload/<target>.tar.gz`。
3. host 平台的 payload 必须在包中（安装器要用其中的 JDK 运行），不在 targets 里时自动加入。
4. 复制 `install.sh` / `install.bat`、`samples/`，生成 `SHA256SUMS`。
5. 输出到 `dist/slackerdb-installer-<ver>-<host>.tar.gz|zip`。

`pack.sh` 只依赖 `bash`、`tar`、`zip`/`unzip`、`sha256sum`（macOS 上用 `shasum`），在 Linux 和 macOS 上都能运行。

---

## 12. 启动脚本

**install.sh（要点）：**

```bash
#!/usr/bin/env bash
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
HOST="$(detect_platform)"                    # uname -s / -m → linux-x64 | linux-aarch64
RT="$HERE/.runtime/$HOST"
[ -x "$RT/jdk/bin/java" ] || { mkdir -p "$RT"; tar -xzf "$HERE/payload/$HOST.tar.gz" -C "$RT" jdk; }
exec "$RT/jdk/bin/java" -jar "$HERE/installer/dbinstall.jar" --package-home "$HERE" "$@"
```

- 参数：`-f|--response-file <yaml>`（CLI 模式）、`--port <n>`（Web 模式）、`--dry-run`（只做连接、检查和计划预览，不做改动）。
- 退出码：0 成功；1 校验或检查失败（未做改动）；2 执行失败（已回滚失败节点）；3 部分节点失败。
- `install.bat` 逻辑相同：用 PowerShell `Expand-Archive`，或直接附带已解压的 `.runtime`。由于 Windows 包是 zip，可以在打包时直接放入解压好的 JDK，省掉运行时解压。

---

## 13. 扩展指南（给后续开发者）

| 需求 | 做法 |
|---|---|
| 新增组件 | 往 `components.yaml` 加一项，把文件放进 payload（dist 或 resource）；如果需要额外步骤，实现一个 `Step`，并在对应 Action 的 `plan()` 中挂上 |
| 新增或修改检查 | 实现 `Check` 并注册；调整级别直接改实现；现场豁免只能针对 WARN 级，写在 `checks.override` |
| 新增服务托管方式 | 实现 `ServiceManager` 并注册 |
| 新增动作 | 实现 `Action<R>` 和对应的响应文件模型，可选增加向导页 |
| 新增数据库参数 | 修改 `parameters.yaml` |
| 用框架做别的产品的安装器 | 新建一个类似 `dbInstall` 的模块，依赖 `installer-framework`，提供自己的 Application、components.yaml、Action、检查项和页面；复用 `pack.sh` 的结构 |

---

## 14. 分期交付

| 期 | 内容 | 验收 |
|---|---|---|
| P1 | 框架核心（Target-Local、Engine、Check、Step、Journal、响应文件、ComponentManifest、systemd/WinSW）、install 动作的本机部分、CLI、`pack.sh`、`install.sh/bat`、JDK 脚本改动 | Linux/Windows 本机用响应文件完成安装；重复执行结果一致；故意制造失败后，只清理本次新建的目录 |
| P2 | Vaadin 向导框架与通用页面、slackerdb 安装向导、响应文件保存与加载 | Web 生成的响应文件可以直接用于 CLI |
| P3 | SshTarget、集群 install、共享存储与元数据探针、root 脚本汇总 | 2 节点 Linux 集群（含跨平台：x64 安装机 → aarch64 节点） |
| P4 | createDatabase、dropDatabase、alterDatabase、addNodes、removeNodes | 第 5.2 节的所有约束都有测试覆盖 |

---

## 15. 尚需确认的小问题

1. **敏感值**：S3 密钥、元数据库口令最终总要写进节点上的 `dbserver.conf`。在响应文件里推荐用 `${env:X}` 引用，但如果用户填了明文，也照常保存（只给出提示）。这样可以吗？
2. **dbdesk 归属**：按原需求，dbdesk 跟随数据库实例，每个库一个控制台和一个端口。是否要改成每个节点一个控制台？
3. **前台运行**：systemd 方案依赖 dbserver、dbproxy、dbdesk 支持前台运行（`daemon=false`）。P1 开始时我会先核实；如果有模块不支持，需要补充这个能力。
