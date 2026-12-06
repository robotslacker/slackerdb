# installer-framework 能力清单与开发手册

> 读者：要基于 `installer-framework` 开发安装程序的人。slackerdb 自己的安装程序 `dbInstall` 也是这样做出来的。
> 设计背景与决策（D1–D15）见 `docs/DBINSTALL-DESIGN.md`。本文以代码为准。

本文分两部分：

- **第一部分：能力清单。**框架提供什么、不提供什么、每项能力是怎么验证的。
- **第二部分：开发手册。**以 `demo` 产品为例做出它的安装程序。示例代码就是本模块测试源码里的
  `org.slackerdb.installer.demoapp`，可以直接运行、调试。

术语：**终端**指 `install.sh -f <响应文件>` 的无界面执行；**Web 向导**指不带 `-f` 启动的浏览器界面。

---

# 第一部分　能力清单

编号规则：`F-<类别>-<序号>`。"扩展点"一列：**SPI** 表示实现接口并注册；**配置** 表示只改 YAML 或 `pack.conf`；**—** 表示固定能力。

"验证"一列说明现在的证据：**单测**/**端到端**（`ActionTester` 在临时目录里跑真实引擎）/**浏览器**（Playwright 驱动 Chrome 走完向导）/**打包**（`pack.sh` 打出安装包并运行 `install.sh`）。
标 **⚠ 未实机** 的能力代码已完成、逻辑有测试，但还没有在真实 Linux 节点/Windows 上跑过，`dbInstall` P1 联调时验证。

## 1. 启动与运行模式

| 编号 | 能力 | 说明 | 扩展点 | 验证 |
|---|---|---|---|---|
| F-RUN-01 | 自举启动脚本 | `install.sh` / `install.bat`：识别本机平台，把 `payload/<平台>.tar.gz` 里的 JDK 解压到 `.runtime/`（只解压一次；包目录只读时用用户缓存目录），用它启动安装程序，不查找 `JAVA_HOME`/PATH | 配置（`pack.conf`） | 打包（sh）；bat ⚠ 未实机 |
| F-RUN-02 | 终端模式 | `-f/--response-file <yaml>`：校验 → 连接 → 检查 → 执行 → 报告。不加载 Spring/Vaadin 的类；**从不提问**，响应文件必须完整 | — | 单测 |
| F-RUN-03 | Web 模式 | 不带 `-f`：启动向导，`--port`（默认 8088）、`--bind`（默认 0.0.0.0）、`--no-browser`；打印本机全部访问地址和 SSH 隧道用法；有图形环境时打开浏览器。没有认证 | — | 浏览器 |
| F-RUN-04 | 预演 | `--dry-run`：校验、连接、安装前检查，不改动任何节点 | — | 端到端 |
| F-RUN-05 | 统一退出码 | 0 成功；1 校验或检查未通过（未改动）；2 执行失败（已回滚）；3 部分节点失败 | — | 端到端 |
| F-RUN-06 | 响应文件模板 | `--print-sample <动作>`：输出全部字段，带 `@Doc` 注释 | 由模型生成 | 单测 |

## 2. 响应文件

| 编号 | 能力 | 说明 | 扩展点 | 验证 |
|---|---|---|---|---|
| F-RSP-01 | 加载与保存 | YAML ↔ 产品的强类型模型。解析严格：禁止重复键，`yes/no/on/off` 不当布尔、日期不自动转换；YAML 语法错误带行号。保存时字段顺序固定 | — | 单测 |
| F-RSP-02 | 分类报错 | 一次列出全部问题，路径精确到字段（如 `deployment.nodes[2]`），分四类：**FORMAT**（类型、范围、规则）、**MISSING**（`@Required` 缺项）、**UNKNOWN**（不认识的字段）、**BUSINESS**（`Action.validate()` 的跨字段规则，只在前三类都没有时执行） | `Action.validate()` | 单测 |
| F-RSP-03 | 环境变量引用 | 任意字符串字段可写 `${env:NAME}`，执行时解析；未定义算 MISSING。保存时引用原样保留 | — | 单测、端到端 |
| F-RSP-04 | 通用部署段 | `ActionSpec` 自带 `apiVersion`、`action`、`deployment`（mode、platform、installDir、components、ssh、nodes、roles、options）、`checks`；产品继承 `ActionSpec` 加自己的段 | 继承 | 单测 |
| F-RSP-05 | 版本标识 | `apiVersion` 由产品在 `ProductInfo` 声明，加载时核对 | 配置 | 单测 |
| F-RSP-06 | 更新后的响应文件 | `Action.updatedSpec()` 返回新模型（加减节点后）时：终端写出 `<原名>.new.yaml`，Web 存到 `logs/` 并在完成页提供下载 | `Action.updatedSpec` | 单测（文件名） |
| F-RSP-07 | 检查豁免 | `checks.override.<检查 id>: ignore`，只对 WARN 有效；豁免 ERROR 级检查视为响应文件错误；本动作没有的 id 给出提示 | — | 端到端 |
| F-RSP-08 | 敏感值 | `@Secret` 字段：保存时只保留 `${env:}` 引用，明文写成空值并加注释；日志、计划、预览中显示为 `******`；空值按缺项处理 | 注解 | 单测、端到端（日志打码） |
| F-RSP-09 | 不完整响应文件 | 终端：有任何问题都不执行（退出码 1），提示可以用 Web 补填。Web：没有 FORMAT 错误就能加载，弹窗列出"已带入 N 项、缺 M 项"，跳到第一个有缺项的页面；随时可以保存不完整的文件，文件头注明"不完整" | — | 单测、浏览器 |

## 3. 目标机访问（Target）

| 编号 | 能力 | 说明 | 扩展点 | 验证 |
|---|---|---|---|---|
| F-TGT-01 | 本机 | `LocalTarget`：Linux、Windows（以及开发用的 macOS）通用 | — | 单测、浏览器 |
| F-TGT-02 | SSH | `SshTarget`（JSch，与 dbcli 同一分支）：只用密钥（默认依次尝试 `~/.ssh/id_ed25519`、`id_ecdsa`、`id_rsa`），不校验主机指纹，连不上直接报错；SFTP 上传，写文件先写临时文件再改名 | — | ⚠ 未实机 |
| F-TGT-03 | 平台探测 | 连接后识别 os/arch，映射为 `Platform`（内置 linux-x64、linux-aarch64、windows-x64） | `registry.platform(...)` | 单测 |
| F-TGT-04 | 权限探测 | ROOT、SUDO_NOPASSWD（`sudo -n true`）、USER、WINDOWS_ADMIN、WINDOWS_USER | — | 端到端（模拟） |
| F-TGT-05 | 命令执行 | `exec`（超时、stdout/stderr/退出码）；`execPrivileged` 按权限直接执行或加 `sudo -n`，没有权限时抛 `NoPrivilegeException`。步骤里请用 `ctx.privileged(...)`，没有权限时它会写入 root 脚本 | — | 端到端 |
| F-TGT-06 | 文件操作 | exists、isDirectory、isWritable、readText、writeText（原子替换）、upload、copy、mkdirs、move、list、delete、deleteRecursive（拒绝删根目录） | — | 单测、端到端 |
| F-TGT-07 | 系统探测 | `SystemProbe`：剩余空间、内存、端口监听、glibc、打开文件数、noexec、SELinux、时间、命令存在、TCP 连通 | — | 端到端（模拟）、浏览器（本机） |
| F-TGT-08 | 并行 | 按 `deployment.options.parallelism` 并行连接、检查、执行 | — | 端到端 |

## 4. 执行引擎

| 编号 | 能力 | 说明 | 扩展点 | 验证 |
|---|---|---|---|---|
| F-ENG-01 | 动作 | `Action<S>`：名称、展示信息、模型类型、业务校验、计划、更新后的模型 | SPI | 端到端 |
| F-ENG-02 | 计划 | `Plan`：每个节点的检查和步骤；`Plan.describe()` 用于摘要页 | — | 浏览器 |
| F-ENG-03 | 固定顺序 | 校验 → 计划 → **连接全部节点** → **全部节点安装前检查** → 执行 → 安装后检查 → root 脚本汇总 → 报告。连接失败或检查阻断时**不改动任何节点** | — | 端到端 |
| F-ENG-04 | 节点隔离 | 一个节点失败只回滚这个节点，其他节点继续，退出码 3 | — | 端到端 |
| F-ENG-05 | 中止 | `AbortSignal`：当前步骤结束后停止并回滚未完成的节点；终端 Ctrl-C、Web "中止"按钮 | — | ⚠ 未专门测试 |
| F-ENG-06 | 事件 | `ExecutionListener`：阶段、连接、检查结果、步骤开始/结束、日志、节点完成、整体完成。终端和 Web 订阅同一套；监听器抛异常不影响执行 | `registry.listener(...)` | 单测、浏览器 |
| F-ENG-07 | 日志 | 安装程序一侧：`<安装包>/logs/<动作>-<时间戳>.log`。节点上：`<installDir>/.install/run-<时间戳>.log`、`journal-<时间戳>.log`。敏感值打码 | — | 端到端 |
| F-ENG-08 | 自动检查 | 每个计划自动加入 `Checks.platform()`、`Checks.privilege()` 和 `registry.check(...)` 注册的全局检查 | — | 端到端 |
| F-ENG-09 | 故障注入 | `RunOptions.failAt("步骤id")` 或 `"节点:步骤id"`，测试回滚用 | — | 端到端 |

## 5. 通用步骤库（`Steps.*`）

所有内置步骤：**幂等**；**自动记账**（新建的对象记入 Journal）；**只通过 Target 操作**。路径参数可以是绝对路径，也可以是相对安装目录的路径。

| 编号 | 步骤 | 说明 | 验证 |
|---|---|---|---|
| F-STP-01 | `ensureDir(path, kind)` | 建目录。`PathKind.DATA` 受红线保护，并记入节点的 `.install/data-paths` | 端到端 |
| F-STP-02 | `ensureInstallDir()` | 安装目录规则：不存在就新建；有 `.installed` 就覆盖程序文件；非空且没有标记就拒绝；标记的平台不同就拒绝 | 端到端 |
| F-STP-03 | `deployPayload()` | 解压 `common` 和 `<平台>` 两个 payload（先按 `SHA256SUMS` 校验）。远程节点：上传 → 节点上再校验一次 → 解压 → 删除上传的包。然后按本节点的组件裁剪（含因此变空的目录）；组件清单有文件重叠时给出警告 | 端到端；远程 ⚠ 未实机 |
| F-STP-04 | `renderTemplate(resource, dest, vars, policy)` | 渲染 classpath 上的模板。`WritePolicy`：CREATE_ONLY（已存在就保留）、OVERWRITE、FAIL_IF_EXISTS | 端到端 |
| F-STP-05 | `editConf(path, changes)` | 改 `key=value` 文件的指定键，保留注释和顺序；文件不存在就新建 | 单测（KvConf） |
| F-STP-06 | `writeMarker()` | 写 `.installed`（产品、版本、平台、本节点组件、首次安装与最近更新时间） | 端到端 |
| F-STP-07 | `registerService(spec)` / `registerService(name, ctx -> spec)` / `unregisterService(name)` | 注册（存在则更新）或注销服务；没有权限时写入 root 脚本 | 端到端（模拟）；⚠ 未实机 |
| F-STP-08 | `startService(name)` / `stopService(name)` | 启动（已运行就重启）/ 停止 | 同上 |
| F-STP-09 | `waitTcp(port, timeout[, serviceName])` | 在节点本机等端口可连接；超时附上服务日志末尾 50 行。给了服务名且没有权限（服务还没注册）时跳过 | 端到端 |
| F-STP-10 | `exec(desc, cmd...)` / `execPrivileged(desc, cmd...)` / `Steps.of(id, desc, ctx -> ...)` | 任意命令；用 lambda 写简单步骤 | 编译 |
| F-STP-11 | `moveAside(path, toDir)` | 改名移到 `toDir/<名称>-<时间戳>`（删除数据库时用），永不物理删除 | ⚠ 未专门测试 |
| F-STP-12 | `deleteInstallDir()` | 删除程序目录：只删带 `.installed` 的目录，保留 `.install/data-paths` 中登记的数据路径 | ⚠ 未专门测试 |

## 6. 检查（`Check` / `Checks.*`）

| 编号 | 能力 | 说明 | 验证 |
|---|---|---|---|
| F-CHK-01 | Check SPI | id、说明、阶段（PRE/POST）、级别（ERROR/WARN/INFO）、适用条件、执行。结果包含实际情况和处理建议。检查抛异常按"检查出错"处理 | 端到端 |
| F-CHK-02 | 汇总与阻断 | 有未豁免的 ERROR 就不进入执行；POST 阶段的 ERROR 视为该节点失败并回滚 | 端到端 |
| F-CHK-03 | 集群检查 | `ClusterCheck`：所有节点连接后执行一次（时钟偏差等）；默认只有一个节点时跳过 | 编译 |

内置检查（都可以用 `.severity(...)`、`.phase(...)` 调整）：

| 编号 | 检查 | id | 默认级别 |
|---|---|---|---|
| F-CHK-10 | `Checks.platform()`（自动加入） | `os.platform` | ERROR |
| F-CHK-11 | `Checks.installDir()` | `dir.install` | ERROR |
| F-CHK-12 | `Checks.dirWritable(dir)` | `dir.writable` | ERROR |
| F-CHK-13 | `Checks.diskSpace(dir, bytes)` / `Checks.diskSpaceForPayload(倍数)` | `disk.space` | ERROR |
| F-CHK-14 | `Checks.memory(bytes)` | `mem.total` | WARN |
| F-CHK-15 | `Checks.portFree(port...)` / `Checks.portFree(ctx -> ports)` | `port.free` | ERROR |
| F-CHK-16 | `Checks.commandExists(cmd...)` | `cmd.exists` | ERROR |
| F-CHK-17 | `Checks.glibc(min)`（仅 Linux） | `os.glibc` | ERROR |
| F-CHK-18 | `Checks.ulimitNofile(min)` | `ulimit.nofile` | WARN |
| F-CHK-19 | `Checks.tmpNoexec()` | `tmp.noexec` | WARN |
| F-CHK-20 | `Checks.selinux()` | `selinux.enforcing` | WARN |
| F-CHK-21 | `Checks.timeSync(maxSkew)`（集群检查） | `time.sync` | WARN |
| F-CHK-22 | `Checks.privilege()`（自动加入） | `privilege` | INFO |
| F-CHK-23 | `Checks.tcpReachable(host, port)` | `net.tcp` | ERROR |
| — | `Checks.of(id, 说明, 级别, ctx -> CheckResult)` | 自定义 | — |

## 7. 组件

| 编号 | 能力 | 说明 | 扩展点 | 验证 |
|---|---|---|---|---|
| F-CMP-01 | 组件清单 | classpath 的 `components.yaml`：树状分组、依赖、必选、适用平台、适用角色、payload 匹配规则（`*`、`?`、`**`）。加载时检查 id 唯一、依赖存在、无循环、分组不带 payload | 配置 | 单测 |
| F-CMP-02 | 选择规则 | 勾选时自动带上依赖；必选项和被依赖的组件不能取消；平台不适用的组件不能选。Web 勾选和响应文件校验共用 | — | 单测 |
| F-CMP-03 | 体积估算 | 按所选组件计算解压后的大小（读 payload 的 tar 索引，不解压），供磁盘检查和界面使用 | — | 单测 |
| F-CMP-04 | 按组件裁剪 | 解压后删除未选组件的文件；不属于任何组件的文件始终安装 | — | 端到端 |
| F-CMP-05 | 角色 | 组件声明 `roles` 后只装到具有其中某个角色的节点（`deployment.roles.<节点>`）；部署段没有 `roles` 时所有节点相同（slackerdb 的用法） | 配置 | 单测 |

## 8. Payload 与平台

| 编号 | 能力 | 说明 | 验证 |
|---|---|---|---|
| F-PAY-01 | 定位 | `--package-home` → 系统属性 `installer.home`（启动脚本设置）→ 当前目录；目录下没有 `payload/` 时视为开发环境 | 打包 |
| F-PAY-02 | 完整性 | 解压前按 `SHA256SUMS` 校验；远程节点上解压前再校验一次 | 端到端；远程 ⚠ 未实机 |
| F-PAY-03 | 缺失报告 | 节点平台在安装包里没有 payload 时，`os.platform` 检查报 ERROR 并列出安装包包含的平台 | 端到端 |

## 9. 服务托管

| 编号 | 能力 | 说明 | 扩展点 | 验证 |
|---|---|---|---|---|
| F-SVC-01 | ServiceManager SPI | id、supports(平台)、install、uninstall、start、stop、status、recentLog | `registry.serviceManager(...)` | 编译 |
| F-SVC-02 | systemd | unit 先生成到 `<installDir>/service/`，再特权 `install` 到 `/etc/systemd/system/`；`Type=simple`（前台运行）、`Restart=on-failure`、`EnvironmentFile`、`LimitNOFILE`、`After/Wants`、`SuccessExitStatus=143`；服务以安装用户运行 | — | 单测（渲染）；⚠ 未实机 |
| F-SVC-03 | WinSW | 把安装目录里的 `winsw/WinSW-x64.exe` 复制为 `service/<服务名>.exe`，旁边生成 xml，管理员执行 `install`/`refresh`；LocalSystem 运行，日志滚动 | — | 单测（渲染）；⚠ 未实机 |
| F-SVC-04 | 无权限降级 | 没有 root/管理员时，所有特权命令写入 `<installDir>/.install/root-actions-<时间戳>.sh\|.bat`（幂等），终端和完成页列出命令 | — | 端到端 |
| F-SVC-05 | 统一服务描述 | `ServiceSpec`：同一份描述生成 systemd unit 和 WinSW xml；命令中整体写成 `$NAME` 的参数按环境变量展开（systemd `$NAME`、WinSW `%NAME%`） | — | 单测 |
| F-SVC-06 | 失败时注销 | 本次立即注册成功的服务记入 Journal，失败回滚时注销 | — | 端到端 |

## 10. Journal 与失败清理

| 编号 | 能力 | 说明 | 验证 |
|---|---|---|---|
| F-JNL-01 | 自动记账 | 通过 `ctx.files()` 和内置步骤新建的目录、文件、服务都记入 Journal | 端到端 |
| F-JNL-02 | 失败回滚 | 逆序撤销本次新建的对象；被覆盖的程序文件不还原（恢复方式是重新执行）。单项失败不中断其余撤销 | 端到端 |
| F-JNL-03 | **数据红线** | 登记为 DATA 的路径及其内容一律不删除，**应用层无法关闭**；包含数据路径的新建目录只清理数据路径之外的内容。以往运行登记的数据路径（`.install/data-paths`）同样受保护 | 端到端、单测 |
| F-JNL-04 | 留痕 | 节点上保存 `journal-<时间戳>.log` | 端到端 |

## 11. 配置与参数目录

| 编号 | 能力 | 说明 | 验证 |
|---|---|---|---|
| F-CFG-01 | 模板 | `${var}` 占位符，`$${` 输出字面量；未定义的变量直接报错。内置变量：installDir、node、platform、user、product、version | 单测、端到端 |
| F-CFG-02 | KV 配置编辑 | `KvConf`：见 F-STP-05 | 单测 |
| F-CFG-03 | 参数目录 | classpath 的 `parameters.yaml`：key、label、类型（STRING/INT/SIZE/BOOL/ENUM/PATH）、范围、可选值、可变性（READONLY/RESTART/ONLINE）、分组、说明、默认值、适用范围 | 单测 |
| F-CFG-04 | 参数校验 | `ParameterCatalog.validate(values, 路径前缀, 是否允许改只读)`：未知参数、类型、范围、只读 | 单测 |
| F-CFG-05 | 容量 | `Sizes.parse("4GB")`（格式不对返回 -1）、`Sizes.human(bytes)` | 单测 |

## 12. Web 向导与界面组件

| 编号 | 能力 | 说明 | 验证 |
|---|---|---|---|
| F-WEB-01 | 启动 | 见 F-RUN-03。全局只有一份状态：刷新浏览器、换浏览器打开都接着做；执行中关闭浏览器不影响执行 | 浏览器 |
| F-WEB-02 | 首页 | 按已注册的动作自动生成（按 `ActionInfo.group` 分组）；加载响应文件；退出安装程序 | 浏览器 |
| F-WEB-03 | 向导 | `Wizard.create().page(p).page(p, spec -> 条件)`；框架自动追加"环境检查"和"摘要"两页；左侧导航只能跳到已到达的页面；没有注册向导的动作只有这两页 | 浏览器 |
| F-WEB-04 | 页面 | `WizardPage`：标题、负责的路径（用于显示错误和定位缺项）、构造、页面级校验、`blockNext`。"下一步"先校验本页路径（格式与必填），有错就标在字段上 | 浏览器 |
| F-WEB-05 | 表单 | `PageForm` 按响应文件路径绑定：`text`、`textArea`、`integer`、`port`、`path`、`secret`、`size`、`hosts`、`select`、`radio`、`checkbox`、`parameters`；说明文字默认取字段的 `@Doc` | 浏览器 |
| F-WEB-06 | 标准页面 | `StandardPages.deploymentMode()`、`nodes()`（含"测试连接"）、`components()`、`installDir()`、`deploymentInfo()`（管理类动作只读显示部署段）；自动追加的 `checks`（预演，配置变了要重新检查）和 `summary`（计划 + YAML 预览） | 浏览器（nodes、deploymentInfo 未走） |
| F-WEB-07 | 对话框 | `Dialogs.confirm`、`confirmByTyping`（危险操作须输入名称）、`info`、`error`、`monospace`、`notifyError`、`notifyOk` | 浏览器（部分） |
| F-WEB-08 | 字段组件 | `PortField`、`SizeField`、`PathField`、`SecretField`、`HostListField`、`ParameterGrid`（按分组的参数编辑器：说明、默认值、生效方式，只读参数不可改，只保存与默认值不同的项） | 浏览器（部分） |
| F-WEB-09 | 执行与完成 | 执行页：各节点进度、合并日志、中止。完成页：结果、错误全文、root 脚本命令、下载日志/报告/更新后的响应文件、返回向导修改 | 浏览器 |
| F-WEB-10 | 存取响应文件 | 向导底部"保存响应文件"随时可用（含不完整），敏感值不写入 | 浏览器 |

## 13. 打包

| 编号 | 能力 | 说明 | 验证 |
|---|---|---|---|
| F-PKG-01 | 通用打包脚本 | `pack/pack.sh --conf <pack.conf> --host <平台> [--targets <平台,…>] [--version] [--out]`；只依赖 bash、tar、unzip、zip、sha256sum/shasum，Linux 和 macOS 都能运行 | 打包 |
| F-PKG-02 | 资源校验 | 按 `pack.conf` 检查 `resource/<平台>/` 的目录和必需文件；host 平台自动加入；Windows 包只能含 windows-x64，Linux 包不能含 Windows | 打包 |
| F-PKG-03 | 产品钩子 | 可选 `pack-hook.sh`，打包前执行，非 0 退出即失败 | 打包 |
| F-PKG-04 | 输出 | `<id>-installer-<版本>-<host>.tar.gz`（Linux）/ `.zip`（Windows，`install.bat` 为 CRLF）；包含 `installer/`、`payload/`、`samples/`、`README.txt`、`SHA256SUMS` | 打包 |

## 14. 测试支持

| 编号 | 能力 | 说明 | 验证 |
|---|---|---|---|
| F-TST-01 | `TempDirTarget` | 本机执行文件操作和普通命令；可以假装任意平台和权限；特权命令只记录不执行；`fakeProbe()` 设定内存、端口、glibc 等 | 端到端 |
| F-TST-02 | `ActionTester` / `TestRun` | 用一段 YAML（`${root}` 换成临时目录）跑真实引擎：`run`、`dryRun`、`runFailingAt`、`load`；`unreachable(node)` 模拟连不上；断言退出码、节点状态、检查、文件、特权命令、root 脚本、日志 | 端到端 |
| F-TST-03 | `TestPayloads` | 在临时目录生成与 `pack.sh` 结构相同的最小安装包 | 端到端 |

## 15. 明确不提供（边界）

| 不提供 | 原因 |
|---|---|
| 升级与卸载 | 首版不做；`.installed`、Journal 和 `data-paths` 已为卸载留好基础 |
| 终端交互问答 | 终端要求响应文件完整；不完整的文件只能在 Web 中加载补填（D9） |
| SSH 口令认证、主机指纹校验 | 使用者提供可信环境（D7） |
| 远程 Windows 节点 | 集群只支持 Linux（D4） |
| 自动下载 JDK、扩展和其他依赖 | 发布者放入 `resource/`（D2） |
| Web 访问认证 | 安装是短时作业（D10） |
| 原生桌面界面 | 只提供 Web 和终端 |
| 授权码、许可证校验 | 需要时自己写一个 Check 或 Step |

---

# 第二部分　开发手册

## 1. 概念速览

| 概念 | 一句话 |
|---|---|
| **InstallerApplication** | 产品安装程序的入口：产品信息 + 注册动作、检查、向导 |
| **Action** | 一件完整的事，如"安装""加节点""创建数据库"。一个响应文件对应一个动作 |
| **Spec** | 某个动作的响应文件模型（继承 `ActionSpec` 的 POJO） |
| **Plan** | 动作根据 Spec 生成的"每个节点要做的检查和步骤" |
| **Step** | 一个原子操作：幂等，通过 Journal 记账 |
| **Check** | 一项环境检查，PRE 或 POST 阶段，ERROR/WARN/INFO 级别 |
| **Target** | 一台目标机（本机或 SSH），所有操作都经过它 |
| **Journal** | 本次新建了什么；失败时据此清理，数据路径永不删除 |
| **Payload** | 要安装的文件：`common`（与平台无关）+ `<平台>`（JDK 等） |
| **Wizard** | Web 向导：一组页面，产物就是 Spec |

核心原则只有一条：**Web 只负责填 Spec，执行永远走 `Action → Plan → Step`。**终端能用，Web 就只是加几个页面的事。

## 2. 上手：demo 的安装程序

**目标：**把 demo 服务装到本机或一组 Linux 节点上，注册成服务并启动，端口、数据目录、管理员密码可配置。

完整代码在 `src/test/java/org/slackerdb/installer/demoapp/` 和 `src/test/resources/`。

### 2.1 建模块

```
demo-installer/
├── pom.xml
├── src/main/java/.../
│   ├── DemoInstaller.java          # main + InstallerApplication
│   ├── DemoSpec.java               # 响应文件模型
│   ├── DemoInstallAction.java      # 安装动作
│   └── DemoSettingsPage.java       # 自定义向导页
├── src/main/resources/
│   ├── components.yaml
│   ├── parameters.yaml             # 可选
│   ├── demo/demo.conf.tmpl         # 模板
│   └── samples/                    # 可选：打进安装包的响应文件示例
├── pack/
│   ├── pack.conf
│   └── pack-hook.sh                # 可选
└── resource/                       # 发布者准备，不入库（.gitignore）
```

`pom.xml` 的关键部分（与 dbdesk 相同的技术栈）：

```xml
<dependency>
    <groupId>org.robotslacker</groupId>
    <artifactId>installer-framework</artifactId>
    <version>${project.version}</version>
</dependency>

<!-- 打可执行 jar：Vaadin 生产模式构建前端，Spring Boot 重新打包，主类是产品的 main -->
<plugin>
    <groupId>com.vaadin</groupId>
    <artifactId>vaadin-maven-plugin</artifactId>
    <configuration><forceProductionBuild>true</forceProductionBuild></configuration>
    <executions><execution><goals><goal>prepare-frontend</goal><goal>build-frontend</goal></goals></execution></executions>
</plugin>
<plugin>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-maven-plugin</artifactId>
    <configuration><mainClass>com.example.DemoInstaller</mainClass></configuration>
</plugin>
```

Web 界面的路由、AppShell 和 Spring Boot 应用都在框架里（包 `org.slackerdb.installer.framework.ui.web`），产品不用写。产品的页面是普通组件，不需要 `@Route`。

### 2.2 入口与注册

```java
public class DemoInstaller extends InstallerApplication {

    public static void main(String[] args) {
        Installer.launch(new DemoInstaller(), args);   // 按参数进入终端或 Web
    }

    @Override
    public ProductInfo product() {
        // id、显示名、版本（可用 ProductInfo.versionOf(DemoInstaller.class) 读 MANIFEST）、响应文件 apiVersion
        return new ProductInfo("demo", "Demo", "1.0.0", "demo/v1");
    }

    @Override
    public void register(Registry r) {
        r.action(new DemoInstallAction());
        r.wizard("install", Wizard.create()
                .page(StandardPages.deploymentMode())
                .page(StandardPages.nodes(), s -> s.getDeployment().isCluster())
                .page(StandardPages.components())
                .page(StandardPages.installDir())
                .page(new DemoSettingsPage()));
        // components.yaml、parameters.yaml 从 classpath 自动加载
        // systemd / WinSW 已内置；platform、privilege 检查自动加入
    }
}
```

`Registry` 还可以：`check(...)`（全局检查，加到每个动作）、`serviceManager(...)`、`platform(...)`、`listener(...)`。

### 2.3 组件清单 `components.yaml`

```yaml
components:
  - id: server
    name: 服务端
    required: true
    payload: ["bin/**", "lib/**"]
  - id: extras
    name: 附加组件              # 分组：只用于界面，不带 payload
    children:
      - id: tools
        name: 命令行工具
        dependsOn: [server]
        payload: ["tools/**"]
      - id: docs
        name: 文档
        payload: ["docs/**"]
```

- `payload` 是相对安装目录的匹配规则；未选组件的文件在安装时删掉，**不属于任何组件的文件始终安装**。
- 一个文件只应属于一个组件。可以在产品测试里用 `ComponentManifest.overlaps(文件列表)` 断言没有重叠；安装时发现重叠会给出警告并按先出现的组件处理。
- 可选字段：`description`、`platforms: [linux-x64]`（只适用于这些平台）、`roles: [edge]`（只装到有该角色的节点）。
- 产品没有可选组件时可以不提供 `components.yaml`，`deployment.components` 也就不需要填。

### 2.4 响应文件模型

```java
public class DemoSpec extends ActionSpec {       // 已有 apiVersion、action、deployment、checks

    @Valid @Required @Doc("demo 服务的配置")
    private Demo demo = new Demo();

    public static class Demo {
        @Port @Required @Doc("服务端口")
        private Integer port = 7000;

        @Required @Doc("数据目录（绝对路径；重装、失败回滚都不会删除）")
        private String dataDir;

        @Secret @Required @Doc("管理员密码")
        private String adminPassword;
        // getter/setter（Web 绑定和 YAML 绑定都需要可变 POJO）
    }
}
```

- **`@Required` 表示必填**，缺了算 MISSING：终端拒绝执行；Web 允许先空着，执行前必须补齐。**不要用 `@NotNull`/`@NotBlank` 表达必填**，它们算格式错误，Web 将无法加载不完整的文件。
- **其他约束**（`@Port`、`@Min`、`@Max`、`@Pattern`……）是格式校验，只检查已填写的值。
- **`@Secret`**：保存时不写明文（只保留 `${env:}` 引用），日志和预览打码。
- **`@Doc`**：`--print-sample` 的注释和 Web 字段的说明文字。
- 基本类型用包装类（`Integer` 而不是 `int`），因为字段可能缺失。
- 跨字段规则写在 `Action.validate()` 里，它只在没有格式错误和缺项时才调用。

对应的响应文件（`--print-sample install` 可以生成模板）：

```yaml
apiVersion: demo/v1
action: install
deployment:
  mode: cluster                 # local | cluster
  platform: linux-x64
  installDir: /opt/demo
  components: [server, docs]
  ssh: { user: deploy, port: 22, privateKey: ~/.ssh/id_ed25519 }
  nodes: [10.0.0.21, 10.0.0.22]
demo:
  port: 7000
  dataDir: /var/lib/demo
  adminPassword: ${env:DEMO_ADMIN_PASSWORD}   # 或明文；明文在保存时不会写出
```

### 2.5 动作：把检查和步骤串起来

```java
public class DemoInstallAction implements Action<DemoSpec> {

    public static final String SERVICE = "demo-server";

    @Override public String name() { return "install"; }

    @Override public ActionInfo info() {
        // 显示名、首页分组、说明、是否基于已有部署
        return new ActionInfo("安装 Demo", "部署", "安装 demo 服务并注册为系统服务", true);
    }

    @Override public Class<DemoSpec> specType() { return DemoSpec.class; }

    @Override public void validate(DemoSpec spec, ValidationErrors errors) {
        if (spec.getDemo().getAdminPassword().length() < 6) {
            errors.add("demo.adminPassword", "至少 6 个字符");
        }
    }

    @Override public Plan plan(DemoSpec spec, PlanContext ctx) {
        DemoSpec.Demo demo = spec.getDemo();
        return Plan.builder()
                // ---- 安装前检查：全部节点通过才会执行 ----
                .check(Checks.installDir())
                .check(Checks.diskSpaceForPayload(1.5))
                .check(Checks.memory(8L << 30))
                .check(Checks.portFree(demo.getPort()))
                // ---- 步骤：每个节点按顺序执行 ----
                .step(Steps.ensureInstallDir())
                .step(Steps.deployPayload())
                .step(Steps.ensureDir(demo.getDataDir(), PathKind.DATA))     // 受红线保护
                .step(Steps.renderTemplate("demo/demo.conf.tmpl", "conf/demo.conf",
                        c -> Map.of("port", demo.getPort(), "dataDir", demo.getDataDir(),
                                "password", c.resolve(demo.getAdminPassword())),   // 解析 ${env:}
                        WritePolicy.OVERWRITE))
                .step(Steps.writeMarker())
                .step(Steps.registerService(SERVICE, c -> ServiceSpec.builder(SERVICE)
                        .description("Demo server")
                        .command(c.installPath("jdk/bin/java"), "$JAVA_OPTS", "-jar", c.installPath("lib/demo.jar"))
                        .env("JAVA_OPTS", "-Xmx512m")
                        .workDir(c.installDir())
                        .build()))                                           // 没有权限时写入 root 脚本
                .step(Steps.startService(SERVICE))
                .step(Steps.waitTcp(demo.getPort(), Duration.ofSeconds(60), SERVICE))
                .build();
    }
}
```

- `plan()` 在连接节点之前调用（摘要页、预演也调用），**不要访问目标机**。依赖节点信息的值用 `ctx -> ...` 形式在执行时计算（如上面的 `registerService(name, c -> spec)`）。
- 只在某些节点执行的步骤：`.stepFor("node1", step)` 或 `.stepFor(n -> ..., step)`；只操作部分节点：`.nodes(list)`。
- 跨节点检查：`.clusterCheck(Checks.timeSync(Duration.ofSeconds(5)))`。
- 加减节点这类改变拓扑的动作，覆盖 `updatedSpec(spec, report)` 返回新模型，框架写出 `.new.yaml`。

到这里终端已经完整可用：

```bash
./install.sh -f demo.yaml --dry-run    # 预演
./install.sh -f demo.yaml              # 执行
```

### 2.6 自定义步骤

内置步骤不够用时继承 `Step`，简单的可以用 `Steps.of(id, 说明, ctx -> {...})`：

```java
public class InitAdminStep extends Step {
    @Override public String id() { return "demo.initAdmin"; }

    @Override public String describe(PlanContext ctx) {          // 摘要页和日志里显示，不要访问目标机
        return "初始化管理员账号";
    }

    @Override public void execute(StepContext ctx) {
        String flag = ctx.installPath(".install/admin-initialized");
        if (ctx.files().exists(flag)) {                          // 幂等
            ctx.log().info("管理员已初始化，跳过");
            return;
        }
        ExecResult r = ctx.target().exec(List.of(ctx.installPath("bin/demo"), "init-admin"), Duration.ofMinutes(2));
        if (!r.ok()) {
            throw new StepException(r.describeFailure("初始化管理员失败，请查看 " + ctx.installPath("logs")));
        }
        ctx.files().write(flag, "ok\n", WritePolicy.OVERWRITE);  // 新建的文件自动记账
    }
}
```

`StepContext` 提供：`files()`（记账的文件操作）、`target()`、`probe()`、`privileged(说明, 命令)` / `privilegedShell(说明, 脚本)`（没有权限时写入 root 脚本，返回 false）、`services()`（当前平台的 ServiceManager）、`renderTemplate(resource, vars)`、`installDir()`/`installPath()`、`components()`/`roles()`（本节点）、`resolve()`（解析 `${env:}`）、`vars()`（同一节点步骤间共享数据）、`log()`、`abortRequested()`。

**写 Step 的规则：**

1. **幂等。**重复执行结果一致：先判断再改动，或者用 `WritePolicy`。
2. **只通过 `ctx` 操作**，不要直接用 `java.nio.file.Files`：远程节点上不起作用，Journal 也记不到账。
3. **新建的东西交给 `ctx.files()`**，框架负责失败清理。数据目录用 `ctx.files().mkdirs(path, PathKind.DATA)` 或 `Steps.ensureDir(..., DATA)`。
4. **需要 root 的命令用 `ctx.privileged(...)`**，不要自己拼 `sudo`。没有权限时框架写入 root 脚本，不算失败。
5. **失败抛 `StepException`，消息写清"哪里错、怎么修"。**

### 2.7 自定义检查

```java
public class JavaRunsCheck implements Check {
    @Override public String id() { return "demo.java"; }
    @Override public String description() { return "内置 JDK 可运行"; }
    @Override public Phase phase() { return Phase.POST; }          // 程序复制完成后才能检查
    @Override public Severity severity() { return Severity.ERROR; }

    @Override public CheckResult run(CheckContext ctx) {
        ExecResult r = ctx.target().exec(List.of(ctx.installPath("jdk/bin/java"), "-version"), Duration.ofSeconds(20));
        return r.ok() ? CheckResult.pass(r.errFirstLine())
                : CheckResult.fail(r.errFirstLine(), "内置 JDK 无法运行，请确认安装包与节点平台一致");
    }
}
```

简单的检查可以写成 `Checks.of("demo.x", "说明", Severity.WARN, ctx -> ...)`。

| 情况 | 级别 |
|---|---|
| 继续执行一定会失败，或者会损坏数据 | ERROR |
| 能装上，但性能或稳定性会受影响 | WARN（使用者可以用 `checks.override` 豁免） |
| 只是告知 | INFO |

PRE 阶段**不允许修改目标机**（`CheckContext` 不提供 `files()`）。需要已安装程序的检查放到 POST 阶段，POST 阶段的 ERROR 会让该节点失败并回滚。

### 2.8 Web 向导

向导在 2.2 中已注册。框架自动追加"环境检查"和"摘要"两页，并提供首页、执行页和完成页。自定义页面：

```java
public class DemoSettingsPage extends WizardPage {

    @Override public String title() { return "服务设置"; }

    @Override public List<String> paths() { return List.of("demo"); }   // 本页负责的路径

    @Override public Component build(PageContext ctx) {
        PageForm form = ctx.form();
        form.port("demo.port", "服务端口");
        form.path("demo.dataDir", "数据目录");
        form.secret("demo.adminPassword", "管理员密码");
        return form.component();
    }
}
```

- `paths()` 决定：哪些错误显示在本页、加载不完整文件后跳到哪一页。务必覆盖本页编辑的全部字段。
- "下一步"时框架对本页路径做格式和必填校验并标在字段上；页面可以覆盖 `validate(ctx, errors)` 加规则，覆盖 `blockNext(ctx)` 返回不能继续的原因。
- 内容随输入变化时调用 `ctx.refresh()`（`form.radio(..., true)` 会自动刷新）；耗时操作用 `ctx.async(work, onDone, onError)`。
- 页面只读写 Spec，**不能**在页面里改动目标机（"测试连接"这类只读操作可以）。
- 危险操作用 `Dialogs.confirmByTyping(标题, 说明, 名称, 按钮, 回调)`。
- 管理类动作（加节点、建库）的第一页用 `StandardPages.deploymentInfo()`，只读显示加载的部署段。

### 2.9 准备资源并打包

**1）发布者准备 `resource/`：**

```
demo-installer/resource/
├── linux-x64/jdk/...           # 必须有 jdk/bin/java
├── linux-aarch64/jdk/...
└── windows-x64/
    ├── jdk/...                 # jdk/bin/java.exe
    └── winsw/WinSW-x64.exe
```

**2）`pack/pack.conf`**（bash 片段，相对路径相对于 pack.conf 所在目录）：

```bash
PRODUCT_ID=demo
PRODUCT_NAME="Demo"
VERSION=1.0.0                                   # 可以写成命令替换；--version 优先
INSTALLER_JAR=../target/demo-installer.jar
COMMON_DIST=../../release/target/demo-*-dist.zip # 与平台无关的程序文件：zip / tar.gz / 目录
RESOURCE_DIR=../resource
PLATFORM_DIRS="jdk"                             # 打进平台 payload 的目录
PLATFORM_DIRS_WINDOWS="jdk winsw"
REQUIRED_POSIX="jdk/bin/java"
REQUIRED_WINDOWS="jdk/bin/java.exe winsw/WinSW-x64.exe"
SAMPLES_DIR=../src/main/resources/samples       # 可选
JAVA_OPTS="-Xmx512m"                            # 可选：安装程序自身的 JVM 参数
HOOK=pack-hook.sh                               # 可选
OUTPUT_DIR=../../dist
```

**3）打包：**

```bash
mvn -q clean package
installer-framework/pack/pack.sh --conf demo-installer/pack/pack.conf --host linux-x64 --targets linux-x64,linux-aarch64
installer-framework/pack/pack.sh --conf demo-installer/pack/pack.conf --host windows-x64
# 输出：dist/demo-installer-1.0.0-linux-x64.tar.gz、dist/demo-installer-1.0.0-windows-x64.zip
```

`pack-hook.sh` 可以使用 `$HOST`、`$TARGETS`、`$RESOURCE_DIR`、`$COMMON_DIR`（解压后的通用程序文件）、`$STAGE`（包目录）。

### 2.10 测试

```java
@TempDir Path tmp;

@Test
void failureRollsBackButKeepsData() throws Exception {
    Path home = TestPayloads.builder(tmp.resolve("pkg"))
            .common("lib/demo.jar", "jar")
            .platform("linux-x64", "bin/demo", "#!/bin/sh\n")
            .build();
    ActionTester t = ActionTester.of(new DemoInstaller(), tmp.resolve("root")).packageHome(home);
    Files.createDirectories(t.root().resolve("data"));
    Files.writeString(t.root().resolve("data/keep.db"), "x");

    TestRun run = t.runFailingAt(YAML, "template.render");      // 故障注入（步骤 id）

    assertEquals(RunReport.FAILED, run.exitCode());
    assertFalse(run.exists("demo"));                             // 本次新建的目录已清理
    assertTrue(run.exists("data/keep.db"));                      // 红线
}
```

YAML 中的 `${root}` 会替换成临时目录。默认节点是"有 root 的 linux-x64"，特权命令只记录：`run.privilegedCommands("local")`。
`t.privilege(Privilege.USER)` 测无权限路径（`run.rootScript("local")`）；`t.target("local").fakeProbe().listeningPorts.add(7000)` 模拟端口被占；`t.unreachable("n2")` 模拟连不上。
集群用例中各节点共用同一个临时目录、按顺序执行。

每个产品至少要有：**重复执行幂等**、**失败清理**、**数据红线**三类测试。完整示例见 `DemoInstallTest`。

## 3. 常见扩展场景速查

| 我想… | 做法 |
|---|---|
| 新增一个可选组件 | `components.yaml` 加一项，文件放进 common dist 或 `resource/<平台>/` |
| 新增一项检查 | 实现 `Check`；只对某个动作生效就在 `plan()` 里 `.check(...)`，全部动作都要就 `registry.check(...)` |
| 调整内置检查的级别 | `Checks.memory(16L << 30).severity(Severity.ERROR)` |
| 现场临时跳过一项 WARN | 响应文件 `checks.override.<id>: ignore` |
| 新增一个动作 | 实现 `Action<S>` 和 Spec，`registry.action(...)`；要 Web 再注册一个 `Wizard` |
| 动作基于已有部署 | `ActionInfo` 第四个参数为 true；向导第一页用 `StandardPages.deploymentInfo()` |
| 动作执行后更新响应文件 | 覆盖 `Action.updatedSpec(spec, report)` |
| 新的服务托管方式 | 实现 `ServiceManager`，`registry.serviceManager(...)`（优先于内置） |
| 新平台（如 linux-riscv64） | `registry.platform(Platform.of("linux-riscv64", "linux", "riscv64"))`；`pack.sh` 的平台白名单也要加 |
| 替换某个标准页 | 写自己的 `WizardPage` 放进向导 |
| 可编辑的配置参数 | `parameters.yaml` + `form.parameters(路径, defs, 是否允许改只读)` |

## 4. 规则清单（评审时逐条核对）

**必须：**

- [ ] 所有对目标机的操作都经过 `ctx`/`Target`，不直接访问本地文件系统
- [ ] 所有 Step 幂等；用同一个响应文件重跑，结果一致
- [ ] 数据目录登记为 `PathKind.DATA`
- [ ] 所有口令、密钥字段都标注了 `@Secret`；必填项用 `@Required`，不用 `@NotNull`
- [ ] 需要特权的操作走 `ctx.privileged(...)` 或 `ServiceManager`，不自己拼 `sudo`
- [ ] `plan()` 和 `describe()` 不访问目标机；PRE 阶段检查不修改目标机
- [ ] 每个 `WizardPage.paths()` 覆盖它编辑的全部字段
- [ ] 错误信息包含"哪里错"和"怎么修"
- [ ] 有幂等、失败清理、数据红线三类测试

**禁止：**

- [ ] 在 Step 中物理删除数据目录或其中的文件
- [ ] 在向导页面里执行安装操作（页面只能写 Spec）
- [ ] 在响应文件或日志中输出 `${env:}` 解析后的明文
- [ ] 绕过框架自己调用 `systemctl`、`sc.exe`
- [ ] 安装过程中联网下载任何东西

## 5. 调试

| 场景 | 方法 |
|---|---|
| 只看计划不执行 | `--dry-run`，或 Web 的摘要页 |
| 节点上发生了什么 | 节点上的 `<installDir>/.install/run-*.log`、`journal-*.log` |
| 安装程序这一侧 | 安装包目录下的 `logs/` |
| IDE 调试终端模式 | 运行产品的 `main`，参数 `--package-home <解压好的安装包> -f xxx.yaml` |
| IDE 调试 Web | 同上但不带 `-f`；开发期用 Vaadin 开发模式（`vaadin-dev`，与 dbdesk 相同）。框架自己的 demo：在测试 classpath 上运行 `org.slackerdb.installer.demoapp.DemoInstaller --port 18088` |
| 不连真实节点复现问题 | `ActionTester` + `TempDirTarget` 写一个用例 |

## 6. 代码地图

```
org.slackerdb.installer.framework
├── Installer / InstallerApplication / InstallerRuntime / Registry / ProductInfo
├── target/     Target、LocalTarget、SshTarget、Platform(s)、Privilege、SystemProbe、Shell、TargetPaths
├── response/   ActionSpec、DeploymentSpec、注解（@Required @Secret @Port @Doc）、YAML 读写、校验、加载
├── engine/     Action、Plan、Engine、RunReport/NodeReport、ExecutionListener、InstallMarker、PrivilegedScript
├── step/       Step、StepContext、Steps
├── check/      Check、ClusterCheck、Checks、CheckResult/CheckOutcome
├── service/    ServiceSpec、ServiceManager、Systemd/WinswServiceManager
├── journal/    Journal、TargetFiles、WritePolicy
├── component/  ComponentManifest、ComponentDef、Glob
├── payload/    PayloadStore、TarIndex、TarWriter
├── config/     Templates、KvConf、Sizes、ParameterCatalog/Def
├── cli/        CliArgs、CliRunner、ConsoleListener、Reports
├── ui/         Wizard、WizardPage、PageContext、PageForm、StandardPages、Dialogs、Downloads、field/*
│   └── web/    InstallerView（唯一路由）、WebLauncher、WebState、ExecutionHub、AppShell、InstallerWebApp
└── testing/    ActionTester、TestRun、TempDirTarget、FakeProbe、TestPayloads
pack/           pack.sh、install.sh.tmpl、install.bat.tmpl
```
