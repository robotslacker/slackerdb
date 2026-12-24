# dbInstall 设计方案（v1）

> 状态：设计稿，待评审。本文只描述设计，不含实现代码。
> 目标读者：实现者，以及今后要基于本框架定制其他产品安装程序的开发人员。
> 框架能力清单与开发手册见 `installer-framework/README.md`（框架已实现，以代码和该手册为准）。
> 术语：**终端**指命令行 / headless 方式（`install.sh -f`）；**控制台**专指 `dbdesk`。

---

## 0. 已对齐的决策

| # | 决策 |
|---|---|
| D1 | 框架层与产品层拆为两个模块：`installer-framework`（通用）与 `dbInstall`（slackerdb 应用）。 |
| D2 | 安装程序内置完整 JDK，不依赖外部 JDK；JDK、WinSW、DuckDB 扩展由**发布者**放入 `resource/` 目录，不进 Maven、不自动下载。 |
| D3 | 多平台发布包由独立脚本根据 `resource/` 目录打包，不使用 Maven profile。`offline-package-maven-plugin` 与本功能无关。 |
| D4 | 集群节点可以是 Linux 或 Windows 10+（2026-12-20 起），平台可以不同（2026-12-23 起，安装包里要有每个平台的程序）。单机部署也可以有多个节点；每个节点有自己的操作系统、登录方式和程序目录，逐个添加。Linux 与 Windows 混合的集群只能用 S3。Windows 节点通过 OpenSSH 安装，见 `installer-framework/docs/USER-GUIDE.md` 第 8 节；Windows 上的共享文件系统写 UNC 路径（服务以 LocalSystem 运行，看不到映射的盘符）。 |
| D5 | 只有一种节点：计算节点，且**无状态**。不存在存储节点和控制节点。共享存储（S3 或共享文件系统）由客户自行提供，或者由安装器在选中的计算节点上部署 silo（2026-12-24 起，见 D5a）。DuckLake 元数据库可以选 moraine（缺省，放在共享存储上，不需要数据库服务）、PostgreSQL、Quack（外部服务，由客户提供），或 SQLite、DuckDB（节点上的文件，只能一个节点）；安装器只填写参数并检查连通性（2026-12-23 起）。 |
| D6 | **不使用 Inventory**。响应文件就是唯一的状态来源：扩缩容和数据库管理必须提供当前的响应文件，否则不处理。 |
| D7 | SSH 用密钥（可带口令）或密码认证（2026-12-20 起支持密码）；不校验主机指纹，连不上就报错。密码与私钥口令是敏感值，不写进保存的响应文件。 |
| D8 | 不强制 root。没有 root 或免密 sudo 权限时，安装器不处理服务注册，最后列出需要 root 执行的脚本和命令，由用户手工执行。 |
| D9 | 不支持终端交互问答。CLI 模式只接受完整的响应文件；Web 可以加载不完整的响应文件，继续填写（见 3.6）。 |
| D10 | Web 端不做认证和 token（安装是短时作业）。 |
| D11 | 绿色安装、可重复执行；卸载放到后期。删除数据库默认保留数据。 |
| D12 | 分期：P1 框架核心 + 本机单机 + CLI → P2 Vaadin 向导 → P3 SSH 多节点与集群 → P4 扩缩容与数据库管理。 |
| D5a | silo（pgsty/silo，MinIO 分支）由安装器部署为服务 `slackerdb-silo`：可以装在全部或部分节点，每个节点一个或多个目录；安装包里没有 silo 时不能选。布局记录在 `node/silo.conf`，安装后不能改变，装有 silo 的节点不能移除。各节点都启动后才等待集群可用并建存储桶（框架的 `setWaitForAllNodes`）。silo 多目录时缺省拒绝与系统盘同一文件系统的目录，安装器用 `MINIO_ROOTDRIVE_THRESHOLD_SIZE=1` 关闭这个限制。不支持 TLS。Access Key / Secret Key 第一次部署时缺省 `admin` / `12345678`，沿用缺省 Secret Key 要二次确认（终端加 `--yes`）；已部署过的节点没有缺省值，避免误改口令。每个 silo 节点都有控制台，完成页逐个节点列出。 |
| D5b | `install` 可以一并创建一个数据库（`database.create`，Web 缺省勾选，终端缺省不创建，以前的响应文件行为不变）。摘要页的 `service.start` 决定 dbdesk、数据库和代理是否立即启动，silo 总是启动。端口统一由一个检查项 `ports` 在改动前核对，一次列出全部冲突。 |
| D13 | 明文敏感值（S3 密钥、元数据库口令等）**不写入**保存的响应文件；加载时必须由用户补上（填明文或 `${env:X}`）。 |
| D14 | `dbdesk` 是节点级服务，每个节点一个，在 install 时配置和注册；不跟随数据库实例。**每个节点的 dbdesk 只连接本节点的数据库实例**，连接信息由安装器维护（见 6.1）。 |
| D15 | dbserver、dbproxy、dbdesk 都支持前台运行，统一以前台方式交给 systemd / WinSW 托管。 |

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
               │  · ExecutionListener → 终端 / Web 进度     │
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
│   ├── org.slackerdb.installer.framework
│   │   ├── engine/      Engine、Action、Plan、ExecutionListener、并行调度
│   │   ├── target/      Target、LocalTarget、SshTarget、Platform、Privilege
│   │   ├── step/        Step 基类与通用 Step（目录、复制解压、模板渲染、标记文件）
│   │   ├── check/       Check SPI 与通用检查（磁盘、端口、目录权限、OS、命令存在性…）
│   │   ├── service/     ServiceManager SPI、SystemdServiceManager、WinswServiceManager
│   │   ├── journal/     Journal（失败清理）
│   │   ├── response/    响应文件加载/保存/校验、${env:X} 引用解析
│   │   ├── component/   ComponentManifest（组件树、依赖、必选/可选）
│   │   ├── payload/     Payload 定位（按平台）
│   │   ├── cli/         CLI Runner、终端输出
│   │   ├── ui/          Vaadin 向导框架 + 通用对话框/页面（见第 9 节）
│   │   └── testing/     TempDirTarget、ActionTester（供产品写测试）
│   └── pack/            通用打包脚本与启动脚本模板（不在 Maven 中）
│       ├── pack.sh
│       ├── install.sh.tmpl
│       └── install.bat.tmpl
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
│   ├── pack/                       产品打包配置（不在 Maven 中）
│   │   ├── pack.conf               产品名、jar、dist、必需文件清单
│   │   └── pack-hook.sh            产品专有校验（DuckDB 扩展版本等）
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
- `SshTarget`：基于 JSch（`com.github.mwiede:jsch`，与 dbcli 同一依赖，含 SFTP）。密钥（可带口令）或密码认证；主机指纹不校验（`StrictHostKeyChecking=no`）；连接失败直接报错（D7）。远程 Windows 10+ 节点（OpenSSH Server）的命令走 PowerShell，见 `installer-framework/docs/DEV-GUIDE.md` 第 7 节。
- 权限探测：Linux 先看 `id -u`，再试 `sudo -n true`；Windows 本机检查是否为管理员。

### 3.2 Action / Plan / Step

```java
public interface Action<S extends ActionSpec> {   // S = 该动作对应的响应文件模型
    String name();                                // install / addNodes / createDatabase ...
    ActionInfo info();                            // 显示名、首页分组、说明、是否基于已有部署
    Class<S> specType();
    default void validate(S spec, ValidationErrors errors) {}   // 跨字段业务规则，不连节点
    Plan plan(S spec, PlanContext ctx);                          // 生成每个节点的 Check 与 Step 列表
    default S updatedSpec(S spec, RunReport report) { return null; }  // 加减节点后的新模型
}

public abstract class Step {
    public abstract String id();
    public abstract String describe(PlanContext ctx);      // 用于预览与日志，不访问目标机
    public abstract void execute(StepContext ctx);         // 失败抛 StepException
    // 回滚不由各 Step 自己实现，统一通过 Journal（3.5）完成
}
```

（以上为已实现的接口，完整用法见 `installer-framework/README.md`。）

`Plan` 的执行顺序固定：

1. **Connect**：并行连接所有节点，探测平台和权限。
2. **Pre-check**：并行执行 `Phase.PRE` 检查，任何 ERROR 都终止，此时目标机没有任何改动。
3. **Execute**：每个节点按顺序执行 Step。节点之间可以并行（`parallelism` 可配，默认 4）。
4. **Post-check**：执行 `Phase.POST` 检查（需要程序到位后才能做的检查，比如共享存储探针）。
5. **Privileged 汇总**：把因为没有权限而跳过的操作汇总成脚本（见第 6 节）。
6. **Report**：按节点给出成功或失败，列出日志路径。

**中止：**用户中止时，等当前 Step 结束后停止，并按 Journal 回滚未完成节点的本次改动；已完成的节点保持不变。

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
- `WinswServiceManager`：使用 `resource/windows_amd64/winsw/` 下的 WinSW 可执行文件，生成 `<name>.xml`。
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
- 每个 Action 对应一个顶层 `action` 字段。一个响应文件只做一件事。

**敏感值（D13）：**

- 模型里用 `@Secret` 标注敏感字段。字段值可以是明文，也可以是 `${env:NAME}` 引用。
- **保存时**：`${env:NAME}` 引用原样保存（它不是密钥本身）；明文一律不写入，该字段写成空值，并加注释：
  ```yaml
  secretKey: ""   # 敏感值未保存：请填写明文或 ${env:NAME} 后重新加载
  ```
- 这条规则适用于所有输出的响应文件，包括 Web 保存、摘要页下载，以及 addNodes、removeNodes 执行后输出的 `<原名>.new.yaml`。
- **加载时**：空的敏感字段按"缺失"处理。CLI 直接报错；Web 把它标为待填项。
- 敏感值的明文永远不出现在日志、计划预览和摘要页 YAML 预览中，一律显示为 `******`。

**完整与不完整的响应文件（D9）：**

| | CLI（`-f`） | Web（加载） |
|---|---|---|
| 格式错误（YAML 语法错、类型不对、取值越界、`apiVersion` 或 `action` 不对） | 报错，退出码 1 | 拒绝加载，逐条列出错误 |
| 缺少必填项（包括空的敏感字段） | 报错，退出码 1，列出全部缺失项，并提示"不完整的响应文件只能在 Web 向导中加载" | **允许加载**，已填写的值带入各页 |
| 未知字段（多半是拼写错误） | 报错，退出码 1 | 忽略并给出警告 |

- 实现上分两层校验：**格式校验**只检查已出现的字段，两种模式都执行；**完整性校验**（必填项）只在 CLI 执行，或在 Web 进入摘要页前执行。
- Web 加载不完整文件后：所有字段都已通过校验的页面标为已完成（✓），直接跳到**第一个有缺失或错误的页面**；文件完整时直接跳到摘要页。
- Web 可以随时保存，保存的内容可以不完整。不完整的文件头部写一行注释：`# 状态：不完整（缺少 N 项），只能在 Web 向导中加载`。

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
└── <平台>/
    ├── jdk/                       # 完整 JDK，必须有 bin/java（bin/java.exe）
    ├── extensions/                # *.duckdb_extension
    ├── silo/                      # 可选：silo 发行包的内容
    └── winsw/WinSW-x64.exe        # 只有 windows_amd64 需要
```

`<平台>` 是 `linux_amd64`、`linux_arm64`、`windows_amd64`。`pack.sh` 打包前会校验：必需的文件齐全；扩展文件里记录的版本和平台与 dbserver 打包的 DuckDB、所在目录一致。打包时整理成 `extensions/v<版本>/<平台>/`。详见 `dbInstall/docs/PACKAGING.md`。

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
- 包里可以包含任意平台组合的 payload（`--targets`；host 平台总会加入）。一个包通常带 host 平台再加上各节点的平台，例如 `--host linux-x64 --targets windows-x64`。

### 4.3 节点上的安装目录

```
<installDir>/                     # 例如 /opt/slackerdb
├── .installed                    # 标记文件：版本、平台、组件列表、安装时间（YAML）
├── .install/                     # journal、每次运行的日志、生成的 root 脚本
├── jdk/
├── jlib/  bin/  extensions/  plugins/  docs/
├── conf/                         # 产品自带的配置模板（只作为参考，运行时不读）
├── node/                         # 节点级服务的配置（目前只有 dbdesk）
│   ├── dbdesk.env                # DBDESK_PORT、JVM 参数（dbdesk 没有 conf 文件，端口走环境变量）
│   └── dbdesk-profiles.json      # dbdesk 的连接列表，安装器维护本机实例的条目（见 6.1）
├── databases/
│   └── <dbname>/                 # 每个数据库实例一个目录
│       ├── dbserver.conf  dbproxy.conf
│       ├── jvm.env               # SLACKERDB_JAVA_OPTS 等
│       └── instance.yaml         # 实例元信息：类型、组件、端口、创建时间
├── service/                      # 生成的 systemd unit / WinSW xml（注册时复制到系统位置）
└── logs/                        # logs/desk/ 与 logs/<dbname>/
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
  mode: cluster                 # 本节是设计时的写法，现在的写法见 dbInstall/samples/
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
      type: s3                  # silo | s3 | fs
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

console:                        # dbdesk，每个节点一个；只在 components 包含 dbdesk 时需要
  port: 8080
  jvmOpts: "-Xms1g -Xmx1g"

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
```

### 5.2 各动作流程

| 动作 | 主要 Step | 约束 |
|---|---|---|
| **install** | 创建 installDir → 上传并解压 `common` 和 `<platform>` payload → 按组件裁剪 → 写 `.installed` → POST 检查 → 选了 dbdesk 时：写 `node/dbdesk.env`，按本节点已有的数据库实例同步 `node/dbdesk-profiles.json` → 注册并启动 `slackerdb-desk` → 健康检查 | 除 dbdesk 外不注册服务，数据库服务属于数据库实例。可重复执行（见第 7 节）。 |
| **addNodes** | 参数是当前响应文件加新节点列表。对新节点执行 install（包括 dbdesk），然后从一个已有节点（参考节点）读取 `databases/*/instance.yaml` 和 conf，在新节点上复建 `cluster-lake` 实例并注册服务 | 新节点平台必须与 `deployment.platform` 一致。执行后**输出更新后的响应文件**（`<原名>.new.yaml`）。 |
| **removeNodes** | 停止并注销被移除节点上的所有服务（数据库实例和 dbdesk），删除 installDir（只删除带 `.installed` 标记的目录） | 移除后每个 `cluster-lake` 数据库至少保留 1 个节点；节点上有单机类型（standalone / standalone-lake）的数据库时拒绝移除，需先删除该库。数据目录不动。输出更新后的响应文件。 |
| **createDatabase** | 端口和名称冲突检查 → 渲染 `databases/<name>/` → 注册服务 → 按 server、proxy 的顺序启动 → 健康检查 → 在本节点 dbdesk 的连接列表中加入该实例 | `cluster-lake` 的 storage 和 metadata 取自 `deployment.shared`，`ducklake_path` 为 `<storage.path>/<dbname>/`。 |
| **dropDatabase** | 停止服务 → 注销服务 → 从本节点 dbdesk 的连接列表中移除该实例 → 把 `databases/<name>/` 改名为 `databases/.dropped/<name>-<时间戳>/` | **数据一律保留**（D11）。可以只在部分节点上删除，但剩余节点数要么是 0（删除整个库），要么不少于 1。 |
| **alterDatabase** | 按 `parameters.yaml` 校验 → 改写所有相关节点上的 conf → 端口有变化时同步更新 dbdesk 连接列表 → 提示重启 | 只读参数（存储相关）不允许修改。不自动重启，只列出重启命令。 |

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

- 统一以**前台方式**运行（`daemon=false`，D15）。实现时要核对停止时的优雅退出语义，与 `TimeoutStopSec` 对齐。
- proxy 的 unit 用 `After=` 加 `Wants=` 依赖同一实例的 server。
- 服务命名：
  - 数据库实例：`slackerdb-<db>-server`、`slackerdb-<db>-proxy`
  - 节点级：`slackerdb-desk`（每个节点一个，D14）

**权限分流（D8）：**

| 节点权限 | 行为 |
|---|---|
| ROOT / SUDO_NOPASSWD | 直接安装 unit，执行 `daemon-reload`、`enable --now` |
| USER | 生成 `<installDir>/.install/root-actions-<时间戳>.sh`（内容幂等）。结束时汇总输出"请在以下节点上以 root 执行：`sudo sh /opt/slackerdb/.install/root-actions-xxx.sh`"，同时列出脚本里的具体命令 |
| Windows 非管理员 | 同理，生成 `root-actions-<时间戳>.bat`，提示以管理员身份运行 |

没有服务托管时也能用：`bin/*.sh` 仍可手工启动，这一点与现有发行包保持一致。

**启动后的健康检查：**在超时时间内能连上 server 的端口即视为成功。失败时取最后 50 行服务日志写入报告。


### 6.1 dbdesk 的连接管理（D14）

dbdesk 只连接本节点的数据库实例。它现有的连接列表机制（`DbDeskProfileStore`，JSON 文件，可用 `-Ddbdesk.profiles.file` 指定路径）可以直接复用，**不需要修改 dbdesk 代码**：

- **文件位置固定在节点上：**服务启动参数加 `-Ddbdesk.profiles.file=<installDir>/node/dbdesk-profiles.json`，不再依赖运行用户的 `~/.slackerdb/`。
- **由安装器维护本机实例的条目：**每个数据库实例对应一条，格式如下：

  | 字段 | 取值 |
  |---|---|
  | alias | `<dbname>` |
  | host | `127.0.0.1` |
  | databasePort | 该实例 server 的 `port` |
  | managementPort | 该实例的 `port_x` |
  | database | `<dbname>` |

  用户打开本节点的 dbdesk，就能直接从列表里选择本机的数据库连接，不用手工填写。
- **维护时机：**createDatabase 时添加；dropDatabase 时删除；alterDatabase 修改端口时更新；install 和 addNodes 时按节点上 `databases/*/instance.yaml` 全量对齐一次，保证幂等。
- **只动自己的条目：**安装器只处理"alias 等于本节点某个实例名，且 host 为 `127.0.0.1`"的条目。用户在 dbdesk 里自己添加的其他连接一律保留。
- **写入方式：**与 dbdesk 相同，先写临时文件再原子替换，避免和 dbdesk 自己保存连接历史时冲突。实现时要核实 dbdesk 是否缓存这个文件：如果有缓存，就在完成页提示刷新页面或重启 `slackerdb-desk`。
- **不加连接限制：**安装器只负责预置本机连接，不改动 dbdesk 本身，也不在 dbdesk 里禁止连接其他主机。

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
| `node/dbdesk.env` | install 每次按响应文件重写（只含安装器管理的变量） |
| `node/dbdesk-profiles.json` | 只增删改安装器管理的条目（6.1），用户自己添加的连接保留 |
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

**向导框架（已实现，API 见 `installer-framework/README.md` 第 2.8 节）：**
- `WizardPage`：声明负责的响应文件路径（`paths()`），用 `PageForm` 按路径绑定字段；"下一步"时框架校验本页路径。
- `Wizard.create().page(p).page(p, 条件)`：条件页、导航；框架自动追加"环境检查"（预演）和"摘要"（Plan 与 YAML 预览）。
- 首页、执行页、完成页由框架提供；保存与加载响应文件通过浏览器下载、上传。

**通用页面与组件（产品层直接复用）：**

| 组件 | 用途 |
|---|---|
| `StandardPages.deploymentMode()` | 本机/集群、节点平台 |
| `StandardPages.nodes()` | SSH 参数、节点列表，"测试连接"后显示平台和权限 |
| `StandardPages.components()` | 基于 ComponentManifest 的勾选树，联动依赖和必选，显示体积 |
| `StandardPages.installDir()` | 安装目录（节点上的路径，不做文件选择器） |
| `StandardPages.deploymentInfo()` | 管理类动作：只读显示加载的部署段 |
| 环境检查页（自动） | 按节点和检查项的结果表格，ERROR/WARN 与处理建议 |
| 执行页 / 完成页（框架） | 各节点进度和实时日志（Vaadin Push）；结果、root 脚本命令、下载日志和更新后的响应文件 |
| 字段 | `PortField`、`SizeField`、`PathField`、`SecretField`、`HostListField`、`ParameterGrid` |
| `Dialogs` 工具类 | `confirm`、`confirmByTyping`（危险操作需输入名称确认）、`error`、`info` |

**slackerdb 产品向导：**
- 安装：模式 → 节点 → 组件 → 目录 → 共享存储与元数据 → 控制台（dbdesk）→ 检查 → 摘要 → 执行 → 完成。
- 创建数据库：部署信息 → 名称与类型 → 数据库服务 → 代理 → 检查 → 摘要 → 执行 → 完成。
- 删除数据库、修改配置：各自一个短向导。

**启动方式：**Web 默认监听 `0.0.0.0:8088`（可用 `--port` 修改），在终端打印本机所有 IP 对应的访问地址。有图形环境时自动打开浏览器（Linux 看 `DISPLAY`，Windows 用 `start`）。

### 9.1 界面原型（线框图）

> 线框图只表达布局、字段和交互规则，不代表最终视觉。风格：浅色背景、单一强调色、无装饰图片。
> 中文按双宽字符对齐，建议用等宽字体查看。

**统一布局与交互约定**

- 顶栏：产品名 +“加载响应文件 / 保存响应文件”。保存的内容是当前已填写的部分，可以不完整，便于中途存档；明文敏感值不保存（D13）。加载不完整的文件时，已填完的页面标为 ✓，直接跳到第一个未填完的页面（见 3.6）。
- 左侧：步骤导航。`✓` 已完成，`●` 当前，`○` 未到，`-` 当前模式下跳过（比如本机模式跳过“节点”和“共享存储”，没选 dbdesk 时跳过“控制台”）。只能回到已完成的步骤，不能跳到前面没做过的步骤。
- 底栏：`[取消] [上一步] [下一步 >]`。本页校验不通过时“下一步”不可用，错误显示在对应字段下方。
- 状态符号：`✓` 通过，`⚠` 警告（可继续），`✗` 错误（阻断），`ⓘ` 说明。
- 控件记法：`[ 文本 ]` 输入框，`[ 值 v ]` 下拉框，`(*)/( )` 单选，`[x]/[ ]` 复选，`[#]` 必选（不可取消），`[-]` 部分选中，`[按钮]` 按钮。

#### 9.1.1 首页

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                                      [加载响应文件] │
├──────────────────────────────────────────────────────────────────────────────────────────┤
│                                                                                          │
│ 请选择要执行的操作                                                                       │
│                                                                                          │
│ 部署                                                                                     │
│   ( ) 全新安装          在本机或一组 Linux 节点上安装程序                                │
│   ( ) 添加节点          向现有集群添加计算节点（需要当前响应文件）                       │
│   ( ) 删除节点          从现有集群移除计算节点（需要当前响应文件）                       │
│                                                                                          │
│ 数据库管理（需要当前响应文件）                                                           │
│   ( ) 创建数据库                                                                         │
│   ( ) 删除数据库                                                                         │
│   ( ) 修改数据库配置                                                                     │
│                                                                                          │
│ 提示：右上角“加载响应文件”也接受不完整的文件，加载后跳到第一个未填完的页面；             │
│       文件完整时直接跳到摘要页。                                                         │
│                                                                                          │
├──────────────────────────────────────────────────────────────────────────────────────────┤
│                                                                                 [开始 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

#### 9.1.2 全新安装

**① 部署模式**：Windows 上也可以选集群。目标平台下拉框只列出安装包里实际带有 payload 的平台。

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                       [加载响应文件] [保存响应文件] │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 全新安装       │ 部署模式                                                                │
│  ● 1 部署模式  │                                                                         │
│  ○ 2 节点      │ (*) 本机单机     在当前机器上安装                                       │
│  ○ 3 组件      │ ( ) 集群         通过 SSH 安装到一组平台相同的节点（Linux 或 Windows）  │
│  ○ 4 目录      │                                                                         │
│  ○ 5 共享存储  │ 目标平台   [ linux-x64          v ]                                     │
│  ○ 6 控制台    │            本安装包包含：linux-x64, linux-aarch64                       │
│  ○ 7 环境检查  │            本机模式下自动识别为当前平台，不可修改                       │
│  ○ 8 摘要      │                                                                         │
│  ○ 9 执行      │ 安装后服务运行用户：当前登录用户（集群模式为 SSH 用户）                 │
│  ○ 10 完成     │                                                                         │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                             [取消]  [上一步]  [下一步 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**② 节点**（仅集群）：添加节点后自动测试连接，显示探测到的平台和权限。普通用户权限只给警告，不阻断（D8）。

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                       [加载响应文件] [保存响应文件] │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 全新安装       │ 节点                                                                    │
│  ✓ 1 部署模式  │                                                                         │
│  ● 2 节点      │ SSH 连接（只支持密钥认证，不校验主机指纹）                              │
│  ○ 3 组件      │   用户名   [ slacker        ]     端口 [ 22   ]                         │
│  ○ 4 目录      │   私钥     [ ~/.ssh/id_ed25519                  ]                       │
│  ○ 5 共享存储  │            （安装器所在机器上的路径）                                   │
│  ○ 6 控制台    │                                                                         │
│  ○ 7 环境检查  │ 节点列表                        [+ 添加]  [批量粘贴...]                 │
│  ○ 8 摘要      │   ┌──────────────┬─────────────┬───────────────┬─────────────┬──────┐   │
│  ○ 9 执行      │   │ 主机         │ 状态        │ 平台          │ 权限        │      │   │
│  ○ 10 完成     │   ├──────────────┼─────────────┼───────────────┼─────────────┼──────┤   │
│                │   │ 10.0.0.11    │ ✓ 已连接    │ linux-x64     │ 免密 sudo   │ [删] │   │
│                │   │ 10.0.0.12    │ ✓ 已连接    │ linux-x64     │ 普通用户 ⚠  │ [删] │   │
│                │   │ 10.0.0.13    │ ✗ 连接超时  │ -             │ -           │ [删] │   │
│                │   └──────────────┴─────────────┴───────────────┴─────────────┴──────┘   │
│                │                                           [测试全部连接]                │
│                │ ⚠ 10.0.0.12 无 root/免密 sudo：服务注册时将生成脚本，                   │
│                │   由您以 root 手工执行                                                  │
│                │ ✗ 所有节点连接成功且平台一致后才能进入下一步                            │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                   [取消]  [上一步]  [下一步 >]（不可用） │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**③ 组件**：左侧是组件树，右侧显示当前选中组件的说明。依赖联动规则见 3.7。

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                       [加载响应文件] [保存响应文件] │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 全新安装       │ 组件                            已选 5 项，约 612 MB                    │
│  ✓ 1 部署模式  │                                                                         │
│  ✓ 2 节点      │ ┌─ 组件树 ───────────────────┐ ┌─ 说明 ───────────────────────┐         │
│  ● 3 组件      │ │ [#] Java 运行时      必选  │ │ 代理服务（dbproxy）          │         │
│  ○ 4 目录      │ │ [#] 数据库服务       必选  │ │                              │         │
│  ○ 5 共享存储  │ │ [x] 代理服务               │ │ 对外提供统一连接入口，       │         │
│  ○ 6 控制台    │ │ [x] Web 控制台             │ │ 转发到本节点数据库服务。     │         │
│  ○ 7 环境检查  │ │ [ ] 命令行客户端           │ │                              │         │
│  ○ 8 摘要      │ │ [-] 工具                   │ │ 依赖：数据库服务             │         │
│  ○ 9 执行      │ │     [x] JDBC 驱动          │ │ 大小：35 MB                  │         │
│  ○ 10 完成     │ │     [ ] 示例插件           │ │                              │         │
│                │ └────────────────────────────┘ └──────────────────────────────┘         │
│                │                                                                         │
│                │ 图例：[#] 必选  [x] 已选  [ ] 未选  [-] 部分选中                        │
│                │ 勾选组件时自动勾选其依赖；被依赖的组件不能取消                          │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                             [取消]  [上一步]  [下一步 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**④ 目录**：点“检查”后逐个节点给出结果。目录规则见第 7 节。

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                       [加载响应文件] [保存响应文件] │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 全新安装       │ 安装目录                                                                │
│  ✓ 1 部署模式  │                                                                         │
│  ✓ 2 节点      │ 安装目录  [ /opt/slackerdb                    ]  [检查]                 │
│  ✓ 3 组件      │                                                                         │
│  ● 4 目录      │   ✓ 10.0.0.11   目录不存在，将新建                                      │
│  ○ 5 共享存储  │   ✓ 10.0.0.12   已有本程序安装（0.2.3），将覆盖程序文件                 │
│  ○ 6 控制台    │                                                                         │
│  ○ 7 环境检查  │   其他可能的结果：                                                      │
│  ○ 8 摘要      │   ✗ 目录非空，且不是本程序的安装目录（无 .installed）                   │
│  ○ 9 执行      │   ✗ 已有安装的平台与本次不同                                            │
│  ○ 10 完成     │   ✗ 父目录不可写                                                        │
│                │                                                                         │
│                │ ⓘ 数据目录在“创建数据库”时设置；本程序不会删除数据目录。                │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                             [取消]  [上一步]  [下一步 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**⑤ 共享存储与元数据库**（仅集群）

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                       [加载响应文件] [保存响应文件] │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 全新安装       │ 共享存储与元数据库（仅集群模式，由您自行提供）                          │
│  ✓ 1 部署模式  │                                                                         │
│  ✓ 2 节点      │ 共享存储                                                                │
│  ✓ 3 组件      │   类型       (*) S3 兼容   ( ) 共享文件系统（各节点挂载相同路径）       │
│  ✓ 4 目录      │   路径       [ s3://lake-bucket/slackerdb/              ]               │
│  ● 5 共享存储  │   Endpoint   [ http://10.0.0.50:9000                    ]               │
│  ○ 6 控制台    │   Region     [ us-east-1      ]                                         │
│  ○ 7 环境检查  │   AccessKey  [ ${env:S3_ACCESS_KEY}                     ]               │
│  ○ 8 摘要      │   SecretKey  [ ${env:S3_SECRET_KEY}                     ]               │
│  ○ 9 执行      │                                                                         │
│  ○ 10 完成     │ DuckLake 元数据库                                                       │
│                │   连接串     [ postgres:dbname=lake host=10.0.0.60 port=5432 ]          │
│                │   口令       [ ${env:LAKE_META_PASSWORD}                ]               │
│                │                                                                         │
│                │ ⓘ 明文敏感值不会保存到响应文件，重新加载时需要补填；                    │
│                │   写成 ${env:变量名} 的引用会原样保存                                   │
│                │ ⓘ 连通性在程序复制完成后，在每个节点上用 DuckDB 实际探测                │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                             [取消]  [上一步]  [下一步 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**⑥ 控制台**（仅勾选了 dbdesk 时出现，D14）

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                       [加载响应文件] [保存响应文件] │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 全新安装       │ 控制台（dbdesk，每个节点一个）                                          │
│  ✓ 1 部署模式  │                                                                         │
│  ✓ 2 节点      │   只有在“组件”页勾选了 Web 控制台时才出现此页                           │
│  ✓ 3 组件      │                                                                         │
│  ✓ 4 目录      │   端口       [ 8080  ]   ✓ 所有节点空闲                                 │
│  ✓ 5 共享存储  │   JVM 参数   [ -Xms1g -Xmx1g                  ]                         │
│  ● 6 控制台    │                                                                         │
│  ○ 7 环境检查  │   服务名：slackerdb-desk（安装时在每个节点注册并启动）                  │
│  ○ 8 摘要      │                                                                         │
│  ○ 9 执行      │ ⓘ 每个节点的控制台只连接本节点的数据库实例；                            │
│  ○ 10 完成     │   创建数据库时自动加入它的连接列表，无需手工填写                        │
│                │ ⓘ 节点无 root 权限时，服务注册写入 root 脚本，完成页列出                │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                             [取消]  [上一步]  [下一步 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**⑦ 环境检查**：进入本页时自动执行安装前检查。

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                       [加载响应文件] [保存响应文件] │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 全新安装       │ 环境检查                  [重新检查]   [x] 只显示有问题的项             │
│  ✓ 1 部署模式  │                                                                         │
│  ✓ 2 节点      │ ┌────────────┬────────────────┬───────┬────────────────────────────┐    │
│  ✓ 3 组件      │ │ 节点       │ 检查项         │ 级别  │ 结果                       │    │
│  ✓ 4 目录      │ ├────────────┼────────────────┼───────┼────────────────────────────┤    │
│  ✓ 5 共享存储  │ │ 10.0.0.11  │ 全部 11 项     │       │ ✓ 通过                     │    │
│  ✓ 6 控制台    │ │ 10.0.0.12  │ ulimit.nofile  │ WARN  │ 当前 1024，建议 >= 65536   │    │
│  ● 7 环境检查  │ │            │ privilege      │ INFO  │ 普通用户，服务需手工注册   │    │
│  ○ 8 摘要      │ └────────────┴────────────────┴───────┴────────────────────────────┘    │
│  ○ 9 执行      │                                                                         │
│  ○ 10 完成     │ 汇总：0 ERROR · 1 WARN · 1 INFO                                         │
│                │                                                                         │
│                │ 安装后检查（复制完成后自动执行）：                                      │
│                │   shared.probe          元数据库 + 共享存储读写 + 离线扩展              │
│                │   shared.fs.visibility  （共享文件系统时）跨节点可见性                  │
│                │                                                                         │
│                │ 存在 ERROR 时“下一步”不可用；WARN 可在响应文件中设为 ignore             │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                             [取消]  [上一步]  [下一步 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**⑧ 摘要**：左侧是执行计划（来自 `Plan`），右侧是响应文件预览。离开向导执行前，最后一次保存的机会在这里。

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                       [加载响应文件] [保存响应文件] │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 全新安装       │ 摘要                              [保存响应文件]  [预演]                │
│  ✓ 1 部署模式  │                                                                         │
│  ✓ 2 节点      │ ┌─ 执行计划 ───────────────┐ ┌─ 响应文件预览 ─────────────────┐         │
│  ✓ 3 组件      │ │ 节点 10.0.0.11           │ │ apiVersion: dbinstall/v1       │         │
│  ✓ 4 目录      │ │  1 创建 /opt/slackerdb   │ │ action: install                │         │
│  ✓ 5 共享存储  │ │  2 上传 payload  186 MB  │ │ deployment:                    │         │
│  ✓ 6 控制台    │ │  3 解压并按组件裁剪      │ │   mode: cluster                │         │
│  ✓ 7 环境检查  │ │  4 写入 .installed       │ │   platform: linux-x64          │         │
│  ● 8 摘要      │ │  5 安装后检查            │ │   installDir: /opt/slackerdb   │         │
│  ○ 9 执行      │ │ 节点 10.0.0.12           │ │   nodes:                       │         │
│  ○ 10 完成     │ │  1 覆盖程序文件          │ │     - 10.0.0.11                │         │
│                │ │  2-5 同上                │ │     - 10.0.0.12                │         │
│                │ └──────────────────────────┘ │   ...                          │         │
│                │                              └────────────────────────────────┘         │
│                │                                                                         │
│                │ “预演”= --dry-run：只连接、检查、生成计划，不做任何改动                 │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                           [取消]  [上一步]  [开始执行 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**⑨ 执行**：各节点进度和实时日志通过 Vaadin Push 推送。浏览器关闭后执行不中断，重新打开会回到本页。

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                                                     │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 全新安装       │ 执行中      总进度 [############--------]  60%                          │
│  ✓ 1 部署模式  │                                                                         │
│  ✓ 2 节点      │ ┌────────────┬───────────┬────────────────────────────────────┐         │
│  ✓ 3 组件      │ │ 节点       │ 状态      │ 当前步骤                           │         │
│  ✓ 4 目录      │ ├────────────┼───────────┼────────────────────────────────────┤         │
│  ✓ 5 共享存储  │ │ 10.0.0.11  │ ● 执行中  │ 3/5 解压并按组件裁剪               │         │
│  ✓ 6 控制台    │ │ 10.0.0.12  │ ✓ 完成    │ 5/5                                │         │
│  ✓ 7 环境检查  │ └────────────┴───────────┴────────────────────────────────────┘         │
│  ✓ 8 摘要      │                                                                         │
│  ● 9 执行      │ 日志  [10.0.0.11 v]                            [下载日志]               │
│  ○ 10 完成     │ ┌─────────────────────────────────────────────────────────────┐         │
│                │ │ 14:02:11 上传 payload/linux-x64.tar.gz 186 MB OK            │         │
│                │ │ 14:02:30 解压到 /opt/slackerdb ...                          │         │
│                │ │ 14:02:41 删除未选组件：dbcli                                │         │
│                │ │                                                             │         │
│                │ └─────────────────────────────────────────────────────────────┘         │
│                │ ⓘ 中止：当前步骤结束后停止，并回滚未完成节点的本次改动                  │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                                                   [中止] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**⑩ 完成**

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                                                     │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 全新安装       │ ✓ 安装完成（2/2 个节点成功）                                            │
│  ✓ 1 部署模式  │                                                                         │
│  ✓ 2 节点      │ 控制台 slackerdb-desk                                                   │
│  ✓ 3 组件      │   ✓ 10.0.0.11   已注册并启动   http://10.0.0.11:8080                    │
│  ✓ 4 目录      │   ⚠ 10.0.0.12   无 root 权限，服务尚未注册，请执行：                    │
│  ✓ 5 共享存储  │      sudo sh /opt/slackerdb/.install/root-actions-20261205-1402.sh      │
│  ✓ 6 控制台    │                                                                         │
│  ✓ 7 环境检查  │ 请保存最新的响应文件：扩缩容和数据库管理都需要它。                      │
│  ✓ 8 摘要      │ ⓘ 明文敏感值不会写入文件，再次加载前请补上     [下载响应文件]           │
│  ✓ 9 执行      │                                                                         │
│  ● 10 完成     │ 日志：各节点 /opt/slackerdb/.install/run-20261205-1402.log              │
│                │ 下一步：数据库服务需要通过“创建数据库”创建。                            │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                               [返回首页]  [创建数据库 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

#### 9.1.3 数据库管理与扩缩容

这几类操作的第 1 步相同，都是“部署信息”页：必须加载当前部署的响应文件（D6），然后连接节点，并读出各节点上现有的数据库。

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                       [加载响应文件] [保存响应文件] │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 创建数据库     │ 部署信息：加载当前部署的响应文件（必需）                                │
│  ● 1 部署信息  │                                                                         │
│  ○ 2 名称与类型│ [上传文件...]   或安装器所在机器的路径                                  │
│  ○ 3 数据库服务│ [ /root/slackerdb-cluster.yaml             ]  [读取]                    │
│  ○ 4 代理      │                                                                         │
│  ○ 5 环境检查  │ ✓ 已读取：集群 · linux-x64 · /opt/slackerdb · 2 个节点                  │
│  ○ 6 摘要      │   10.0.0.11 ✓ 已连接      10.0.0.12 ✓ 已连接                            │
│  ○ 7 执行      │                                                                         │
│  ○ 8 完成      │ 现有数据库（从各节点 databases/ 目录读取）                              │
│                │ ┌──────────┬───────────────┬────────────────────────┬─────────┐         │
│                │ │ 数据库   │ 类型          │ 节点                   │ 状态    │         │
│                │ ├──────────┼───────────────┼────────────────────────┼─────────┤         │
│                │ │ sales    │ cluster-lake  │ 10.0.0.11, 10.0.0.12   │ 运行中  │         │
│                │ │ ops      │ standalone    │ 10.0.0.11              │ 已停止  │         │
│                │ └──────────┴───────────────┴────────────────────────┴─────────┘         │
│                │                                                                         │
│                │ ⓘ 所有数据库管理和扩缩容操作都从这一页开始                              │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                             [取消]  [上一步]  [下一步 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**创建数据库：名称与类型**

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                       [加载响应文件] [保存响应文件] │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 创建数据库     │ 名称与类型                                                              │
│  ✓ 1 部署信息  │                                                                         │
│  ● 2 名称与类型│ 数据库名称  [ sales        ]   ✓ 名称可用                               │
│  ○ 3 数据库服务│                                                                         │
│  ○ 4 代理      │ 数据库类型                                                              │
│  ○ 5 环境检查  │   ( ) 单机分析      本地 DuckDB 文件，单节点                            │
│  ○ 6 摘要      │   ( ) 单机数据湖    DuckLake，元数据和数据都在本地，单节点              │
│  ○ 7 执行      │   (*) 集群数据湖    DuckLake，使用部署时配置的共享存储和元数据库        │
│  ○ 8 完成      │                     （本机单机部署时此项不可选）                        │
│                │                                                                         │
│                │ 部署节点（单机类型只能选 1 个）                                         │
│                │   [x] 10.0.0.11     [x] 10.0.0.12                                       │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                             [取消]  [上一步]  [下一步 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**创建数据库：数据库服务参数**。常用参数直接列出，其他参数放在“高级参数”表中，由 `parameters.yaml` 驱动。

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                       [加载响应文件] [保存响应文件] │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 创建数据库     │ 数据库服务（dbserver）                                                  │
│  ✓ 1 部署信息  │                                                                         │
│  ✓ 2 名称与类型│   服务端口   [ 4309  ]   ✓ 所有节点空闲                                 │
│  ● 3 数据库服务│   管理端口   [ 4310  ]   ✓                                              │
│  ○ 4 代理      │   内存上限   [ 8G    ]   memory_limit                                   │
│  ○ 5 环境检查  │   JVM 参数   [ -Xms8g -Xmx8g                  ]                         │
│  ○ 6 摘要      │   数据目录   [                                ]  （集群数据湖不用）     │
│  ○ 7 执行      │   Lake 路径  s3://lake-bucket/slackerdb/sales/  （自动生成，只读）      │
│  ○ 8 完成      │                                                                         │
│                │ 高级参数 [收起 ^]                     搜索 [            ]               │
│                │   ┌──────────────────┬────────────────┬────────────┐                    │
│                │   │ 参数             │ 值             │ 生效方式   │                    │
│                │   ├──────────────────┼────────────────┼────────────┤                    │
│                │   │ threads          │ [ 8          ] │ 重启生效   │                    │
│                │   │ max_connections  │ [            ] │ 重启生效   │                    │
│                │   │ log_level        │ [ INFO     v ] │ 重启生效   │                    │
│                │   └──────────────────┴────────────────┴────────────┘                    │
│                │   [+ 添加参数]   参数列表与校验规则来自 parameters.yaml                 │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                             [取消]  [上一步]  [下一步 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**创建数据库：代理**

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                       [加载响应文件] [保存响应文件] │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 创建数据库     │ 代理（dbproxy）                                                         │
│  ✓ 1 部署信息  │                                                                         │
│  ✓ 2 名称与类型│   [x] 启用代理                                                          │
│  ✓ 3 数据库服务│                                                                         │
│  ● 4 代理      │   代理端口   [ 4320  ]   ✓ 所有节点空闲                                 │
│  ○ 5 环境检查  │   JVM 参数   [ -Xms1g -Xmx1g                  ]                         │
│  ○ 6 摘要      │                                                                         │
│  ○ 7 执行      │ 高级参数 [展开 v]                                                       │
│  ○ 8 完成      │                                                                         │
│                │ ⓘ 不启用时，后续“代理”相关字段不写入响应文件                            │
│                │ ⓘ 控制台（dbdesk）是节点级服务，在安装时配置，不在这里                  │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                             [取消]  [上一步]  [下一步 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**创建数据库：完成**：在这里体现“没有 root 权限时列出脚本”的规则（D8）。

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                                                     │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 创建数据库     │ ✓ 数据库 sales 已创建（2/2 个节点）                                     │
│  ✓ 1 部署信息  │                                                                         │
│  ✓ 2 名称与类型│ ✓ 10.0.0.11   服务已注册并启动，端口 4309 / 4320 / 8080                 │
│  ✓ 3 数据库服务│ ⚠ 10.0.0.12   无 root 权限，服务尚未注册，请执行：                      │
│  ✓ 4 代理      │    sudo sh /opt/slackerdb/.install/root-actions-20261205-1430.sh        │
│  ✓ 5 环境检查  │                                                   [复制]                │
│  ✓ 6 摘要      │    [展开脚本内容 v]                                                     │
│  ✓ 7 执行      │                                                                         │
│  ● 8 完成      │ 连接方式：jdbc:slackerdb://10.0.0.11:4320/sales                         │
│                │ 控制台：  各节点 dbdesk 已加入本机连接 sales（127.0.0.1:4309）          │
│                │                                                                         │
│                │ 请保存最新的响应文件                  [下载响应文件]                    │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                                               [返回首页] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**删除数据库：选择数据库**

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                       [加载响应文件] [保存响应文件] │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 删除数据库     │ 选择要删除的数据库                                                      │
│  ✓ 1 部署信息  │                                                                         │
│  ● 2 选择数据库│   (*) sales    cluster-lake   10.0.0.11, 10.0.0.12                      │
│  ○ 3 摘要      │   ( ) ops      standalone     10.0.0.11                                 │
│  ○ 4 执行      │                                                                         │
│  ○ 5 完成      │ 删除范围                                                                │
│                │   (*) 整个数据库（所有节点）                                            │
│                │   ( ) 只删除以下节点上的实例（至少保留 1 个）：                         │
│                │         [ ] 10.0.0.11     [ ] 10.0.0.12                                 │
│                │                                                                         │
│                │ ⓘ 数据一律保留：停止并注销服务，配置移到 databases/.dropped/            │
│                │ ⓘ 进入摘要页前会弹出“输入名称确认”对话框                                │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                             [取消]  [上一步]  [下一步 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**修改配置：修改参数**：只读参数标为“只读”，不能编辑。节点间当前值不一致时会标出来。

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                       [加载响应文件] [保存响应文件] │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 修改配置       │ 修改参数                                                                │
│  ✓ 1 部署信息  │                                                                         │
│  ● 2 修改参数  │ 数据库 [ sales      v ]   将同时修改：10.0.0.11, 10.0.0.12              │
│  ○ 3 摘要      │ 搜索 [            ]      [x] 显示只读参数   [ ] 只显示已修改            │
│  ○ 4 执行      │                                                                         │
│  ○ 5 完成      │ ┌───────────────┬─────────────────┬──────────────┬───────────┐          │
│                │ │ 参数          │ 当前值          │ 新值         │ 生效方式  │          │
│                │ ├───────────────┼─────────────────┼──────────────┼───────────┤          │
│                │ │ data_dir      │ :ducklake:      │ -            │ 只读      │          │
│                │ │ ducklake_path │ s3://.../sales/ │ -            │ 只读      │          │
│                │ │ memory_limit  │ 8G              │ [ 12G      ] │ 重启 *改  │          │
│                │ │ threads       │ 8 / 16 ⚠        │ [ 16       ] │ 重启 *改  │          │
│                │ │ log_level     │ INFO            │ [ INFO   v ] │ 重启      │          │
│                │ └───────────────┴─────────────────┴──────────────┴───────────┘          │
│                │ ⚠ 各节点当前值不一致（显示为 8 / 16），保存后统一为新值                 │
│                │ ⓘ 修改不会自动重启；完成页列出各节点的重启命令                          │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                             [取消]  [上一步]  [下一步 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**添加节点：新节点**

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                       [加载响应文件] [保存响应文件] │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 添加节点       │ 新节点           现有：10.0.0.11, 10.0.0.12（linux-x64）                │
│  ✓ 1 部署信息  │                                                                         │
│  ● 2 新节点    │ SSH 参数、安装目录、组件沿用响应文件，不可修改                          │
│  ○ 3 环境检查  │                                     [+ 添加]  [测试连接]                │
│  ○ 4 摘要      │ ┌────────────┬──────────────┬───────────────┬───────────┐               │
│  ○ 5 执行      │ │ 主机       │ 状态         │ 平台          │ 权限      │               │
│  ○ 6 完成      │ ├────────────┼──────────────┼───────────────┼───────────┤               │
│                │ │ 10.0.0.13  │ ✓ 已连接     │ linux-x64     │ 免密 sudo │               │
│                │ │ 10.0.0.14  │ ✗ 平台不一致 │ linux-aarch64 │ -         │               │
│                │ └────────────┴──────────────┴───────────────┴───────────┘               │
│                │                                                                         │
│                │ 参考节点 [ 10.0.0.11 v ]   将从此节点复制以下数据库实例：               │
│                │   [x] sales   cluster-lake                                              │
│                │   ops（standalone）为单机类型，不复制                                   │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                             [取消]  [上一步]  [下一步 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

**删除节点：选择节点**

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ SlackerDB 安装与管理                                       [加载响应文件] [保存响应文件] │
├────────────────┬─────────────────────────────────────────────────────────────────────────┤
│ 删除节点       │ 选择要移除的节点                                                        │
│  ✓ 1 部署信息  │                                                                         │
│  ● 2 选择节点  │   [ ] 10.0.0.11    实例：sales, ops                                     │
│  ○ 3 摘要      │   [x] 10.0.0.12    实例：sales                                          │
│  ○ 4 执行      │   [ ] 10.0.0.13    实例：sales                                          │
│  ○ 5 完成      │                                                                         │
│                │   ✓ 移除后每个集群数据库仍至少有 1 个节点                               │
│                │   ✗ 10.0.0.11 上有单机数据库 ops，需先删除该库才能移除此节点            │
│                │                                                                         │
│                │ ⓘ 将停止并注销服务，删除程序目录 /opt/slackerdb                         │
│                │   （只删除带 .installed 标记的目录）；数据目录不受影响                  │
│                │ ⓘ 完成后输出更新后的响应文件                                            │
├────────────────┴─────────────────────────────────────────────────────────────────────────┤
│                                                             [取消]  [上一步]  [下一步 >] │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

#### 9.1.4 通用对话框（`Dialogs` 工具类）

**输入名称确认**（`confirmByTyping`），用于删除数据库、删除节点等危险操作：

```text
┌─ 删除数据库 ───────────────────────────────────────────┐
│                                                        │
│ 将停止并注销数据库 sales 在 2 个节点上的服务。         │
│ 数据不会被删除。                                       │
│                                                        │
│ 请输入数据库名称以确认：[            ]                 │
│                                                        │
│                      [取消]  [删除]（输入正确前不可用）│
└────────────────────────────────────────────────────────┘
```

**错误详情**（`error(msg, details)`）：默认显示摘要，详细信息可以展开并复制。

```text
┌─ ✗ 执行失败 ───────────────────────────────────────────┐
│                                                        │
│ 10.0.0.12：步骤 3/5“解压并按组件裁剪”失败              │
│ 已回滚：删除本次新建的 /opt/slackerdb                  │
│ 其他节点不受影响。修正后可用同一响应文件重跑。         │
│                                                        │
│ [详细信息 ^]                                           │
│  ┌──────────────────────────────────────────────┐      │
│  │ tar: /opt/slackerdb/jdk/lib/modules:         │      │
│  │      write error: No space left on device    │      │
│  └──────────────────────────────────────────────┘      │
│                                                        │
│                       [复制详情]  [关闭]               │
└────────────────────────────────────────────────────────┘
```

**加载响应文件**：校验结果逐条列出，带字段路径。缺失项可以加载后补填；格式错误则拒绝加载。

```text
┌─ 加载响应文件 ───────────────────────────────────────────────┐
│                                                              │
│ ( ) 上传本地文件      [选择文件...]                          │
│ (*) 安装器所在机器上的路径                                   │
│     [ /root/slackerdb-cluster.yaml          ]                │
│                                                              │
│ 加载结果：                                                   │
│   ✓ 已带入 18 项，将跳到第一个未填完的页面“共享存储”         │
│   ⚠ 缺少 2 项（可在向导中补填）：                            │
│       deployment.shared.storage.secretKey（敏感值未保存）    │
│       deployment.shared.metadata.password（敏感值未保存）    │
│   ⚠ 未知字段已忽略：deployment.sshh                          │
│   ✗ 格式错误会拒绝加载，例如：                               │
│       database.server.port：应为 1-65535 的整数              │
│                                                              │
│                                   [取消]  [加载]             │
└──────────────────────────────────────────────────────────────┘
```

#### 9.1.5 命令行输出原型

CLI 模式与 Web 执行页使用同一套 `ExecutionListener` 事件，内容一一对应。

```text
$ ./install.sh -f cluster.yaml
SlackerDB Installer 0.2.3   action=install  mode=cluster  platform=linux-x64
[1/5] 连接节点 ............................ 2/2 OK
[2/5] 安装前检查 .......................... 0 ERROR, 1 WARN
      WARN  10.0.0.12  ulimit.nofile   当前 1024，建议 >= 65536
[3/5] 执行
      10.0.0.11  OK  5/5  23.4s
      10.0.0.12  OK  5/5  25.1s
[4/5] 安装后检查 .......................... OK
[5/5] 完成
      最新响应文件：cluster.new.yaml
      日志：./logs/install-20261205-140211.log
$ echo $?
0
```

Web 模式启动：

```text
$ ./install.sh
SlackerDB Installer 0.2.3 (Web)
请在浏览器中打开：
  http://192.168.1.20:8088
  http://127.0.0.1:8088
没有图形界面？在您的电脑上执行：ssh -L 8088:127.0.0.1:8088 <用户>@192.168.1.20
按 Ctrl+C 退出
```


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

# 2. 发布者准备 dbInstall/resource/（见 4.1 和 dbInstall/docs/PACKAGING.md）

# 3. 打包
PACK=installer-framework/pack/pack.sh; CONF=dbInstall/pack/pack.conf
$PACK --conf $CONF --host linux-x64 --targets linux-x64,linux-aarch64
$PACK --conf $CONF --host linux-aarch64 --targets linux-aarch64
$PACK --conf $CONF --host windows-x64            # Windows 只打 windows-x64
```

`pack.sh` 的步骤：

1. 按 `pack.conf` 校验 `resource/` 的完整性（见 4.1），执行 `pack-hook.sh`（DuckDB 扩展版本校验在这里），找到 `release/target` 下的 dist zip 和 `dbInstall/target/dbinstall.jar`。
2. 把 dist zip 转成 `payload/common.tar.gz`；把每个 target 的 `jdk` 和 `extensions` 打成 `payload/<target>.tar.gz`。
3. host 平台的 payload 必须在包中（安装器要用其中的 JDK 运行），不在 targets 里时自动加入。
4. 用框架模板生成 `install.sh` / `install.bat`，复制 `samples/`，生成 `SHA256SUMS`。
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

目前没有。
