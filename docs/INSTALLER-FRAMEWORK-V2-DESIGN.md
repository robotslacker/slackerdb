# installer-framework V2 设计方案：页面类 + 重载（install4J 风格）

> 状态：**已实现**。§9 的六个待定问题均按本文推荐方案落地。以下内容**以代码为准**：
> `installer-framework/docs/USER-GUIDE.md`（使用手册）和 `installer-framework/docs/DEV-GUIDE.md`（维护手册）。
> 框架已移到独立仓库 https://gitee.com/RobotSlacker/javatools（当前使用 1.1.0），上述路径均指该仓库内的路径。
>
> 实现与本文的差异：
> - 公开 API 合并为**一个包** `org.slackerdb.installer`（另加 `.testing`），而不是本文的 5 个包，产品只需一条 import；
> - 生命周期钩子（`checkUid`、`onNext` 等）是 `public`，辅助方法是 `protected final`；
> - 本文的默认页面（10 个加 addPage）之外，又新增了 6 个，共 16 个：新增 ReadmePage、InstallTypePage、DataDirectoryPage、AdminAccountPage、ServiceOptionsPage、FormPage。
>
> 已对齐的 D1–D15（见 `DBINSTALL-DESIGN.md`）全部保持不变。

## 0. 目标

**dbInstall 只写业务，不碰底层。**

- dbInstall 只依赖 `installer-framework`，写一个 `DbInstallApp extends InstallerApp`，再用 `addXxxPage(CustomXxxPage.class)` 声明页面。
- 每个页面都继承 framework 的默认页面类，例如 `WelcomePage` 或 `SelectSoftwareTargetPage`，只重载需要改的部分：
  - 文案：`setMessage(...)`；
  - 默认值：`setDefaultTargetDirectory(...)`；
  - 检查：`checkUid(...)`、`checkAccess(...)`；
  - 按钮：`enableFinish(...)`；
  - 流程：`onNext()`、`onPrev()`。
- 下列内容 dbInstall 都看不到：Vaadin、SSH/JSch、Journal、回滚、计划/引擎、systemd/WinSW 文件格式、打包细节、Web 与终端两种模式的区别。
- 同一套页面类既驱动 Web 向导，也驱动终端 `-f` 无人值守安装。页面上的检查只写一次，两种模式都生效。

## 1. 产品代码长什么样（dbInstall 全貌）

```
dbInstall/src/main/java/org/slackerdb/dbinstall/
├── DbInstallApp.java            // 入口 + 页面顺序
├── pages/
│   ├── DbWelcomePage.java       extends WelcomePage
│   ├── DbLicensePage.java       extends LicensePage
│   ├── DbModePage.java          extends DeploymentModePage
│   ├── DbNodesPage.java         extends NodesPage
│   ├── DbTargetPage.java        extends SelectSoftwareTargetPage
│   ├── DbComponentsPage.java    extends ComponentsPage
│   ├── DbDatabasePage.java      extends FormPage          (自定义业务页)
│   ├── DbCheckPage.java         extends SystemCheckPage
│   ├── DbInstallPage.java       extends InstallPage       (挂安装动作)
│   └── DbFinishPage.java        extends FinishPage
└── actions/
    ├── DbConfigAction.java      extends RenderTemplateAction
    ├── DbServerService.java     extends ServiceAction
    ├── DbDeskService.java       extends ServiceAction
    └── InitDatabaseAction.java  extends InstallAction     (纯业务动作)
```

### 1.1 入口

```java
public class DbInstallApp extends InstallerApp {

    public static void main(String[] args) {
        launch(DbInstallApp.class, args);       // Web / 终端 -f / --help / --print-sample 全由 framework 处理
    }

    @Override
    protected void configure() {
        setProductId("slackerdb");
        setProductName("SlackerDB");
        setVersion("0.2.3");

        // 页面顺序 = 调用顺序
        addWelcomePage(DbWelcomePage.class);
        addLicensePage(DbLicensePage.class);
        addDeploymentModePage(DbModePage.class);
        addNodesPage(DbNodesPage.class);                         // 只在集群模式出现（默认 isVisible 已处理）
        addSelectSoftwareTargetPage(DbTargetPage.class);
        addComponentsPage(DbComponentsPage.class);
        addPage(DbDatabasePage.class);                           // 自定义页
        addSystemCheckPage(DbCheckPage.class);
        addSummaryPage(SummaryPage.class);                       // 不需要定制就直接用默认类
        addInstallPage(DbInstallPage.class);
        addFinishPage(DbFinishPage.class);
    }
}
```

### 1.2 欢迎页

```java
public class DbWelcomePage extends WelcomePage {

    @Override
    protected void init() {
        setTitle("欢迎安装 SlackerDB " + getVersion());
        setMessage("本向导将在本机，或在一组 Linux 节点上安装 SlackerDB。\n"
                 + "安装不会删除任何已有的数据目录。");
        setAllowLoadResponseFile(true);   // 页面上显示“从响应文件继续”
        enableFinish(false, false);       // 不显示、不可用
    }

    @Override
    protected boolean onNext() {
        return true;                      // 返回 false 就停在本页
    }
}
```

### 1.3 程序目录页

```java
public class DbTargetPage extends SelectSoftwareTargetPage {

    @Override
    protected void init() {
        setMessage("选择程序安装目录。数据目录在后面的“数据库设置”页单独指定。");
        setDefaultTargetDirectory(isWindows() ? "C:\\slackerdb" : "/opt/slackerdb");
    }

    @Override
    protected Result checkUid(Host host) {
        if (host.isRoot()) {
            return Result.warn("当前以 root 运行：服务会以 root 身份注册");
        }
        return Result.ok();               // 非 root 也允许（D 已对齐：跳过服务注册，生成 root 脚本）
    }

    @Override
    protected Result checkAccess(Host host, String dir) {
        Result r = super.checkAccess(host, dir);   // 默认检查：可写，不是别人的非空目录，不与数据目录重叠
        if (!r.isOk()) return r;
        if (dir.contains(" ")) return Result.error("路径不能包含空格");
        return Result.ok();
    }

    @Override
    protected boolean onNext() {
        if (host().exists(getTargetDirectory() + "/.installed")) {
            return confirm("该目录已安装过 SlackerDB，将覆盖程序文件（数据不受影响）。继续？");
        }
        return true;
    }
}
```

> `Host` 是 framework 对“目标机”的抽象：本机模式下是本机；集群模式下，framework 对**每个节点**各调一次（走 SSH），然后把各节点的结果汇总显示。产品代码不知道是否用了 SSH。

### 1.4 自定义业务页

```java
public class DbDatabasePage extends FormPage {

    @Override
    protected void init() {
        setTitle("数据库设置");
        addPortField("db.port", "服务端口").defaultValue(4309);
        addPortField("db.deskPort", "控制台端口").defaultValue(4310);
        addDirectoryField("db.dataDir", "数据目录").defaultValue("/data/slackerdb").dataDirectory();
        addSizeField("db.memoryLimit", "内存上限").defaultValue("4GB");
        addPasswordField("db.adminPassword", "管理员密码").required();
    }

    @Override
    protected Result validate() {             // 字段格式与必填由 framework 先校验，这里只写业务规则
        if (getInt("db.port") == getInt("db.deskPort")) {
            return Result.error("db.deskPort", "控制台端口不能与服务端口相同");
        }
        return Result.ok();
    }
}
```

- `.dataDirectory()` 把字段登记为**数据目录**，即红线目录。framework 在任何情况下都不会删除它，也不会移动它。
- `addPasswordField` 是敏感字段：保存响应文件时不写出明文，日志里打码，并支持 `${env:NAME}`。

### 1.5 检查页与安装页

```java
public class DbCheckPage extends SystemCheckPage {
    @Override
    protected void init() {
        addCheck(Checks.diskSpace("install.dir", "2GB"));
        addCheck(Checks.diskSpace("db.dataDir", "10GB").warnOnly());
        addCheck(Checks.portFree("db.port"));
        addCheck(Checks.portFree("db.deskPort"));
        addCheck(Checks.memory("8GB").warnOnly());
        addCheck(Checks.glibc("2.28"));
        addCheck(DuckdbExtensionsCheck.class);          // 自定义检查：extends SystemCheck
    }
}

public class DbInstallPage extends InstallPage {
    @Override
    protected void init() {
        addAction(InstallFilesAction.class);            // 默认动作：复制程序文件（按组件裁剪）
        addAction(DbConfigAction.class);
        addAction(InitDatabaseAction.class);
        addAction(DbServerService.class);
        addAction(DbDeskService.class);
    }
}
```

### 1.6 动作

```java
public class DbServerService extends ServiceAction {
    @Override
    protected void init() {
        setServiceName("slackerdb-server");
        setDisplayName("SlackerDB Server");
        setCommand("${install.dir}/bin/slackerdb-server", "--conf", "${install.dir}/conf/slackerdb.conf");
        setStartAfterInstall(true);
        setWaitForPort("db.port", Duration.ofSeconds(60));
    }
}

public class DbDeskService extends ServiceAction {
    @Override
    protected void init() { /* 同上 */ }

    @Override
    protected boolean isEnabled() {
        return isComponentSelected("dbdesk");           // 没选 dbdesk 组件就不执行
    }
}

public class InitDatabaseAction extends InstallAction {
    @Override
    protected void execute(ActionContext ctx) {
        String data = getString("db.dataDir");
        if (ctx.exists(data + "/catalog.db")) {
            ctx.log("检测到已有数据，跳过初始化");
            return;
        }
        ctx.exec("${install.dir}/bin/slackerdb-admin", "init", "--data", data);
    }
}
```

- 用 `ctx` 做的文件操作，framework 会自动登记到 Journal，失败时自动回滚。
- 需要额外撤销逻辑时，重载 `rollback(ActionContext)`。
- 数据目录永远不进入回滚删除范围。

## 2. 页面模型

### 2.1 页面骨架：哪个方法控制哪块

```
┌──────────────────────────────────────────────────────────────┐
│ [Logo] SlackerDB 0.2.3 安装                     步骤 3 / 9  │  ← framework（产品名/版本/进度）
├──────────────┬───────────────────────────────────────────────┤
│ ✓ 欢迎       │  程序目录                                     │  ← setTitle()
│ ✓ 许可协议   │  选择程序安装目录。数据目录在后面单独指定。   │  ← setMessage()
│ ▶ 程序目录   │                                               │
│   组件       │  目录  [/opt/slackerdb               ] [浏览] │  ← 默认页内容 / FormPage 字段
│   数据库设置 │                                               │
│   系统检查   │  ⚠ 当前以 root 运行：服务会以 root 身份注册   │  ← checkXxx()/validate() 的结果
│   ...        │                                               │
├──────────────┴───────────────────────────────────────────────┤
│ [取消]                         [< 上一步] [下一步 >] [完成]  │  ← enablePrev/enableNext/enableFinish
└──────────────────────────────────────────────────────────────┘    setNextLabel("开始安装")
```

左侧导航由 `isVisible()` 自动计算；不可见的页面不显示，也不执行。

### 2.2 所有页面共有的方法（`InstallerPage`）

| 分类 | 方法 | 说明 |
|---|---|---|
| 文案 | `setTitle(String)`、`setMessage(String)`、`setNextLabel(String)` | 只影响显示；终端模式下忽略 |
| 按钮 | `enablePrev(boolean visible, boolean enabled)`<br>`enableNext(visible, enabled)`<br>`enableFinish(visible, enabled)`<br>`enableCancel(visible, enabled)` | 可在任何回调里调用，立即生效 |
| 生命周期 | `init()` | 页面创建后调用一次：设置文案、默认值、字段、检查、动作 |
| | `isVisible()` | 默认 `true`；返回 `false` 时跳过本页，例如 NodesPage 只在集群模式显示 |
| | `onEnter()` | 每次进入本页时调用 |
| | `validate()` → `Result` | 业务校验。字段的格式与必填由 framework 先检查 |
| | `onNext()` → `boolean` | 校验通过后调用；返回 `false` 停在本页 |
| | `onPrev()` → `boolean` | 返回 `false` 阻止后退（WelcomePage 默认隐藏上一步） |
| | `onCancel()` → `boolean` | 默认弹出确认框 |
| 取值 | `getString/getInt/getBool/getList(key)`、`set(key, value)` | 读写**安装变量**（见 §3） |
| 环境 | `getVersion()`、`isWindows()`、`isCluster()`、`host()`、`hosts()` | 只读 |
| 交互 | `confirm(msg)`、`info(msg)`、`error(msg)` | 终端模式下：`confirm` 取默认答案（`--yes` 时为“是”），其余写日志 |

`Result` 有三种：

- `Result.ok()`：通过。
- `Result.warn(msg)`：显示后可以继续。
- `Result.error([key,] msg)`：停在本页。带 key 时，错误显示在对应字段下方。

**线程与耗时：** 回调都在后台线程执行。耗时超过 300 ms 时，页面自动显示“检查中…”并锁定按钮。在回调里调用 `setXxx`、`enableXxx` 是安全的，framework 会负责切回 UI 线程。产品代码不需要处理 push 或 `UI.access`。

### 2.3 framework 提供的默认页面

| 默认类 | 写入的变量 | 可重载 / 可设置的方法（除通用方法外） | 默认行为 |
|---|---|---|---|
| `WelcomePage` | – | `setAllowLoadResponseFile(bool)`、`setImage(...)` | 上一步隐藏；可加载响应文件（部分填写也可以），然后跳到第一个缺值的页面 |
| `LicensePage` | `license.accepted` | `setLicenseResource("LICENSE.txt")` | 不勾选“接受”时下一步不可用 |
| `DeploymentModePage` | `install.mode` | `setDefaultMode(LOCAL/CLUSTER)`、`setAllowCluster(bool)` | Windows 上隐藏，固定为 local（D：集群只支持 Linux） |
| `NodesPage` | `install.nodes`、`install.ssh.user`、`install.ssh.keyFile`、`install.ssh.port`、`install.roles` | `setRoles(...)`、`checkNode(Host)` | 只在集群模式可见；下一步前连通所有节点，确认同平台，任一节点不可达即报错 |
| `SelectSoftwareTargetPage` | `install.dir` | `setDefaultTargetDirectory(String)`、`checkUid(Host)`、`checkAccess(Host, dir)` | `checkAccess` 默认检查：可写；不是别人的非空目录；不与数据目录重叠。在每个目标机上各执行一次 |
| `ComponentsPage` | `install.components` | `setDefaultSelected(...)`、`setRequired(...)` | 组件清单来自 `components.yaml`；显示组件大小；处理依赖 |
| `FormPage`（自定义页的基类） | 字段自己声明的 key | `addTextField`、`addPortField`、`addDirectoryField`、`addSizeField`、`addPasswordField`、`addCheckbox`、`addChoice`、`addSection`；字段可链式调用 `.defaultValue()`、`.required()`、`.visibleWhen(...)`、`.dataDirectory()`、`.help(...)` | 自动做格式与必填校验，自动生成响应文件样例 |
| `SystemCheckPage` | `checks.override.*` | `addCheck(...)` | 对每个目标机执行检查；可以忽略 WARN，ERROR 必须修复（`Checks.platform`、`Checks.privilege` 由 framework 自动加入） |
| `SummaryPage` | – | `addSummaryLine(...)` | 列出全部变量（敏感值打码）；“保存响应文件”按钮；下一步按钮显示为“开始安装” |
| `InstallPage` | – | `addAction(...)` | 显示进度、每节点状态、日志；可中止；失败时自动回滚 |
| `FinishPage` | – | `setSuccessMessage`、`setFailureMessage`、`onFinish()` | 显示结果、root 脚本（无 root 时）、日志路径；只有“完成”按钮 |

## 3. 安装变量 = 响应文件

所有页面都读写同一张**安装变量表**，key 是点分路径。这张表就是响应文件，两者之间没有其他中间结构：

```yaml
# slackerdb-response.yaml（由 SummaryPage 保存，或由 --print-sample 生成样例）
product: slackerdb
version: 0.2.3
license:
  accepted: true
install:
  mode: cluster
  dir: /opt/slackerdb
  components: [server, dbdesk]
  nodes: [db1, db2, db3]
  ssh: { user: deploy, keyFile: ~/.ssh/id_ed25519 }
db:
  port: 4309
  deskPort: 4310
  dataDir: /data/slackerdb
  memoryLimit: 4GB
  adminPassword: ${env:SLACKERDB_ADMIN_PW}    # 敏感值不会被写出明文
```

- **变量从哪里来：** 默认页面固定使用 `install.*` 和 `license.*`。自定义页面的变量由字段声明，例如 `addPortField("db.port", ...)`。字段声明同时决定：
  - 类型；
  - 是否必填；
  - 默认值；
  - 是否敏感；
  - 是否为数据目录；
  - 样例注释。
- **模板与命令中引用变量：** 写成 `${db.port}` 或 `${install.dir}`。
- **检查未知 key：** 响应文件里出现没有任何页面声明的 key 时，报 UNKNOWN 错误，防止拼写错误被悄悄忽略。
- **代价：** 现有的强类型 `ActionSpec` / `DeploymentSpec` POJO 加 Bean Validation 会被取消。好处是产品代码不需要写 YAML 映射类和注解。如果需要强类型访问，可以选用 `getAs("db", DbSettings.class)`，它是可选的语法糖。

## 4. 同一套页面，两种运行方式

### Web 向导（默认）

framework 用 Vaadin 渲染页面，按 §2.2 的生命周期驱动。

### 终端 `install.sh -f resp.yaml`（要求响应文件完整）

framework **不渲染界面**，但按同样的顺序“虚拟地走一遍”所有页面：

```
对每个页面（按 addXxxPage 顺序）：
    init()
    isVisible() == false → 跳过
    onEnter()
    从响应文件填入本页变量（缺必填值 → 记为 MISSING）
    字段格式/必填校验 → validate() → 默认页内置检查（checkUid/checkAccess/checkNode/系统检查）
    onNext()（返回 false → 失败）
有任何 MISSING / ERROR → 一次性列出全部问题，退出码 1，不做任何改动
否则 → 执行 InstallPage 的动作 → FinishPage.onFinish() → 退出码 0/2/3
```

因此：

- `checkAccess` 一类的业务检查只写一次，Web 与终端都会执行。
- 回调里**只能用变量和 `host()` 做判断，不能依赖界面状态**。framework 本来也不暴露界面控件，所以产品代码天然满足这一点。
- 终端模式下，`confirm()` 取默认答案，`--yes` 时为“是”。
- `--print-sample`：遍历所有页面的字段声明，生成带注释的响应文件样例。

## 5. 被隐藏的底层（产品代码看不到）

V1 已经实现并经过测试的底层能力，在 V2 中全部**原样保留**，只是挪到 `internal` 包，不再作为产品 API：

| 能力 | V2 中由谁触发 |
|---|---|
| Target（本机 / SSH-JSch）、SystemProbe | `Host` 的实现；集群模式下按节点并行执行 |
| Engine（validate → plan → connect → precheck → execute → postcheck → root 脚本 → 报告） | `InstallPage` 与终端驱动器 |
| Journal、回滚、数据红线、`.install/data-paths` | `ActionContext` 的所有写操作；`.dataDirectory()` 字段 |
| Steps：`deployPayload`、`renderTemplate`、`editConf`、`writeMarker`、`waitTcp` 等 | `InstallFilesAction`、`RenderTemplateAction`、`ServiceAction` 等默认动作 |
| ServiceManager（systemd `Type=simple` / WinSW）、无 root 时生成 root 脚本 | `ServiceAction` |
| Checks（disk / mem / port / glibc / ulimit / selinux / time …） | `Checks.*` 工厂，以及 `SystemCheckPage` |
| 组件清单、按组件裁剪、按角色过滤 | `ComponentsPage` 与 `InstallFilesAction` |
| 响应文件：`${env:}`、敏感值处理、错误分类（FORMAT / MISSING / UNKNOWN / BUSINESS） | 安装变量表 |
| CLI 参数、Web 启动、SSH 隧道提示 | `InstallerApp.launch` |
| `pack.sh` 与 `pack.conf`、`install.sh` / `install.bat` | 不变 |

**对外 API（产品能 import 的全部内容）：**

| 包 | 内容 |
|---|---|
| `org.slackerdb.installer` | `InstallerApp`、`Result`、`Host` |
| `org.slackerdb.installer.pages` | 全部默认页面与 `FormPage` |
| `org.slackerdb.installer.actions` | `InstallAction`、`InstallFilesAction`、`RenderTemplateAction`、`ServiceAction`、`ExecAction`、`ActionContext` |
| `org.slackerdb.installer.checks` | `SystemCheck`、`Checks` |
| `org.slackerdb.installer.testing` | `InstallerTester` |

## 6. 动作与检查的基类

| 基类 | 可重载 / 可设置 | 说明 |
|---|---|---|
| `InstallAction` | `init()`、`isEnabled()`、`execute(ActionContext)`、`rollback(ActionContext)`、`setDisplayName` | 所有动作的父类；按节点执行 |
| `InstallFilesAction` | `setExclude(...)`、`onFileExists(path)` → `OVERWRITE/SKIP/KEEP_BOTH` | 复制 payload 并按组件裁剪；默认覆盖程序文件，从不触碰数据目录 |
| `RenderTemplateAction` | `setTemplate(src, dest)`、`putVariable(k, v)` | 渲染模板，可引用 `${变量}` |
| `ServiceAction` | `setServiceName`、`setCommand`、`setUser`、`setEnv`、`setStartAfterInstall`、`setWaitForPort` | 注册 systemd 或 WinSW 服务（前台运行）；无 root 时写入 root 脚本 |
| `ExecAction` | `setCommand(...)`、`setPrivileged(bool)`、`setUndoCommand(...)` | 执行一条命令 |
| `SystemCheck` | `check(Host)` → `Result`、`setSeverity(WARN/ERROR)`、`setId` | 自定义检查；按节点执行 |

`ActionContext` 提供的操作：

- 文件：`exists`、`mkdirs`、`write`、`copy`、`move`、`delete`（删除前会检查数据红线）；
- 命令：`exec`、`execPrivileged`；
- 其他：`log`、`node()`、`roles()`、`isAborted()`。

所有写操作都会自动登记到 Journal。

## 7. 测试（产品侧）

```java
InstallerTester t = InstallerTester.of(DbInstallApp.class).root(tmp).packageHome(pkg);
TestRun run = t.run(yaml);                       // 走终端驱动器：页面检查 + 动作，目标机为临时目录
assertEquals(0, run.exitCode());
t.runFailingAt(yaml, "DbServerService");         // 注入故障，验证回滚
t.page(DbTargetPage.class).checkAccess("/opt/a b"); // 单测某个页面的回调
```

## 8. 从 V1 迁移

| 步骤 | 内容 | 现有代码 |
|---|---|---|
| 1 | 新建对外 API 包：`InstallerApp`、`InstallerPage`、默认页面、`Result`、`Host` | 新写 |
| 2 | 安装变量表（YAML ↔ 点分 key、字段声明、`${env:}`、敏感值、错误分类） | 改写 `response/`；`SpecPaths`、`EnvRefs`、`FieldError` 复用 |
| 3 | 页面控制器：顺序、可见性、回退栈、按钮状态、后台回调、跳到第一个缺值的页面 | 替换 `Wizard`、`WizardPage`、`StandardPages`、`InstallerView` 的流程部分 |
| 4 | Vaadin 渲染器：页面骨架与 FormPage 字段 | 复用 `ui/field/*`、`Dialogs`、`Downloads`、`AppShell`、`WebLauncher`、`ExecutionHub` |
| 5 | 终端驱动器（§4） | 替换 `CliRunner` 的校验部分；`CliArgs`、`ConsoleListener`、`Reports` 复用 |
| 6 | 动作与检查基类，对 `Steps`、`Checks`、`Engine` 做适配 | Engine、Steps、Checks、Service、Journal、Target 原样复用，移入 `internal` |
| 7 | 用新 API 重写 `demoapp`，把 44 个测试迁移过去，并补充页面回调测试 | 改写 |
| 8 | 重写 README 开发手册（以 demoapp 为例） | 改写 |

预计：底层约 70% 的代码不动；需要重写的是 UI 流程层、响应文件模型和对外 API。

## 9. 需要你确认的点

1. **`enableFinish(true, false)` 的含义。** 我理解为 `(visible, enabled)`，即“显示、但不可用”。`enablePrev`、`enableNext`、`enableCancel` 同样按这个规则。
2. **安装变量用字符串 key 加类型化 getter**，取代 V1 的强类型 Spec POJO 加注解，见 §3。我建议采用这种方式，它对产品代码最省事。
3. **安装动作挂在 `InstallPage.init()` 里**（install4J 的做法），而不是挂在 `InstallerApp` 上。
4. **页面顺序 = `addXxxPage` 的调用顺序。** framework 只强制两条规则：
   - 必须有 `InstallPage` 和 `FinishPage`，而且它们排在最后；
   - 未调用的标准页面不出现，没有隐式补齐。例如不调用 `addLicensePage`，就没有许可页。
5. **页面回调在终端 `-f` 模式下也会执行**（§4）。所以回调里只能基于变量和 `host()` 做判断，这是有意设计的约束。
6. **v1 不提供直接使用 Vaadin 的“逃生口”。** 自定义页面只能由 `FormPage` 的字段组合而成。如果以后 dbInstall 确实需要特殊控件，再在 framework 里加新的字段类型。
