# installer-framework 能力清单与开发手册

> 状态：设计稿，与 `docs/DBINSTALL-DESIGN.md` 配套。文中的类名和方法签名是设计约定，实现时可能微调，以最终代码为准。
> 读者：要基于 `installer-framework` 开发安装程序的人。slackerdb 自己的安装程序 `dbInstall` 也是这样做出来的。

本文分两部分：

- **第一部分：能力清单。**说明框架提供什么、不提供什么、每项能力在哪一期交付。
- **第二部分：开发手册。**以一个虚构产品 `demoapp`（一个普通的 Java 后台服务）为例，从零做出它的安装程序。

---

# 第一部分　能力清单

编号规则：`F-<类别>-<序号>`，评审和后续开发都用这个编号引用。"期"指 `DBINSTALL-DESIGN.md` 第 14 节的分期。
"扩展点"一列：**SPI** 表示实现接口并注册；**配置** 表示只改 YAML；**—** 表示固定能力，不对外扩展。

## 1. 启动与运行模式

| 编号 | 能力 | 说明 | 扩展点 | 期 |
|---|---|---|---|---|
| F-RUN-01 | 自举启动脚本 | 提供 `install.sh` / `install.bat` 模板：识别本机平台，用安装包内 payload 中的 JDK 启动安装器，不依赖外部 JDK | 配置（`pack.conf`） | P1 |
| F-RUN-02 | CLI 模式 | `-f/--response-file <yaml>`：校验 → 连接 → 检查 → 执行 → 报告，全程不启动 Spring 和 Vaadin | — | P1 |
| F-RUN-03 | Web 模式 | 不带 `-f` 时启动 Vaadin 向导，`--port` 指定端口（默认 8088），打印本机所有访问地址，有图形环境时自动打开浏览器 | — | P2 |
| F-RUN-04 | 预演 | `--dry-run`：只做校验、连接、检查和生成计划，不修改任何目标机 | — | P1 |
| F-RUN-05 | 统一退出码 | 0 成功；1 校验或检查失败（未改动）；2 执行失败（已回滚）；3 部分节点失败 | — | P1 |
| F-RUN-06 | 响应文件样例 | `--print-sample <action>` 输出某个动作的完整响应文件样例，字段带注释 | 由模型自动生成 | P1 |

## 2. 响应文件

| 编号 | 能力 | 说明 | 扩展点 | 期 |
|---|---|---|---|---|
| F-RSP-01 | 加载与保存 | 读写 YAML，绑定到产品定义的强类型模型；保存时字段顺序稳定，便于比较差异 | — | P1 |
| F-RSP-02 | 两层校验 | **格式校验**（类型、取值范围、未知字段）只检查已出现的字段；**完整性校验**（`@Required` 必填项）检查是否缺项。错误都报告到字段路径（如 `deployment.nodes[2]`），并一次列出全部 | 产品在 `Action.validate()` 中追加业务校验 | P1 |
| F-RSP-03 | 环境变量引用 | 字段值可写成 `${env:NAME}`，执行时再解析；未定义时报错。保存时保持引用原样 | — | P1 |
| F-RSP-04 | 通用部署段 | 内置 `DeploymentSpec`：mode、platform、installDir、components、ssh、nodes、options，产品直接复用 | 可继承扩展 | P1 |
| F-RSP-05 | 版本标识 | `apiVersion` 由产品声明，加载时核对，不一致时报错 | 配置 | P1 |
| F-RSP-06 | 输出更新后的响应文件 | 动作可以返回更新后的模型（如加减节点），框架写出 `<原名>.new.yaml`，Web 端提供下载 | `ActionResult` | P3 |
| F-RSP-07 | 检查豁免 | `checks.override.<id>: ignore`，只对 WARN 级有效；豁免 ERROR 级会在加载时报错 | — | P1 |
| F-RSP-08 | 敏感值 | `@Secret` 字段：保存时只保留 `${env:}` 引用，明文写成空值并加注释提示补填；在日志、计划和预览中显示为 `******`；加载时空值按缺失处理。适用于所有输出的响应文件（包括 `.new.yaml`） | 注解 | P1 |
| F-RSP-09 | 不完整响应文件 | CLI 加载不完整文件时报错（退出码 1，列出全部缺失项）；Web 允许加载，已通过校验的页面标为完成，跳到第一个未完成的页面；Web 可以随时保存不完整的文件，文件头注明“不完整” | — | P1（CLI）/ P2（Web） |

## 3. 目标机访问（Target）

| 编号 | 能力 | 说明 | 扩展点 | 期 |
|---|---|---|---|---|
| F-TGT-01 | 本机 Target | `LocalTarget`，Linux 和 Windows 通用，不走 SSH | — | P1 |
| F-TGT-02 | SSH Target | `SshTarget`：只用密钥认证，不校验主机指纹，连不上直接报错；通过 SFTP 上传 | — | P3 |
| F-TGT-03 | 平台探测 | 连接后识别 os/arch，映射成 `Platform`（内置 linux-x64、linux-aarch64、windows-x64） | SPI：注册新平台 | P1 |
| F-TGT-04 | 权限探测 | 识别 ROOT、SUDO_NOPASSWD、USER、WINDOWS_ADMIN | — | P1 |
| F-TGT-05 | 命令执行 | `exec`（带超时，捕获 stdout/stderr/退出码）；`execPrivileged` 在没有权限时抛 `NoPrivilegeException`，由框架转为"生成脚本" | — | P1 |
| F-TGT-06 | 文件操作 | exists、readText、writeText、upload、mkdirs、move | — | P1 |
| F-TGT-07 | 并行连接 | 按 `options.parallelism` 并行连接和执行，单个节点出错不影响其他节点 | — | P3 |

## 4. 执行引擎

| 编号 | 能力 | 说明 | 扩展点 | 期 |
|---|---|---|---|---|
| F-ENG-01 | 动作模型 | `Action<S>`：一个响应文件对应一个动作，包括名称、展示信息、校验和计划 | SPI | P1 |
| F-ENG-02 | 计划 | `Plan`：为每个节点生成检查列表和步骤列表，可预览（Web 摘要页、`--dry-run`） | — | P1 |
| F-ENG-03 | 固定执行顺序 | 连接 → 安装前检查（全部节点）→ 执行 → 安装后检查 → 汇总需要特权的操作 → 报告。**全部通过之前不改动任何节点** | — | P1 |
| F-ENG-04 | 节点隔离 | 一个节点失败时只回滚这个节点，其他节点继续；最终退出码为 3 | — | P3 |
| F-ENG-05 | 中止 | 当前步骤结束后停止，回滚未完成的节点 | — | P2 |
| F-ENG-06 | 事件 | `ExecutionListener`：连接、检查结果、步骤开始/结束、日志行、节点完成、特权脚本、整体完成。CLI 和 Web 订阅同一套事件 | SPI：可加自定义监听器 | P1 |
| F-ENG-07 | 运行日志 | 安装器所在机器写 `logs/<action>-<时间戳>.log`；每个节点写 `<installDir>/.install/run-<时间戳>.log` | — | P1 |

## 5. 通用步骤库（`Steps.*`）

所有内置步骤都满足：**幂等**（重复执行结果一致）；**自动记账**（新建的对象写入 Journal）；**只通过 Target 操作**（本机和远程是同一套代码）。

| 编号 | 步骤 | 说明 | 期 |
|---|---|---|---|
| F-STP-01 | `ensureDir(path, kind)` | 建目录。`kind` 为 PROGRAM、CONFIG、DATA、LOG、TEMP 之一，DATA 受红线保护 | P1 |
| F-STP-02 | `ensureInstallDir(path)` | 按安装目录规则处理：不存在就新建；有标记文件就允许覆盖；非空且无标记就拒绝；平台不一致就拒绝 | P1 |
| F-STP-03 | `deployPayload()` | 上传 `common` 和 `<platform>` 两个 payload 包，校验 sha256，解压，再按所选组件裁剪 | P1 |
| F-STP-04 | `renderTemplate(tpl, dest, vars, policy)` | 渲染 `${var}` 占位符模板。写入策略：CREATE_ONLY（已存在就跳过）、OVERWRITE、FAIL_IF_EXISTS | P1 |
| F-STP-05 | `editConf(path, changes)` | 修改 `key=value` 格式的配置文件，**保留注释和顺序**，只改指定的键 | P1 |
| F-STP-06 | `writeMarker(info)` | 写安装标记文件 `.installed`（版本、平台、组件、时间） | P1 |
| F-STP-07 | `registerService(spec)` / `unregisterService(name)` | 注册或注销服务，存在则更新；没有权限时自动转为脚本 | P1 |
| F-STP-08 | `startService` / `stopService` | 启停服务，没有权限时同样转为脚本 | P1 |
| F-STP-09 | `waitTcp(port, timeout)` | 在节点本机等待端口可连接，用作健康检查；失败时附上服务日志末尾 50 行 | P1 |
| F-STP-10 | `exec(cmd...)` / `execPrivileged(cmd...)` | 执行任意命令 | P1 |
| F-STP-11 | `moveAside(path, toDir)` | 把目录改名移走（如删除数据库时移到 `.dropped/`），永不物理删除 | P4 |
| F-STP-12 | `deleteInstallDir(path)` | 删除程序目录。只删除带标记文件的目录，并跳过其中登记为 DATA 的路径 | P4 |

## 6. 检查（`Check` / `Checks.*`）

| 编号 | 能力 | 说明 | 期 |
|---|---|---|---|
| F-CHK-01 | Check SPI | 包括 id、阶段（PRE/POST）、级别（ERROR/WARN/INFO）、适用条件、执行；结果包含实测值和修复建议 | P1 |
| F-CHK-02 | 汇总与阻断 | 按节点和检查项汇总，有 ERROR 就不进入执行阶段 | P1 |

内置检查：

| 编号 | 检查 | 参数 | 默认级别 | 期 |
|---|---|---|---|---|
| F-CHK-10 | `Checks.platform()` | 节点平台等于 `deployment.platform`、集群内一致、payload 存在 | ERROR | P1 |
| F-CHK-11 | `Checks.installDir(dir)` | 与 F-STP-02 的规则相同，提前检查 | ERROR | P1 |
| F-CHK-12 | `Checks.dirWritable(dir)` | 目录或其最近的已存在父目录可写 | ERROR | P1 |
| F-CHK-13 | `Checks.diskSpace(dir, bytes)` | 剩余空间 | ERROR | P1 |
| F-CHK-14 | `Checks.memory(bytes)` | 物理内存 | WARN | P1 |
| F-CHK-15 | `Checks.portFree(port...)` | 节点上没有被监听 | ERROR | P1 |
| F-CHK-16 | `Checks.commandExists(cmd)` | 如 `tar`、`systemctl` | ERROR | P1 |
| F-CHK-17 | `Checks.glibc(min)` | glibc 最低版本（仅 Linux） | ERROR | P1 |
| F-CHK-18 | `Checks.ulimitNofile(min)` | 打开文件数上限 | WARN | P1 |
| F-CHK-19 | `Checks.tmpNoexec()` | `/tmp` 是否 noexec | WARN | P1 |
| F-CHK-20 | `Checks.selinux()` | SELinux 是否为 enforcing | WARN | P1 |
| F-CHK-21 | `Checks.timeSync(maxSkew)` | 节点之间的时钟偏差 | WARN | P3 |
| F-CHK-22 | `Checks.privilege()` | 显示权限级别，并说明是否会生成 root 脚本 | INFO | P1 |
| F-CHK-23 | `Checks.tcpReachable(host, port)` | 从节点上测试到某地址的 TCP 连通性 | ERROR | P3 |

内置检查的级别可以在注册时调整，例如 `Checks.memory(8G).severity(ERROR)`。

## 7. 组件

| 编号 | 能力 | 说明 | 扩展点 | 期 |
|---|---|---|---|---|
| F-CMP-01 | 组件清单 | 从 classpath 的 `components.yaml` 加载，支持树状分组、依赖、必选、适用平台、适用角色、payload 文件匹配规则 | 配置 | P1 |
| F-CMP-02 | 选择规则引擎 | 勾选时自动带上依赖；必选项不能取消；被依赖的组件不能取消。Web 树和 CLI 校验共用这套规则 | — | P1 |
| F-CMP-03 | 体积估算 | 按所选组件计算 payload 解压后的大小，供磁盘检查和界面显示使用 | — | P1 |
| F-CMP-04 | 按组件裁剪 | 解压后删除未选组件的文件（只删除 payload 中自带的文件） | — | P1 |
| F-CMP-05 | 角色 | 组件可以声明 `roles`，节点可以声明角色；不声明就表示所有节点安装相同组件（slackerdb 就是这样用的） | 配置 | P3 |

## 8. Payload 与平台

| 编号 | 能力 | 说明 | 期 |
|---|---|---|---|
| F-PAY-01 | 定位 | 按 `--package-home` 找到 `payload/common.tar.gz` 和 `payload/<platform>.tar.gz` | P1 |
| F-PAY-02 | 完整性 | 安装前按 `SHA256SUMS` 校验，节点上解压前再校验一次 | P1 |
| F-PAY-03 | 缺失报告 | 目标平台没有 payload 时，在检查阶段报 ERROR，并说明安装包里有哪些平台 | P1 |

## 9. 服务托管

| 编号 | 能力 | 说明 | 扩展点 | 期 |
|---|---|---|---|---|
| F-SVC-01 | ServiceManager SPI | install、uninstall、start、stop、status、render（渲染为脚本） | SPI | P1 |
| F-SVC-02 | systemd | `Type=simple`、前台运行、`Restart=on-failure`、`EnvironmentFile`、`LimitNOFILE`、`After/Wants` 依赖 | — | P1 |
| F-SVC-03 | WinSW | 从 payload 中取 WinSW 可执行文件，生成 xml，以 LocalSystem 运行 | — | P1 |
| F-SVC-04 | 权限降级 | 没有权限时，所有服务操作渲染为 `<installDir>/.install/root-actions-<时间戳>.sh|.bat`（内容幂等），最后统一列出 | — | P1 |
| F-SVC-05 | 统一服务描述 | `ServiceSpec`：同一份描述既能生成 systemd unit，也能生成 WinSW xml | — | P1 |

## 10. Journal 与失败清理

| 编号 | 能力 | 说明 | 期 |
|---|---|---|---|
| F-JNL-01 | 自动记账 | 通过 `ctx.files()` 和内置步骤创建的目录、文件和服务都会自动记入 Journal | P1 |
| F-JNL-02 | 失败回滚 | 按逆序撤销本次新建的对象；覆盖的程序文件不做还原（恢复方式是重新执行） | P1 |
| F-JNL-03 | **数据红线** | 登记为 DATA 的路径一律不删除，**应用层无法关闭**；删除目录前必须确认它是本次 Journal 记录的新建目录 | P1 |
| F-JNL-04 | 留痕 | Journal 文件保存在节点的 `<installDir>/.install/`，便于事后排查 | P1 |

## 11. 配置与参数目录

| 编号 | 能力 | 说明 | 期 |
|---|---|---|---|
| F-CFG-01 | 模板渲染 | `${var}` 占位符，变量来自响应文件和上下文（installDir、平台、节点名等）；遇到未定义的变量直接报错 | P1 |
| F-CFG-02 | KV 配置编辑 | 见 F-STP-05 | P1 |
| F-CFG-03 | 参数目录 | `parameters.yaml` 描述参数的 key、类型（int/size/bool/enum/string/path）、范围、可变性（readonly/restart/online）、说明和分组 | P2 |
| F-CFG-04 | 参数校验 | 校验依据参数目录，CLI 和 Web 共用 | P2 |

## 12. Web 向导与界面组件

| 编号 | 能力 | 说明 | 期 |
|---|---|---|---|
| F-UI-01 | 向导框架 | `Wizard<S>` 和 `WizardPage<S>`：步骤导航、条件页（`when`）、页面级校验、只能回到已完成的步骤 | P2 |
| F-UI-02 | 首页 | 根据已注册的 Action 自动生成，按 `group()` 分组 | P2 |
| F-UI-03 | 标准页面 | `StandardPages.*`：deploymentMode、nodes、components、installDir、checks、summary、execution、done、deploymentInfo（加载现有响应文件并读取节点状态） | P2/P3 |
| F-UI-04 | 表单字段 | `PortField`、`SizeField`、`PathField`（服务端路径校验）、`SecretField`（输入时遮挡；提示明文不会被保存）、`HostListField` | P2 |
| F-UI-05 | 参数表 | `ParameterGrid`：基于参数目录的可编辑表格，标出只读、需重启、已修改的项，支持搜索 | P2 |
| F-UI-06 | 对话框 | `Dialogs.confirm`、`confirmByTyping`、`error(msg, details)`、`info`、`loadResponseFile` | P2 |
| F-UI-07 | 实时进度 | 用 Vaadin Push 订阅执行事件；关闭浏览器不影响执行，重新打开后恢复显示 | P2 |
| F-UI-08 | 响应文件存取 | 顶栏的加载/保存按钮，支持不完整文件（F-RSP-09）；摘要页可预览 YAML（敏感值打码） | P2 |

## 13. 打包

| 编号 | 能力 | 说明 | 期 |
|---|---|---|---|
| F-PKG-01 | 通用打包脚本 | `installer-framework/pack/pack.sh`，由产品的 `pack.conf` 驱动：`--host <平台> --targets <平台列表>` | P1 |
| F-PKG-02 | 资源校验 | 按 `pack.conf` 中的必需文件清单检查 `resource/<平台>/`，缺文件就失败 | P1 |
| F-PKG-03 | 产品钩子 | 可选的 `pack-hook.sh`，在打包前做产品专有的校验（如 DuckDB 扩展版本） | P1 |
| F-PKG-04 | 输出 | Linux 包用 tar.gz，Windows 包用 zip；附带 `SHA256SUMS` 和响应文件样例 | P1 |

## 14. 测试支持

| 编号 | 能力 | 说明 | 期 |
|---|---|---|---|
| F-TST-01 | `TempDirTarget` | 把本机的一个临时目录当作目标机，可以模拟平台和权限级别 | P1 |
| F-TST-02 | `ActionTester` | 用一段 YAML 和一个 Target 跑完整个动作，断言计划、检查结果、Journal 和文件状态 | P1 |
| F-TST-03 | 故障注入 | 让指定步骤失败，用来验证回滚和数据红线 | P1 |

## 15. 明确不提供（边界）

| 不提供 | 原因 |
|---|---|
| 升级与卸载 | 首版不考虑升级；卸载放到后期（Journal 和标记文件已经为它预留了基础） |
| 终端交互问答 | CLI 要求响应文件完整；不完整的文件只能在 Web 中加载并补填（D9） |
| SSH 口令认证、主机指纹校验 | 要求使用者提供可信环境（D7） |
| 远程 Windows 节点 | 集群只支持 Linux（D4） |
| 自动下载 JDK、扩展和其他依赖 | 由发布者放入 `resource/`（D2） |
| Web 访问认证 | 安装是短时作业（D10） |
| 原生桌面界面（Swing/JavaFX） | 只提供 Web 和 CLI |
| 授权码、许可证校验 | 不在范围内，需要时可以自己写一个 Check 或 Step 实现 |

---

# 第二部分　开发手册

## 1. 概念速览

| 概念 | 一句话 |
|---|---|
| **Application** | 产品安装程序的入口，负责注册以下所有东西 |
| **Action** | 一件完整的事，如"安装""加节点""创建实例"。一个响应文件对应一个 Action |
| **Spec** | 某个 Action 的响应文件模型（POJO） |
| **Plan** | Action 根据 Spec 生成的"每个节点要做的检查和步骤" |
| **Step** | 一个原子操作：幂等，并且通过 Journal 记账 |
| **Check** | 一项环境检查，分 PRE 和 POST 两个阶段，级别为 ERROR、WARN、INFO |
| **Target** | 一台目标机（本机或 SSH），所有操作都经过它 |
| **Journal** | 本次运行新建了什么；失败时据此清理 |
| **Payload** | 要安装的文件：`common`（与平台无关）加 `<platform>`（JDK 等） |
| **Wizard** | Web 向导：一组页面，最终产物就是 Spec |

核心原则只有一条：**Web 只负责填 Spec，执行永远走 `Action → Plan → Step`。**所以只要 CLI 能用，Web 端就只是加几个页面的事。

## 2. 十五分钟上手：给 demoapp 做安装程序

**目标：**把 `demoapp` 装到本机或一组 Linux 节点上，注册成服务并启动，监听端口可以配置。

### 2.1 建模块

```
demoapp-installer/
├── pom.xml
├── src/main/java/com/example/demoinstall/
│   ├── DemoInstaller.java          # main 方法 + Application
│   ├── DemoInstallSpec.java        # 响应文件模型
│   ├── DemoInstallAction.java      # 安装动作
│   ├── WriteDemoConfStep.java      # 自定义步骤（示例）
│   ├── JavaVersionCheck.java       # 自定义检查（示例）
│   └── ui/DemoSettingsPage.java    # 自定义向导页（示例）
├── src/main/resources/
│   ├── components.yaml
│   ├── parameters.yaml             # 可选
│   └── templates/demoapp.conf
├── pack/
│   ├── pack.conf
│   └── pack-hook.sh                # 可选
└── resource/                       # 发布者准备，.gitignore
```

`pom.xml` 的关键部分：

```xml
<dependency>
    <groupId>org.robotslacker</groupId>
    <artifactId>installer-framework</artifactId>
    <version>${project.version}</version>
</dependency>
<!-- 打成可执行 jar：沿用 dbdesk 的 vaadin-maven-plugin（生产模式）+ spring-boot-maven-plugin 配置 -->
```

### 2.2 入口与注册

```java
public final class DemoInstaller extends InstallerApplication {

    public static void main(String[] args) {
        Installer.launch(new DemoInstaller(), args);   // 根据参数分发到 CLI 或 Web
    }

    @Override public ProductInfo product() {
        return new ProductInfo("demoapp", "DemoApp", Version.fromManifest(),
                               "demoinstall/v1");       // 响应文件 apiVersion
    }

    @Override public void register(Registry r) {
        r.action(new DemoInstallAction());
        r.check(new JavaVersionCheck());               // 产品自定义检查（全局可用）
        r.wizard("install", new DemoInstallWizard());  // 不注册向导也能用 CLI
        // components.yaml、parameters.yaml 会从 classpath 自动加载
        // systemd / WinSW 已内置，不需要注册
    }
}
```

### 2.3 组件清单 `components.yaml`

```yaml
components:
  - id: runtime
    name: Java 运行时
    description: 内置 JDK
    required: true
    payload: [jdk/**]                       # 来自 payload/<platform>.tar.gz
  - id: server
    name: DemoApp 服务
    required: true
    dependsOn: [runtime]
    payload: [lib/demoapp.jar, bin/**, conf/demoapp.conf]
  - id: cli
    name: 命令行工具
    description: 管理用命令行
    dependsOn: [runtime]
    payload: [lib/demoapp-cli.jar, bin/demo-cli*]
```

`payload` 是相对于解压后安装目录的匹配规则。未被选中组件的文件会在安装时裁剪掉。**一个文件只能属于一个组件**，框架加载清单时会检查这一点。

### 2.4 响应文件模型

```java
public class DemoInstallSpec extends ActionSpec {        // ActionSpec 提供 apiVersion、action、checks
    @Valid @Required
    private DeploymentSpec deployment = new DeploymentSpec();   // 通用部署段，直接复用
    @Valid @Required
    private Demo demo = new Demo();

    public static class Demo {
        @Required @Port private Integer port = 7000;
        @Required private String dataDir = "/var/lib/demoapp";
        private String jvmOpts = "-Xms512m -Xmx512m";
        @Required @Secret private String adminPassword;           // 敏感值：明文不会被保存
        // getter/setter 省略（Web 绑定需要可变 POJO）
    }
}
```

- **`@Required` 表示必填**，属于完整性校验：CLI 加载时缺了就报错；Web 允许先空着，进入摘要页前必须补齐。不要用 `@NotNull`、`@NotBlank` 表达必填，否则 Web 无法加载不完整的文件。
- **其他约束注解**（`@Port`、`@Min`、`@Pattern` 等）属于格式校验，只检查已填写的值，CLI 和 Web 都会执行。
- **`@Secret` 标注敏感字段**：保存时不写明文（只保留 `${env:}` 引用），日志和预览中打码，加载时空值按缺失处理。
- 因为字段可能缺失，基本类型请用包装类（`Integer` 而不是 `int`）。
- 跨字段的业务规则写在 `Action.validate()` 里。它只在完整性校验通过后才被调用，所以可以放心假设必填字段都有值。
- `--print-sample install` 会根据这个模型和默认值生成样例。

对应的响应文件：

```yaml
apiVersion: demoinstall/v1
action: install
deployment:
  mode: cluster
  platform: linux-x64
  installDir: /opt/demoapp
  components: [runtime, server]
  ssh: { user: demo, port: 22, privateKey: ~/.ssh/id_ed25519 }
  nodes: [10.0.0.21, 10.0.0.22]
demo:
  port: 7000
  dataDir: /var/lib/demoapp
  adminPassword: ${env:DEMO_ADMIN_PASSWORD}   # 或明文；明文在 Web 保存时不会写出
```

### 2.5 动作：把检查和步骤串起来

```java
public final class DemoInstallAction implements Action<DemoInstallSpec> {

    @Override public String name()        { return "install"; }
    @Override public ActionInfo info()    {
        return new ActionInfo("全新安装", "部署", "在本机或一组 Linux 节点上安装 DemoApp");
    }
    @Override public Class<DemoInstallSpec> specType() { return DemoInstallSpec.class; }

    @Override public void validate(DemoInstallSpec s, ValidationErrors e) {
        if (s.getDemo().getDataDir().startsWith(s.getDeployment().getInstallDir()))
            e.add("demo.dataDir", "数据目录不能放在安装目录下");
    }

    @Override public Plan plan(DemoInstallSpec s, PlanContext ctx) {
        var d    = s.getDeployment();
        var demo = s.getDemo();
        var svc  = ServiceSpec.builder("demoapp")
                .description("DemoApp server")
                .command(ctx.installPath("jdk/bin/java"), "${JVM_OPTS}",
                         "-jar", ctx.installPath("lib/demoapp.jar"),
                         "--conf", ctx.installPath("conf/demoapp.conf"))
                .env("JVM_OPTS", demo.getJvmOpts())
                .workDir(d.getInstallDir())
                .build();

        return Plan.builder()
            // ---- 安装前检查：全部节点通过才会执行 ----
            .check(Checks.platform())
            .check(Checks.installDir(d.getInstallDir()))
            .check(Checks.diskSpace(d.getInstallDir(), ctx.payloadSize() * 3 / 2))
            .check(Checks.portFree(demo.getPort()))
            .check(Checks.privilege())
            // ---- 步骤：每个节点按顺序执行 ----
            .step(Steps.ensureInstallDir(d.getInstallDir()))
            .step(Steps.deployPayload())
            .step(Steps.ensureDir(demo.getDataDir(), PathKind.DATA))       // 受红线保护
            .step(new WriteDemoConfStep(demo))
            .step(Steps.writeMarker())
            .step(Steps.registerService(svc))      // 无权限时自动转为 root 脚本
            .step(Steps.startService("demoapp"))
            .step(Steps.waitTcp(demo.getPort(), Duration.ofSeconds(60)))
            .build();
    }
}
```

到这里 CLI 已经完整可用：

```bash
./install.sh -f demo-cluster.yaml --dry-run    # 预演
./install.sh -f demo-cluster.yaml              # 执行
```

### 2.6 自定义步骤

内置步骤满足不了时，自己写一个 Step：

```java
public final class WriteDemoConfStep extends Step {
    private final DemoInstallSpec.Demo demo;
    public WriteDemoConfStep(DemoInstallSpec.Demo demo) { this.demo = demo; }

    @Override public String id() { return "demo.conf"; }
    @Override public String describe(StepContext ctx) {
        return "生成 " + ctx.installPath("conf/demoapp.conf");
    }

    @Override public void execute(StepContext ctx) throws StepException {
        var conf = ctx.installPath("conf/demoapp.conf");
        ctx.templates().render("templates/demoapp.conf", conf,
                Map.of("port", demo.getPort(), "dataDir", demo.getDataDir()),
                WritePolicy.CREATE_ONLY);        // 已存在就不覆盖：保证可重复安装
        ctx.log().info("已生成 {}", conf);
    }
}
```

**写 Step 的规则：**

1. **幂等。**重复执行结果一致。先判断再改动，或者用 `WritePolicy` 控制。
2. **只通过 `ctx` 操作。**用 `ctx.files()`、`ctx.templates()`、`ctx.target()`；不要直接用 `java.nio.file.Files`，否则远程节点上不起作用，Journal 也记不到账。
3. **新建的东西交给框架记账。**通过 `ctx.files().mkdirs/write` 创建的对象会自动登记，不需要自己写回滚。
4. **需要特权的命令用 `ctx.target().execPrivileged(...)`。**没有权限时，框架会把这条命令写入 root 脚本，不当作失败处理。
5. **`describe()` 要写成人能看懂的一句话**，它会出现在计划预览和日志里。
6. **失败就抛 `StepException`，消息里写清"哪里错、怎么修"。**不要吞掉异常。

### 2.7 自定义检查

```java
public final class JavaVersionCheck implements Check {
    @Override public String id()         { return "demo.java"; }
    @Override public Phase phase()       { return Phase.POST; }       // 程序复制完成后才能检查
    @Override public Severity severity() { return Severity.ERROR; }

    @Override public CheckResult run(CheckContext ctx) {
        var r = ctx.target().exec(List.of(ctx.installPath("jdk/bin/java"), "-version"),
                                  Duration.ofSeconds(20));
        return r.exitCode() == 0
            ? CheckResult.pass(r.stderrFirstLine())
            : CheckResult.fail(r.stderrFirstLine(), "内置 JDK 无法运行，检查 payload 是否与平台匹配");
    }
}
```

选择级别的原则：

| 情况 | 级别 |
|---|---|
| 继续执行一定会失败，或者会损坏数据 | ERROR |
| 能装上，但性能或稳定性会受影响 | WARN（使用者可以用 `checks.override` 豁免） |
| 只是告知 | INFO |

检查分 PRE 和 POST 两个阶段。PRE 阶段**不允许修改目标机**，框架在 PRE 阶段把 `ctx.files()` 设为只读。需要用到已安装程序的检查（比如运行内置 JDK）放到 POST 阶段。

### 2.8 Web 向导

```java
public final class DemoInstallWizard extends Wizard<DemoInstallSpec> {
    @Override protected void pages(PageList<DemoInstallSpec> p) {
        p.add(StandardPages.deploymentMode());
        p.add(StandardPages.nodes()).when(s -> s.getDeployment().isCluster());
        p.add(StandardPages.components());
        p.add(StandardPages.installDir());
        p.add(new DemoSettingsPage());              // 产品专用页
        p.add(StandardPages.checks());
        p.add(StandardPages.summary());
        p.add(StandardPages.execution());
        p.add(StandardPages.done());
    }
}
```

自定义页面：

```java
public final class DemoSettingsPage extends WizardPage<DemoInstallSpec> {
    @Override public String title() { return "服务参数"; }

    @Override protected void build(PageForm<DemoInstallSpec> f) {
        f.section("基本");
        f.port("服务端口", s -> s.getDemo().getPort(), (s, v) -> s.getDemo().setPort(v))
         .checkOnTargets(Checks::portFree);          // 失去焦点时在所有节点上检查端口
        f.path("数据目录", s -> s.getDemo().getDataDir(), (s, v) -> s.getDemo().setDataDir(v));
        f.text("JVM 参数", s -> s.getDemo().getJvmOpts(), (s, v) -> s.getDemo().setJvmOpts(v));
        f.note("数据目录不会被安装器删除。");
    }

    @Override protected void validate(DemoInstallSpec s, ValidationErrors e) {
        // 可选：页面级校验。框架会自动执行字段上的约束注解
    }
}
```

**向导页面的规则：**

- 页面只读写 Spec，**不能**在页面里直接操作目标机。"检查"类按钮也是调用 Check 实现的。
- 页面校验不通过时，"下一步"自动置灰，错误显示在对应字段下方。
- 危险操作用 `Dialogs.confirmByTyping(name)`。
- 首页不用写，框架会根据已注册的 Action 自动生成。

### 2.9 准备资源并打包

**1）发布者准备 `resource/`：**

```
demoapp-installer/resource/
├── linux-x64/jdk/...
├── linux-aarch64/jdk/...
└── windows-x64/
    ├── jdk/...
    └── winsw/WinSW-x64.exe
```

**2）`pack/pack.conf`：**

```bash
PRODUCT=demoapp
INSTALLER_JAR=demoapp-installer/target/demoapp-installer.jar
COMMON_DIST=demoapp/target/demoapp-dist.zip       # 与平台无关的程序文件
RESOURCE_DIR=demoapp-installer/resource
REQUIRED_FILES="jdk/bin/java"                     # 每个平台都必须有
REQUIRED_FILES_WINDOWS="jdk/bin/java.exe winsw/WinSW-x64.exe"
SAMPLES_DIR=demoapp-installer/src/main/resources/samples
```

**3）打包：**

```bash
mvn -q clean package
installer-framework/pack/pack.sh --conf demoapp-installer/pack/pack.conf \
    --host linux-x64 --targets linux-x64,linux-aarch64
# 输出：dist/demoapp-installer-<ver>-linux-x64.tar.gz
```

`pack-hook.sh`（可选）在打包前执行，可以拿到 `$RESOURCE_DIR`、`$TARGETS` 等变量，退出码非 0 时中止打包。

### 2.10 测试

```java
@Test void reinstallIsIdempotent() {
    var target = TempDirTarget.linuxX64().privilege(Privilege.USER);
    var spec   = Yaml.load("""
        apiVersion: demoinstall/v1
        action: install
        deployment: { mode: local, platform: linux-x64, installDir: ${tmp}/opt, components: [runtime, server] }
        demo: { port: 17000, dataDir: ${tmp}/data }
        """, target.vars());

    var first  = ActionTester.of(new DemoInstallAction()).target(target).payload(testPayload()).run(spec);
    var second = ActionTester.of(new DemoInstallAction()).target(target).payload(testPayload()).run(spec);

    assertThat(first.exitCode()).isZero();
    assertThat(second.exitCode()).isZero();
    assertThat(second.privilegedScript()).contains("systemctl enable --now demoapp");  // USER 权限 → 生成脚本
}

@Test void failureNeverTouchesDataDir() {
    var target = TempDirTarget.linuxX64();
    target.mkdirs("data/existing.db");
    var r = ActionTester.of(new DemoInstallAction()).target(target)
                        .failAt("demo.conf")                  // 故障注入
                        .run(spec);
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(target.exists("data/existing.db")).isTrue();   // 红线
    assertThat(target.exists("opt")).isFalse();               // 本次新建的目录已清理
}
```

每个产品至少要有三类测试：**重复执行幂等**、**失败清理**、**数据红线**。

框架自身负责测试“保存不写明文”和“不完整文件 CLI 报错、Web 可加载”，产品不需要重复写。

## 3. 常见扩展场景速查

| 我想… | 做法 |
|---|---|
| 新增一个可选组件 | 在 `components.yaml` 加一项，把文件放进 common dist 或 `resource/<平台>/`；需要额外配置时加一个 Step |
| 新增一项检查 | 实现 `Check`，在 `register()` 中 `r.check(...)`，或者在某个 Action 的 `plan()` 里 `.check(...)`（只对该动作生效） |
| 调整内置检查的级别或阈值 | 在 `plan()` 里改参数：`Checks.memory(16G).severity(ERROR)` |
| 现场临时跳过一项 WARN | 响应文件 `checks.override.<id>: ignore`，不用改代码 |
| 新增一个动作（如"备份配置"） | 实现 `Action<S>` 和对应的 Spec；需要 Web 时再注册一个 Wizard |
| 动作需要基于现有部署 | 在 `ActionInfo` 中声明 `requiresDeployment()`，框架会自动加上"部署信息"页，并在 CLI 中要求有 `deployment` 段 |
| 动作执行后要更新响应文件 | 在 `Action.complete()` 中返回 `ActionResult.updatedSpec(newSpec)` |
| 支持新的服务托管（如 launchd） | 实现 `ServiceManager`，`r.serviceManager(...)`，在 `supports()` 中声明平台 |
| 支持新平台（如 linux-riscv64） | `r.platform(Platform.of("linux-riscv64", "Linux", "riscv64"))`，在 `resource/` 中加入目录，打包时放进 `--targets` |
| 改界面上某一页 | 用自己的页面替换 `StandardPages.xxx()`，或者继承它重写 `build()` |
| 增加可修改的配置参数 | 修改 `parameters.yaml` |

## 4. 规则清单（评审时逐条核对）

**必须：**

- [ ] 所有对目标机的操作都经过 `ctx`/`Target`，不直接访问本地文件系统
- [ ] 所有 Step 幂等；用同一个响应文件重跑，结果一致
- [ ] 数据目录登记为 `PathKind.DATA`
- [ ] 所有口令、密钥字段都标注了 `@Secret`；必填项用 `@Required`，不用 `@NotNull`
- [ ] 需要特权的操作走 `execPrivileged` 或 `ServiceManager`，不自己拼 `sudo`
- [ ] PRE 阶段检查不修改目标机
- [ ] 错误信息包含"哪里错"和"怎么修"
- [ ] 有幂等、失败清理、数据红线三类测试

**禁止：**

- [ ] 在 Step 中物理删除数据目录或其中的文件
- [ ] 在向导页面里直接执行安装操作（页面只能写 Spec）
- [ ] 在响应文件或日志中输出 `${env:}` 解析后的明文
- [ ] 绕过框架自己调用 `systemctl`、`sc.exe`
- [ ] 安装过程中联网下载任何东西

## 5. 调试

| 场景 | 方法 |
|---|---|
| 只看计划不执行 | `--dry-run` |
| 查看某个节点上发生了什么 | 节点上的 `<installDir>/.install/run-*.log` 和 `journal-*.log` |
| 查看安装器这一侧的日志 | 安装包目录下的 `logs/` |
| 用 IDE 调试 CLI 模式 | 直接运行 `main`，参数为 `--package-home <解压好的安装包目录> -f xxx.yaml` |
| 调试 Web 向导 | 同上但不带 `-f`；开发时可以用 Vaadin 开发模式（`vaadin-dev` 依赖，与 dbdesk 相同） |
| 不连真实节点复现问题 | 用 `TempDirTarget` 加 `ActionTester` 写一个用例 |
