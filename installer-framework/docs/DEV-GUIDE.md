# installer-framework 维护手册

> 读者：要继续完善 `installer-framework` 本身的人：增加页面、字段类型、动作、检查，修改 Web 界面或执行引擎。
> 只想用框架做安装程序的人，请看 [使用手册](USER-GUIDE.md)。
>
> 设计背景见仓库根目录的 `docs/DBINSTALL-DESIGN.md`（决策 D1–D15）和 `docs/INSTALLER-FRAMEWORK-V2-DESIGN.md`。**以代码为准。**

---

## 1. 设计目标与不可违反的约束

框架的目标是让产品开发者只写业务逻辑：声明页面、字段、动作和检查。下面这些约束是评审时已经定下的，改代码时不能破坏：

| # | 约束 | 落在哪里 |
|---|---|---|
| R1 | **数据红线**：失败时只撤销本次**新建**的内容（已知限制：覆盖已有文件不回滚，见 USER-GUIDE 2.4）；数据目录，以及包含数据目录的目录，永远不删 | `journal/Journal`（框架写死，产品层无法关闭） |
| R2 | 修改目标机之前，先完成全部节点的连接和检查；任何 ERROR 都阻止安装，不改动任何东西 | `engine/Engine` 的阶段顺序 |
| R3 | 同一套页面同时支撑 Web 和终端；终端模式也执行页面回调，从不等待输入 | `flow/PageFlow`、`flow/HeadlessRunner` |
| R4 | SSH 认证用密钥（可带口令）或密码，不检查主机指纹；节点可以是 Linux 或 Windows 10+（OpenSSH Server），框架不限制平台，产品在 `checkNode` 里限制 | `target/SshTarget`、`target/PowerShell`、`NodesPage` |
| R5 | 不要求 root：需要 root 的命令在没有权限时写进 root 脚本 | `engine/PrivilegedScript`、`ActionContext.execPrivileged` |
| R6 | 明文敏感值不落盘：不写日志，不保存进响应文件 | `engine/Redactor`、`flow/ResponseFiles` |
| R7 | Web 没有认证；服务进程在前台运行，由 systemd / WinSW 托管 | `ui/web`、`service/*` |
| R8 | 终端 `-f` 要求响应文件完整；Web 向导可以加载不完整的文件 | `HeadlessRunner` / `PageFlow.load` |
| R9 | **框架代码不写界面文字**：所有面向用户的文字都放进消息资源，中英文 key 一致 | `internal/i18n/I18n` + 资源文件；`I18nTest` 强制检查 |

---

## 2. 包结构与公开边界

```
org.slackerdb.installer                    公开 API：产品只 import 这一个包
org.slackerdb.installer.testing            公开测试工具（InstallerTester、TestRun、TestPayloads、TempDirTarget、FakeProbe）
org.slackerdb.installer.internal           内部实现：产品不能用，可以随时修改
  ├── InstallerRuntime / Launcher / ProductInfo   运行时装配、启动入口
  ├── flow/        页面流程：变量表、翻页、校验、响应文件、终端执行、页面→引擎计划的换算
  ├── engine/      执行引擎：阶段、并行、报告、root 脚本、脱敏、安装标记
  ├── step/        步骤（Step）与内置步骤（Steps：部署 payload、写标记……）
  ├── journal/     Journal：记录本次改动、回滚、数据红线
  ├── check/       检查模型与内置检查（平台、权限、安装目录、磁盘……）
  ├── target/      目标机抽象：本机、SSH、平台探测、提权
  ├── service/     systemd / WinSW 服务托管
  ├── payload/     安装包 payload（tar.gz）读取
  ├── component/   components.yaml 组件清单
  ├── config/      key=value 配置编辑、模板、容量解析
  ├── response/    YAML 读写、ActionSpec、环境变量引用、错误汇总
  ├── i18n/        消息资源（I18n）：语言、查找顺序、占位符、本地化资源文件
  ├── cli/         命令行参数、控制台输出
  └── ui/web/      Vaadin 向导（InstallerView、WebSession）
```

### 2.1 公开 API 的写法约定

- **公开 API 都放在一个包里**，产品只需要一条 `import org.slackerdb.installer.*`。所以 `Field`、`Result` 等也都在这个包里，相关构造器可以做成包内可见。
- **生命周期钩子是 `public`**，由框架调用、产品重载：`init`、`isVisible`、`onEnter`、`validate`、`onNext`、`checkAccess` 等。
- **辅助方法是 `protected final`**，供产品调用、不能重载：`setTitle`、`addTextField`、`getString` 等。
- **上下文靠 ThreadLocal 传递**：
  - `PageFlow.current()` 由 `flow.call(...)` / `flow.run(...)` 设置。
  - 页面、动作、检查在**构造器**里抓取当前的 `PageFlow`，所以它们必须由框架创建（`addXxxPage(Class)`、`addAction(Class)` 用反射创建）。
  - 调用产品代码的地方一律包在 `flow.call/run` 里。
- **不要在公开 API 中暴露 `internal` 类型。** `SystemCheckPage.getReport()`、`FinishPage.getReport()` 返回 `RunReport` 是已知的例外，后续应该换成公开的只读视图。
- 新增的公开方法都要写 Javadoc（中文），并在 `USER-GUIDE.md` 中补充。

---

## 3. 运行时数据流

### 3.1 启动

```
产品 main → InstallerApp.launch(App.class, args)
          → internal.Launcher.run
              ├─ CliArgs.parse
              ├─ --print-sample → ResponseFiles.write(SAMPLE)
              ├─ -f            → HeadlessRunner.run（不加载 Spring/Vaadin）
              └─ 否则          → WebLauncher.start → Spring Boot + Vaadin → WebSession.init
```

`InstallerApp.create` 会先调用 `configure()`，再调用 `check()`。`check()` 验证安装页和完成页在最后两页，并且每类页面只出现一次。

### 3.2 页面流程（`flow/PageFlow`）

`PageFlow` 是一次安装会话的全部状态，Web 和终端模式共用：

- **`VariableStore`**：变量表，同时就是响应文件。
  - key 用点分隔；读入嵌套 YAML 时展平。
  - `install.roles.`、`checks.override.` 是声明过的前缀，前缀后面的部分整体作为一个 key。
  - 字段 `declare` 时登记所属页面；在两个页面重复声明同一个 key 会报错。
  - `set` 时按字段类型规范化值；`validate(Field)` 返回 MISSING / FORMAT 错误。
- **页面实例**：`start()` 时按 `getPages()` 的顺序创建，每个调用一次 `init()`。
- **翻页**：`next()` 调用 `passes(page, interactive)`：
  ```
  字段校验（只校验可见字段）→ page.validate() → page.frameworkChecks()
  → 有 ERROR 停在本页 → 有 WARN 时 interactive 模式调用 confirm
  → page.confirmation() 返回问题时 confirm → page.onNext()
  ```
  - 加载响应文件后的"快进"（`fastForward`）用 `interactive=false`：同样调用 `onNext`，警告不阻断，停在第一个有错误、`confirmation()` 返回问题或 `onNext` 返回 false 的页面。
- **`PageStatus`**：每个页面的字段错误和页面消息，供界面显示。
- **`Interaction`**：`confirm` / `message` 的实现。
  - Web 版（`WebSession.WebInteraction`）弹出对话框，阻塞后台线程等待回答。
  - 终端版（`HeadlessRunner.interaction`）按 `--yes` 回答，并把消息打印出来。

### 3.3 页面 → 引擎计划（`flow/PagesAction`）

引擎只认识 `Action<Spec>` → `Plan`（检查 + 步骤）。`PagesAction` 把页面上的声明换算过去：

| 页面上的声明 | 计划中的内容 |
|---|---|
| 永远有 | 检查 `dir.install`；步骤 `ensureInstallDir`，最后一步 `writeMarker` |
| `InstallPage.isProgramInstall()` 返回 false | 上一行换成检查 `dir.installed`（已有本产品同平台的安装），不加 `ensureInstallDir` / `writeMarker` |
| `InstallPage.getTargetNodes()` 不为 null | 部署信息里的节点换成这些节点（保持 `install.nodes` 中的顺序；不在其中的报 `flow.targetNotInNodes`） |
| 字段 `.dataDirectory()` | 检查 `dir.writable`；步骤 `ensureDir(DATA)`（登记为数据，受红线保护） |
| `SystemCheckPage.addCheck` | `CheckAdapter`：把 `SystemCheck` 包装成引擎的 `Check` |
| `InstallPage.addAction` | `ActionStep`（step id = `action.getId()`）；`isEnabled()` 为 false 的动作不进入计划 |
| 有 `ServiceAction` 且会注册服务 | 检查 `service.manager`：目标平台必须有 systemd 或 WinSW |
| 重载了 `rollback()` / 调用了 `ctx.onRollback` | Journal 中的 `CUSTOM_UNDO` 条目 |

`VarSpec`（继承 `ActionSpec`）把 `install.*` 变量换算成引擎需要的部署信息（模式、节点、SSH、安装目录、组件、角色）。模板变量包含全部变量。

### 3.4 执行引擎（`engine/Engine`）

阶段固定，顺序不能调整（见约束 R2）：

```
VALIDATE → PLAN → CONNECT（全部节点）→ PRECHECK（全部节点）→ EXECUTE（按并行度）→ POSTCHECK → root 脚本汇总 → 报告
```

- **每个节点一个 `Journal`**，执行失败时逆序撤销该节点的改动。
- **`StepContext`** 是步骤看到的世界：target、journal、日志、模板变量、提权。
- **`ExecutionListener`** 把进度推给界面：终端用 `ConsoleListener`，Web 用 `PageFlow.InstallRun` 收集日志。
- **`RunReport`** 汇总结果，决定退出码（0/1/2/3）。

### 3.5 终端模式（`flow/HeadlessRunner`）

1. `ResponseFiles.load` 读入响应文件。未知 key、类型错误、产品不匹配都在这一步报告。
2. `validatePages`：依次对摘要页之前的每个可见页面调用 `onEnter` → `passes(interactive=true)`，把**全部**问题收集起来，有问题就以退出码 1 结束。
3. `flow.startInstall`（同步执行）运行引擎，用 `ConsoleListener` 打印。
4. 依次调用完成页的 `onEnter` 和 `onFinish`，打印完成页消息。
5. 完成页调用了 `setResponseFileChanged()`（`PageFlow.markResponseChanged`，每次 `startInstall` 时清除）时，
   把当前变量按保存规则写到原响应文件旁的 `<原名>.new.yaml`（`HeadlessRunner.updatedResponse()` 也返回这段内容，测试里用 `TestRun.updatedResponse()`）。

### 3.6 Web 模式（`ui/web`）

- **`WebSession`**：全局只有一个流程，多个浏览器窗口看到的是同一个流程，刷新页面不会丢失进度。
  - 页面回调在单独的后台线程 `installer-page` 中执行，期间界面显示"处理中"。
  - 一个 250ms 的定时器把变化推送到各个 UI（Vaadin `@Push`）。
  - 回调中的 `confirm` 通过 `Question` 对象，阻塞等待对话框的回答。
- **`InstallerView`**：
  - 只有在 `renderKey()` 变化时才整体重绘（页面、状态、版本），避免用户输入时输入框失去焦点。
  - 字段按 `Field.Type` 通用渲染（`field()` 方法）。
  - 少数页面有专门的渲染：欢迎页的上传、许可和说明文本、组件树、节点页的"测试连接"、检查表格、摘要、安装进度、完成页的下载。

### 3.7 多语言（`internal/i18n/I18n`）

- **资源文件**：
  - 框架：`src/main/resources/org/slackerdb/installer/i18n/messages.properties`（中文，缺省）和 `messages_en.properties`（英文），UTF-8。
  - 产品：缺省是 `i18n/messages*.properties`。`InstallerApp.create` 在调用 `configure()` 之前注册它；`setMessageBundle` 可以再注册其他文件。
- **查找顺序**：产品的消息文件（后注册的优先）→ 框架。当前语言没有就退回中文；中文也没有就返回 `??key??`，同时记入 `I18n.missingKeys()`。
- **占位符**：`{0}`、`{1}`…… 由自写的 `I18n.format` 按位置替换。不用 `MessageFormat`，避免单引号的坑。
  - `{}` 原样保留，留给 `NodeLog` 的日志占位符。
  - `String.format` 风格的 `%s` 不要放进消息。
- **语言是进程级的**（`I18n.language()`）。Web 只有一个全局会话，终端只运行一次，所以不需要按会话区分。
  - 决定顺序见 `I18n.resolve`：`--lang` → 产品的 `setDefaultLanguage` → `LC_ALL` / `LANG` / JVM Locale → 中文。
  - `Launcher.run` 在解析参数后立即设置语言。
- **切换语言**（`PageFlow.setLanguage`）：
  1. 重新创建全部页面并执行 `init()`。变量表保留；同一个 owner 重新 `declare` 会覆盖字段定义。
  2. 清空页面消息，作废检查报告。
  3. 对当前页调用 `onEnter`。**安装页除外**，因为它的 `onEnter` 会启动安装。
- **Web**：
  - `InstallerView.languageSwitch` 显示在头部右侧。
  - `renderKey` 包含语言和页面实例，切换后会整体重绘。
  - 同时设置 UI 的 Locale、`<html lang>` 和浏览器标签页标题。
- **枚举的显示名**（`RunPhase`、`NodeStatus`、`ServiceStatus`、`Privilege`）在 `label()` 里按 `enum.<类>.<常量>` 取消息，不能在构造时固定。
- **生成的文件**（root 脚本、systemd unit、安装标记、响应文件）里的注释按当时的语言写入。
- **启动脚本** `install.sh` 在 Java 启动之前运行，读不到资源文件，所以自带几句中英文提示：按 `--lang`、`LANG` 选择。`install.bat` 两种语言都输出。

---

## 4. 常见扩展怎么做

### 4.0 增加或修改一条消息

1. 在代码里写 `I18n.t("area.what", 参数...)`；公开 API 的类可以用 `Messages.get`，效果相同。
2. 在 `messages.properties` 和 `messages_en.properties` 中**同时**加上这个 key。
   - key 按区域分组：`page.*`、`check.*`、`step.*`、`engine.*`、`web.*`、`cli.*`、`rsp.*`……
   - 两个文件都按 key 排序。
3. 运行 `I18nTest`，它检查：
   - 中英文 key 一致；
   - 代码中用到的 key 都有定义；
   - 占位符一致；
   - **框架代码里没有中文字符串字面量**。注释不算；`Language` 的本地名称除外。
4. 句子要完整，不要用多个片段拼接，因为英文语序不同。拼接时用 `{0}` 把变量放进句子。
   - 英文需要前导空格的片段（如 `common.paren`），在 properties 文件中写成 `\ `。

### 4.1 增加一个默认页面

以"端口规划页 `PortsPage`"为例：

1. 在 `org.slackerdb.installer` 中新建 `PortsPage extends InstallerPage`：
   - 提供 public 无参构造；
   - 在构造器或 `init` 里声明字段，key 用常量公开（`public static final String X = "..."`）；
   - 覆盖 `defaultTitle()`；
   - 需要框架级检查就覆盖 `frameworkChecks()`；
   - 给产品留出 `public` 钩子（如 `checkPort(Host, int)`）和 `protected final` 的 setter。
   - **注意**：产品子类会重载 `init()`，而且通常不调用 `super.init()`。框架必需的字段要在**构造器**里声明，不能放在 `init()` 里。
2. 在 `InstallerApp` 中加 `addPortsPage(Class<? extends PortsPage>)`（`pages.add(page)`），并把 `PortsPage` 加进 `check()` 的"只能添加一次"列表。
3. 如果需要特殊界面，在 `InstallerView.content()` 中加一个分支。能用通用字段渲染就不要加。
4. 如果页面影响执行计划（例如产生检查或步骤），在 `PagesAction.plan` 中处理。
5. 测试：
   - 在 `fulldemo/FullDemoInstaller` 中用上这个页面；
   - 在 `FullDemoTest` 中加终端场景；
   - 在 `PageFlowTest` 中加翻页场景。
6. 文字：标题、说明、字段标签都用 `I18n.t`，并在两个消息文件中加上对应的 key（见 4.0）。
7. 文档：更新 `USER-GUIDE.md` 第 4 节的表格。

### 4.2 增加一种字段类型

需要改 5 处（可以搜索 `case SIZE` 找到全部位置）：

1. `Field.Type` 枚举；
2. `InstallerPage.addXxxField`；
3. `VariableStore`：`set` 的规范化、`validate` 的格式校验、类型化的读取；
4. `ResponseFiles`：写出格式和注释（例如 LIST 写成 YAML 列表）；
5. `InstallerView.field()`：Web 控件、宽度、提示文字。

最后在 `BuildingBlocksTest` 或 `FullDemoTest` 中覆盖：读、写、校验、保存再读回。

### 4.3 增加一个内置动作

1. 在 `org.slackerdb.installer` 中继承 `InstallAction`：
   - 用 `protected final` setter 配置；
   - 覆盖 `describe()`，它的文字会显示在执行计划里；
   - 在 `execute(ActionContext)` 中实现。
2. **只通过 `ActionContext` 修改目标机**。它的方法都会登记到 Journal，所以能回滚，也受数据红线保护。如果 `ActionContext` 缺少需要的能力，先给它加一个方法，并在方法里登记 Journal。
3. 需要 root 的操作用 `ctx.execPrivileged`，不要自己判断权限。
4. 写测试：成功、失败回滚、重复安装（幂等）、没有 root 时写进脚本。

### 4.4 增加一个内置检查

- 简单的检查：在公开的 `Checks` 中加一个工厂方法，用 `of(id, 说明, Host → Result)` 实现。参数允许写变量 key 或字面值（参考 `diskSpace` 的 `dirOrKey` 处理）。
- 需要读系统信息时：
  - 在 `target/SystemProbe` 加方法，分别实现 `PosixProbe`、`WindowsProbe`（本机 Windows）和 `RemoteWindowsProbe`（SSH 上的 Windows 节点）；
  - 在 `testing/FakeProbe` 中提供可以设置的值；
  - 再通过 `Host` 暴露出去（`flow/HostImpl` 负责实现）。
- **检查 id 是公开契约**：用户会在 `checks.override` 中引用它，所以发布后不能改名。

### 4.5 支持一个新平台的服务托管

1. 实现 `service/ServiceManager`；
2. `supports(Platform)` 返回 true 的平台由它托管；在 `InstallerRuntime` 构造器中和 `SystemdServiceManager`、`WinswServiceManager` 一起注册（也可以用 `InstallerRuntime.builder().serviceManager(...)` 注入）；
3. 确认 `ServiceManagerCheck`（`PagesAction` 中）对该平台返回通过。

---

## 5. 测试

| 测试 | 覆盖 |
|---|---|
| `internal/BuildingBlocksTest` | 组件清单、Glob、容量、KvConf、模板、Redactor、Windows 路径比较、只读文件删除等基础构件 |
| `internal/i18n/I18nTest` | 消息资源：中英文 key 一致、代码中的 key 都有定义、占位符一致、没有硬编码中文、语言解析 |
| `internal/flow/PageFlowTest` | Web 背后的流程（不启动浏览器）：逐页翻页、警告确认、条件页、加载部分响应文件后快进、保存再加载、后台安装 |
| `fulldemo/FullDemoTest` | 用到全部 16 个页面的终端安装，共 46 个场景（其中 1 个只在 Windows 上执行），含 Windows 节点的集群检查、SSH 密码不落盘、文件分发与回滚 |
| `internal/target/PowerShellTest` | 远程 Windows 的命令行构造：参数转义、EncodedCommand、SFTP 路径、CLIXML、Windows 版本门槛 |
| `internal/PlatformRobustnessTest` | 编码回退、进程树终止、符号链接/联接点删除、Windows 路径限制、空 payload |
| `windows/WindowsLocalInstallTest` | **只在 Windows 上执行**：真实 `LocalTarget` + `WindowsProbe`，盘符/中文路径、Windows tar 解压、安装标记、失败回滚 |
| `example/.../HelloInstallerTest` | 示例产品，同时验证公开 API 对外部模块够用 |

`FullDemoTest` 的场景包括：

- 成功安装、日志脱敏、重复安装时确认；
- 缺失值一次全部列出、未知 key、业务规则、条件字段；
- 失败回滚并保留数据、没有 root 时写 root 脚本、不注册服务；
- 端口占用阻断、警告可豁免、缺少服务托管时阻断；
- 自定义组件、集群、节点不可达；
- 从环境变量读密码、保存时不写密码、样例输出；
- 单独测试页面钩子、安装目录放在数据目录内被拒绝；
- 覆盖已有配置后失败能恢复、空/损坏的 `.installed` 被拒绝；
- 卸载：保留数据、`--remove-data`、外部目录拒绝、未加 `--yes` 只打印计划；集群卸载（`--uninstall -f`）：每个节点执行、可重复、节点连不上时整体不执行、SSH 口令不进日志；Web 卸载页（`InstallerTester.uninstallFromWizard`）：取向导里的值、手填、缺项、`${env:}` 引用保持到执行时；
- Windows 保留名/长路径被拒绝。

运行全部测试：

```bash
# 仓库根目录；离线可用；-Dvaadin.skip 跳过前端构建
mvn -o test -pl installer-framework,installer-framework/example -Dvaadin.skip=true
```

`InstallerTester` 用 `TempDirTarget` 代替真实目标机：

- 文件操作落在临时目录里；
- 平台、root、端口、内存都可以模拟；
- 需要 root 的命令只记录下来，不真正执行。

所以**它测不到真实的 systemd、WinSW 和 SSH**，这些需要实机验证（见第 8 节）。Windows 本机安装由
`WindowsLocalInstallTest` 用真实 `LocalTarget` / `WindowsProbe` 覆盖；WinSW 目前只验证 XML 生成和 root 脚本，
没有真正注册系统服务。

### 5.1 Web 界面的验证

目前没有自动化的浏览器测试。修改 `InstallerView` 后，至少手工走一遍：

1. 生成一个最小安装包，例如用 `TestPayloads` 写个小程序生成到临时目录；
2. 运行 `HelloInstaller --package-home <包目录> --port 18089 --no-browser`；
3. 用浏览器走完全部页面：许可没有接受时停在本页、目录校验错误、检查表格、摘要、"开始安装"的确认对话框、安装进度、完成页。

开发时曾用 Playwright（复用本机 Chrome，设置 `PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1`）做过这个流程。把它固化成 CI 测试是待办事项。

---

## 6. 编码约定

- **Java 21，不引入新的依赖。**
  - YAML 用 SnakeYAML，并且使用严格的解析器：`yes`/`on` 不会被当成布尔值。
  - SSH 用 JSch。
  - 不使用 Bean Validation：v2 已经移除 hibernate-validator。
- 面向用户的文字（界面、日志、错误）一律放进消息资源（R9），同时写好中文和英文。错误信息要说明"怎么办"：检查失败时用 `hint`。
- 日志和报告中任何可能是敏感值的内容都要经过 `Redactor`。
- 产品代码抛出的异常，统一用 `PageFlow.rootMessage(e)` 转成一句话，不要把堆栈显示给用户。
- 修改目标机的操作必须可以回滚，或者明确标为不可回滚并写日志说明。

---

## 7. Windows 注意事项

在 Windows 上维护/扩展框架时，下面这些点已经有专门的实现和测试，不要改回去：

- **路径比较区分大小写会出数据事故**：`TargetPaths.isSameOrUnder` 对盘符路径和 UNC 路径按不区分大小写比较。
  `C:/App` 和 `c:/app/data` 必须被判为同一棵树，否则回滚时可能把数据目录当成程序目录删掉。
- **`isWritable` 用探针文件**：`Files.isWritable` 在 Windows 上按 ACL 判断，受限令牌 / 低完整性级别下会误报。
  `LocalTarget.isWritable` 在最近的已存在上级目录里创建再删除一个临时文件；用 `createTempFile` 保证
  `onEachHost` 并行检查多个节点时不会撞名。
- **`.bat` 用 UTF-8 + `chcp 65001`**：`PrivilegedScript` 生成的 root 脚本和 `install.bat` 都这样处理；
  否则中文安装路径在 `cmd.exe` 里会解析失败。
- **WinSW 不能直接启动 `.cmd`/`.bat`**：`WinswServiceManager.renderXml` 会把这类命令改成 `cmd.exe /c ...`。
- **只读文件和重解析点**：`LocalTarget.delete` 先清 `dos:readonly`；`deleteRecursive` 用自写递归，不进入符号链接/junction。
- **Windows 路径限制**：`Checks` 在安装前用 `WindowsPaths` 拒绝保留名（`CON`/`NUL`/`COM1`…）、非法字符、
  结尾点/空格和超过 `MAX_PATH` 的路径（`install.dir` 与 payload 相对路径组合）。
- **UNC 与盘符根**：`TargetPaths.normalize` 保留 `//server/share`，`parent` 不会越过共享根；`isRoot` 拒绝删除共享根。
- **文本编码**：`TextCodec` 先严格 UTF-8，失败回退 `native.encoding`；改写已有文件沿用原编码/BOM。
- **超时杀进程树**：`LocalTarget.exec` 先杀后代快照，Windows 再用 `taskkill /T /F` 兜底。
- **远程 Windows 节点（`SshTarget` 的 Windows 分支）**：
  - 连接时先跑 `uname`，失败（或是 Git Bash / Cygwin 的 `MINGW*`/`CYGWIN*`）再用 PowerShell 探测 Windows：架构、版本、用户、是否管理员、临时目录。
  - 每条命令包成 `powershell.exe -EncodedCommand <base64>`（`PowerShell.encodedCommand`）：base64 不需要任何转义，sshd 的默认 shell
    是 cmd 还是 PowerShell 都一样。超过 cmd 命令行上限（约 7600 字符）的脚本先 SFTP 上传成带 BOM 的 `.ps1` 再执行。
  - `exec(List)` 不走 PowerShell 的参数传递（5.1 会丢参数里的双引号），而是用 `ProcessStartInfo`，参数行按
    `CommandLineToArgvW` 规则由 `PowerShell.quoteArg` 拼好；`execShell` 是 `cmd.exe /d /s /c "..."`，与本机一致。
  - 脚本统一 `$ErrorActionPreference='Stop'` 加 try/catch，错误写 stderr、退出码 1；残留的 CLIXML 由 `PowerShell.cleanStderr` 去掉。
    5.1 在 Stop 模式下会把外部程序的 stderr 当异常，脚本里调用外部程序要包 try/catch。
  - 文件操作用 .NET API；`deleteRecursive` 不进入重解析点；SFTP 路径写成 `/C:/x`（`PowerShell.sftpPath`）；
    上传校验用 `Target.sha256`（Windows 为 `Get-FileHash`）。
  - 远程 Windows 只要求 Windows 10 / Server 2016+ 自带的东西：PowerShell 5.1、`tar.exe`、OpenSSH Server。
- **打包/换行**：`pack.sh` 会去掉 `pack.conf` 和模板里的 CR（兼容 Windows 工作区）；`.gitattributes`
  把 `*.conf`/`*.tmpl` 固定为 LF，`*.bat`/`*.cmd`/`*.ps1` 为 CRLF；`pack.ps1` 使用 UTF-8 BOM，
  Windows PowerShell 5.1 也能解析。

## 8. 已知缺口与待办

| 项 | 说明 |
|---|---|
| 实机验证 | systemd 单机安装/卸载已在 Rocky Linux 9.5 aarch64 实测；SSH 集群（Linux 与 Windows 节点）、WinSW 真正注册服务还没有在真实环境跑过，步骤见 `WINDOWS-CLUSTER-TEST.md` |
| 浏览器自动化测试 | 见 5.1 |
| `RunReport` 暴露在公开 API 中 | 应该提供公开的只读视图 |
| 卸载 / 升级 | 卸载已实现（停止/注销服务、删除程序目录、可选 `--remove-data`；本机用 `--install-dir`，集群用安装的响应文件 `-f`；Web 向导欢迎页的“卸载…”入口，`UninstallForm` + `PageFlow.startUninstall`）；升级/迁移仍缺 |
| 更多语言 | 目前只有中文和英文。增加语言需要：`Language` 加一个常量（带文件后缀），加一份消息文件，`install.sh` 加提示 |
| Web 多会话 | 设计上就是单一全局会话（安装程序一次只服务一个安装者） |
| 文件编码 | 本机目标与远程 Windows 节点按 UTF-8 → 本地编码回退，修改已有文件沿用原编码与 BOM；远程 Linux 节点按 UTF-8 |
| Windows 原生打包 | `pack.ps1` 已提供；`pack.sh` 仍需要 bash。两者共用 `pack.conf` |
| 安装包完整性 | `install.sh` / `install.bat` 解压 JDK 时不校验 `SHA256SUMS`；Java 侧只校验 payload。产品决定暂不处理 |
| tar 路径穿越 | 解压前没有拒绝 payload 中的 `..` / 绝对路径条目，恶意安装包可写出安装目录。产品决定暂不处理 |
| 跨平台换行 | `pack.conf` / `*.tmpl` 用 LF；`pack.sh` 已兼容 CRLF 工作区（source 前去掉 `\r`，render 时去掉模板 `\r`） |
