# installer-framework 使用手册

> 读者：用 `installer-framework` 给自己的产品做安装程序的人。
> 你只需要关心业务：有哪些页面、要用户填什么、装哪些文件、执行什么命令。界面、终端模式、远程执行、检查、回滚、日志都由框架负责。
>
> 想修改框架本身的人，请看 [维护手册](DEV-GUIDE.md)。

术语：

- **Web 向导**：不带 `-f` 启动的浏览器界面。
- **终端安装**：`install.sh -f <响应文件>`，无界面，适合批量和自动化。
- **响应文件**：一个 YAML 文件，记录用户在向导里填写的全部值。

---

## 1. 五分钟上手

最快的方式是复制 [`example/`](../example/README.md)：它就是一个完整的安装程序，有 8 个页面、3 个安装动作，还有测试和打包配置。

一个安装程序由三部分组成：

```java
public class HelloInstaller extends InstallerApp {
    public static void main(String[] args) {
        launch(HelloInstaller.class, args);
    }

    @Override
    public void configure() {
        // 1. 产品信息
        setProductId("hello");
        setProductName("Hello Server");
        setVersion("1.0.0");

        // 2. 页面：调用顺序就是页面顺序
        addWelcomePage(HelloWelcomePage.class);
        addLicensePage(HelloLicensePage.class);
        addSelectSoftwareTargetPage(HelloTargetPage.class);
        addPage(HelloSettingsPage.class);
        addSystemCheckPage(HelloCheckPage.class);
        addSummaryPage(SummaryPage.class);         // 不用改就直接传默认类
        addInstallPage(HelloInstallPage.class);    // 3. 安装动作在安装页里列出
        addFinishPage(FinishPage.class);
    }
}
```

页面类继承框架的默认页面，只重载需要改的方法：

```java
public class HelloTargetPage extends SelectSoftwareTargetPage {
    @Override public void init() { setDefaultTargetDirectory("/opt/hello"); }

    @Override public Result checkAccess(Host host, String dir) {
        Result r = super.checkAccess(host, dir);     // 保留框架的检查
        if (!r.isOk()) return r;
        return dir.contains(" ") ? Result.error(DIR, "路径不能包含空格") : Result.ok();
    }
}

public class HelloInstallPage extends InstallPage {
    @Override public void init() {
        addAction(InstallFilesAction.class);   // 复制程序文件
        addAction(HelloConfigAction.class);    // 生成配置
        addAction(HelloService.class);         // 注册服务
    }
}
```

**只需要 import `org.slackerdb.installer.*` 一个包。** 不要使用 `org.slackerdb.installer.internal.*`，那是框架内部实现，随时会变。

---

## 2. 核心概念

### 2.1 页面的生命周期

页面类由框架创建，必须有 public 无参构造。生命周期方法按下面的顺序被调用：

| 方法 | 何时调用 | 典型用途 |
|---|---|---|
| `init()` | 创建后调用一次 | 设标题和说明、声明字段、设默认值 |
| `isVisible()` | 每次计算页面列表时 | 按条件跳过页面，例如"没有选某个组件时不显示它的设置页" |
| `onEnter()` | 每次进入页面时 | 根据前面页面的值调整显示 |
| `validate()` | 点"下一步"时，在字段校验之后 | 跨字段的业务规则 |
| `confirmation()` | 校验全部通过之后 | 返回要用户确认的问题；回答“否”则留在本页。不需要确认时返回 null |
| `onNext()` | 确认之后（加载响应文件后快进经过时也调用） | 保存派生值；返回 false 则留在本页 |
| `onPrev()` | 点"上一步"时 | 返回 false 则不允许后退 |
| `onCancel()` | 点"取消"时 | 返回 false 则不允许取消 |

"下一步"按顺序执行以下步骤，任何一步出错都会停在本页：

```
字段校验（必填/格式/范围）→ validate() → 框架检查（frameworkChecks）→ 警告需要用户确认 → confirmation() → onNext()
```

**终端安装也执行同样的回调。** 框架按页面顺序"虚拟地"走一遍可见页面，依次调用 `onEnter`、校验和 `onNext`，把所有页面的问题一次列出来。所以你写的规则在两种模式下都会生效。

两种模式的差别只有两处：

- `confirm()` 和 `confirmation()`：在终端模式下，只有加了 `--yes` 才回答"是"，否则回答"否"。
- 警告：在终端模式下只打印，不阻断。

需要区分模式时，用 `isHeadless()` 判断。

### 2.2 字段与变量

字段在 `init()` 里声明。每个字段有一个 key，它同时是三样东西：

1. **变量名**：用 `getString("hello.greeting")` 读取，用 `set(...)` 写入；
2. **响应文件路径**：`hello.greeting` 对应 YAML 中的 `hello:` 下的 `greeting:`；
3. **模板与命令中的占位符**：`${hello.greeting}`。

字段方法：

| 方法 | 类型 | 说明 |
|---|---|---|
| `addTextField` / `addTextArea` | 字符串 | |
| `addIntegerField` | 整数 | 可加 `.range(min, max)` |
| `addPortField` | 端口 | 1–65535 |
| `addCheckbox` | 布尔 | 默认 false，默认可选 |
| `addChoice` | 单选 | 用 `.choice(value, label)` 添加选项 |
| `addDirectoryField` / `addFileField` | 路径 | |
| `addSizeField` | 容量 | 如 `512MB`、`2GB` |
| `addPasswordField` | 敏感值 | 不写日志，保存响应文件时不写明文 |
| `addListField` | 字符串列表 | Web 上每行一个，YAML 中是列表 |
| `addNodesField` | 节点列表 | 每一项是 `Node`：主机、操作系统、SSH 登录、程序目录，Web 上逐个添加和编辑，见第 8 节；用 `getNodeList(key)` 读取，`getList(key)` 只返回主机名 |
| `addNodeDirsField` | 节点和目录列表 | 从 `install.nodes` 中选择全部或部分节点，并为每个选中的节点填写一个或多个目录，用于只装在部分节点上的服务。用 `getNodeDirs(key)` 读取（每一项是 `NodeDirs`：`host`、`address`、`dirs`），`getList(key)` 只返回主机名。缺省选中全部节点；页面要放在节点页之后 |
| `addButton(label, 动作)` | 不是变量 | 点击后执行，返回的 `Result` 显示在按钮下方，例如“测试连接”；终端模式不执行 |
| `addLabel` / `addSection` | 只显示 | 不是变量 |

每个 `addXxx(key, label)` 都有单参数版本 `addXxx(key)`：标签取消息 `<key>.label`，说明取 `<key>.help`（如果有），见 2.5。

字段的链式设置：

```java
addPortField("hello.port", "服务端口")
    .defaultValue(8080)
    .help("其他机器通过这个端口访问")
    .visibleWhen(v -> v.getBool("hello.network"));   // 条件显示：不显示时不校验、不保存

addDirectoryField("hello.dataDir", "数据目录")
    .dataDirectory();          // 红线：创建、检查可写，永远不会被删除（见 2.4）；只用于部分节点时再加 .onlyOnNodes(...)

addTextField("hello.note", "备注").optional();   // 有值字段默认必填，.optional() 改为可选
```

- `.unavailableWhen(选项值, () -> 原因)`：单选的某个选项有时不能选，例如安装包里没有它需要的文件。返回 null 表示可以选；否则界面上禁用它并显示原因，响应文件选了它时报错。
- `.readOnly()`：只显示，不能修改。
- `.notSaved()`：不写入保存的响应文件，例如"确认密码"。
- `.placeholder(...)`：输入框里的提示文字。

**key 的规则**：

- 用点分隔的小写名字。
- 同一个 key 不能在两个页面重复声明，否则启动时报错。
- 顶层的 `product` 和 `version` 由框架保留。
- 框架页面使用的 key 见第 4 节，自定义页面不要占用。

**环境变量**：响应文件中的任何值都可以写成 `${env:NAME}`，执行时从环境变量读取，适合密码。

### 2.3 Result：给出检查结论

页面钩子、`validate()` 和系统检查都返回 `Result`：

```java
Result.ok()
Result.info("当前以普通用户运行")                   // 提示
Result.warn("内存小于建议值")                       // 警告：Web 上需要用户确认才能继续
Result.error("路径不能包含空格")                    // 错误：不能继续
Result.error("hello.port", "端口被占用")            // 带 key：错误显示在该字段旁边
```

### 2.4 安全红线（框架保证）

- 安装失败时，只撤销**本次新建**的文件、目录和服务注册。
- **已知限制：覆盖已有文件不会回滚。** Journal 只记录“新建”的对象；重复安装时被覆盖的已有文件
  （程序文件、配置文件、`.installed`、服务 XML 等）在后面步骤失败后保持被改后的内容，不会恢复成旧内容。
  需要保证可恢复时，请在重复安装前自行备份安装目录中的配置。
- **永远不删除数据目录**：用 `.dataDirectory()` 声明的目录，以及 `ActionContext.createDataDirectory()` 创建的目录，在回滚时都会保留。
- 程序目录不能放在数据目录里面（`SelectSoftwareTargetPage` 默认检查）。
- 修改目标机之前，先执行全部检查；任何 ERROR 都会在**修改之前**阻止安装。
- 密码类字段不写日志，保存响应文件时也不写明文。

### 2.5 多语言（中文 / 英文）

框架支持中文和英文两种界面语言：

- Web 向导每一页的**右上角**都有"中文 | English"切换。
- 终端安装用 `--lang zh|en` 选择语言。
- 没有指定时，依次按 `setDefaultLanguage(...)`、系统语言（`LC_ALL` / `LANG`）决定，最后缺省为中文。

**框架自己的全部文字都来自消息资源**，包括页面、按钮、校验、检查、日志、报告、响应文件注释和命令行帮助。

产品的文字也应该放进消息资源。把下面两个 UTF-8 文件放在 classpath 上，这就是缺省位置，不需要任何配置：

```
src/main/resources/i18n/messages.properties      中文
src/main/resources/i18n/messages_en.properties   英文（key 必须与中文一致）
```

```properties
# i18n/messages.properties（注意：properties 文件只有行首的 # 是注释，行尾的 # 会成为值的一部分）

# 产品显示名：定义后代替 setProductName，并随语言切换
product.name=Hello Server
hello.settings.title=Hello 设置
# 字段标签 <字段key>.label、字段说明 <字段key>.help（可选）
hello.greeting.label=问候语
hello.dataDir.help=已有内容会保留
# {0} {1}… 按位置替换
hello.greeting.tooLong=问候语不能超过 {0} 个字
# 组件显示名 component.<id>.name
component.server.name=服务端
```

代码中只写 key：

```java
setTitle(msg("hello.settings.title"));
addTextField("hello.greeting");                              // 只给 key：标签、说明自动取消息
addChoice("hello.mode").choice("fast").choice("safe");       // 选项文字取 hello.mode.fast / hello.mode.safe
return Result.error("hello.greeting", msg("hello.greeting.tooLong", 80));
```

可以使用消息资源的地方：

| 位置 | 方法 |
|---|---|
| 页面、动作、检查、`InstallerApp` | `msg(key, 参数...)` |
| 其他地方 | `Messages.get(key, 参数...)`、`Messages.has(key)`、`Messages.language()` |
| 许可协议、安装说明这类整段文本 | `setLicenseResource("LICENSE.txt")`：英文界面自动使用同目录下的 `LICENSE_en.txt`，没有就用原文件 |

需要知道的几点：

- **切换语言时页面会重新创建**：`init()` 重新执行，所以在 `init()` 里取的文字也会换成新语言。已经填写的值、当前位置都保留。因此不要在页面对象的字段里保存用户数据，要用 `set(key, value)`。
- **产品可以覆盖框架的任何一句话**：在自己的消息文件里写同样的 key 即可。例如 `page.summary.next=立即安装`。框架的 key 见 `org/slackerdb/installer/i18n/messages.properties`。
- **英文缺某个 key 时显示中文；两种语言都缺时显示 `??key??`。** 测试中用 `InstallerTester.missingMessages()` 检查（见第 9 节）。
- 消息格式不是 `MessageFormat`：单引号、普通的 `{}` 都原样输出，不需要转义。

---

## 3. 运行方式

| 命令 | 作用 |
|---|---|
| `install.sh` | 启动 Web 向导（默认端口 8088，监听所有网卡，没有登录保护） |
| `install.sh --port 9000 --no-browser` | 指定端口，不自动打开浏览器 |
| `install.sh --lang en` | 英文界面（Web 向导和终端都适用） |
| `install.sh -f x.yaml` | 终端安装：响应文件必须完整，否则列出全部缺失项并退出 |
| `install.sh -f x.yaml --dry-run` | 预演：只校验和检查，不修改任何东西 |
| `install.sh -f x.yaml --yes` | 页面上的 `confirm()` 问题一律回答"是" |
| `install.sh --print-sample` | 输出带注释的完整响应文件样例 |
| `install.sh --uninstall --install-dir <目录> --yes` | 卸载本机（见下） |
| `install.sh --uninstall -f x.yaml --yes` | 按安装用的响应文件卸载，有多个节点时在每个节点上执行（见下） |

**退出码**：

| 退出码 | 含义 |
|---|---|
| 0 | 成功 |
| 1 | 校验或检查失败，没有做任何改动 |
| 2 | 执行失败，已回滚 |
| 3 | 集群中部分节点失败 |

### 卸载

```
install.sh --uninstall --install-dir /opt/hello --yes                 # 卸载，保留数据目录
install.sh --uninstall --install-dir /opt/hello --remove-data --yes   # 同时删除数据目录
install.sh --uninstall --install-dir /opt/hello                       # 不加 --yes：只列出计划，不改动（退出码 1）

install.sh --uninstall -f install.yaml --yes                          # 按安装用的响应文件卸载（一个或多个节点）
install.sh --uninstall -f install.yaml --dry-run                      # 预演：连接每个节点、列出计划，不改动
```

**卸载其他节点**用安装时的响应文件（或 Web 向导保存的那份）：从中取 `install.nodes` 里每个节点的登录和程序目录，其他页面的内容不检查。密码照常可以写成 `${env:变量名}`，日志里不出现明文。

- 先连接全部节点，有任何节点连不上就整体不执行（退出码 1），不会只卸载一部分；
- 连上后各节点独立执行，某个节点失败不影响其他节点（退出码 3）。修好后可以再执行一次：已经卸载的节点
  目录已不在，会直接跳过；
- `--install-dir` 让全部节点都改用这个程序目录；`--remove-data` 在每个节点上删除各自登记的数据目录；
- Windows 节点同样适用（服务按 `service/*.exe` 注销）。

卸载按顺序做三件事：**停止并注销服务 → 处理数据目录 → 删除程序目录**。

- 只处理带 `.installed` 标记的目录；没有标记（不是本程序装的）一律拒绝，退出码 2。
- 服务来自安装时写下的 `.install/services`（Windows 另外扫描 `service/*.exe`）。
- 数据目录来自 `.install/data-paths`。默认**保留**；只有明确加 `--remove-data` 才删除。
  数据路径是根目录、不是绝对路径或包含安装目录时拒绝删除。
- 符号链接 / Windows 联接点只删除链接本身，**不会**删除它指向的内容。
- 没有 root/管理员权限时，注销服务的命令写入脚本，**程序目录和数据暂不删除**（服务的可执行文件还在里面）；
  以管理员执行脚本后，再手工删除安装目录。
- 卸载需要保留安装包（`install.sh` 在包里）。

**Web 向导里卸载**：欢迎页下方有“卸载已有的安装 → 卸载…”（产品可以在 `WelcomePage.init()` 里
`setAllowUninstall(false)` 去掉）。卸载页的内容取自向导里已经填写的值，也可以“从响应文件填入”（安装时用的或保存的那份），
再按需修改：部署方式、程序目录、节点、SSH 登录、是否删除数据目录。

- “预演”只连接、列出计划，不改动；“卸载”先确认，勾选删除数据目录时要输入程序目录才能确认；
- 执行中显示每个节点的进度和日志，可以中止（当前步骤完成后停止，已注销的服务、已删除的文件不会恢复）；
- 口令字段可以写 `${env:变量名}`，执行时才展开；从响应文件填入时也保持引用，不显示明文；
- 执行规则与命令行相同：有节点连不上时整体不执行，各节点独立，可以重复执行。
- 在安装前版本留下的目录里没有 `.install/services`：Linux 上的服务需要手工注销，Windows 会按 `service/*.exe` 扫描。

Web 向导可以在首页加载响应文件，**允许不完整**：加载后直接跳到第一个缺值的页面。在任何页面都可以"保存响应文件"，之后用它做终端安装。

---

## 4. 默认页面

框架提供 16 个页面，每类页面最多添加一次（`addPage` 添加的自定义页面不限数量）。安装页和完成页必须是最后两页。

| 页面 | 添加方法 | 变量 | 可以重载/调用 |
|---|---|---|---|
| `WelcomePage` | `addWelcomePage` | — | `setAllowLoadResponseFile(bool)`；不显示"上一步" |
| `LicensePage` | `addLicensePage` | `license.accepted` | `setLicenseResource(classpath)` / `setLicenseText`；必须接受 |
| `ReadmePage` | `addReadmePage` | — | `setText` / `setTextResource`：安装须知、版本说明 |
| `DeploymentModePage` | `addDeploymentModePage` | `install.mode`（standalone/cluster，旧值 local 等同 standalone） | `setDefaultMode`、`setAllowCluster` |
| `NodesPage` | `addNodesPage` | `install.nodes`（每个节点的操作系统、登录、程序目录） | 单机和集群都显示：单机缺省只有 `local`（本机），可以增加节点或去掉 `local`；检查登录和操作系统，缺省还要求平台一致（`setRequireSamePlatform(false)` 允许混合平台）；重载 `checkNode(Host)` |
| `SelectSoftwareTargetPage` | `addSelectSoftwareTargetPage` | `install.dir`（没有自己目录的节点使用） | `setDefaultTargetDirectory`、`getTargetDirectory`；重载 `checkUid(Host)`、`checkAccess(Host, dir)` |
| `InstallTypePage` | `addInstallTypePage` | `install.type` | `addType(value, label, 组件...)`、`addCustomType(label)`、`isCustom`、`getSelectedComponents` |
| `ComponentsPage` | `addComponentsPage` | `install.components` | `setDefaultSelected`；没有组件清单或不是"自定义"安装类型时隐藏；自动处理必选与依赖 |
| `DataDirectoryPage` | `addDataDirectoryPage` | `data.dir`（数据目录） | `setDefaultDataDirectory`；重载 `checkDataDirectory(Host, dir)` |
| `AdminAccountPage` | `addAdminAccountPage` | `admin.user`、`admin.password`、`admin.passwordConfirm` | `setDefaultUser`、`setUserEditable`、`setMinPasswordLength`；重载 `checkPassword` |
| `ServiceOptionsPage` | `addServiceOptionsPage` | `service.register`、`service.start`、`service.user` | 用户可以选择不注册服务；`ServiceAction` 自动遵守。只需要“是否立即启动”时用 `SummaryPage` 的 `addStartOption` |
| `FormPage` | `addPage` | 自己声明 | 空白页面，用来做自定义页面 |
| `SystemCheckPage` | `addSystemCheckPage` | — | `addCheck(...)`；进入页面时执行检查，可以"重新检查" |
| `SummaryPage` | `addSummaryPage` | `service.start`（调用了 `addStartOption` 时） | `addStartOption(显示条件)`：增加“安装完成后立即启动服务”选项；列出全部设置和执行计划；"下一步"按钮显示为"开始安装"；重载 `summary()` |
| `InstallPage` | `addInstallPage` | — | `addAction(...)`；显示进度和日志，可以中止；开始安装后不能后退 |
| `FinishPage` | `addFinishPage` | — | `setSuccessMessage` / `setFailureMessage`（可以用 `${变量}`）；重载 `onFinish()` |

所有页面都可以使用以下 `InstallerPage` 方法：

- 文字：`setTitle`、`setMessage`、`setNextLabel`；消息资源：`msg(key, 参数...)`、`getLanguage()`
- 按钮：`enablePrev` / `enableNext` / `enableFinish` / `enableCancel(visible, enabled)`
- 读写变量：`getString` / `getInt` / `getBool` / `getList` / `set`
- 环境：`getProductName`、`getVersion`、`isCluster`、`isWindows`、`isHeadless`
- 目标机：`host()` 返回第一个节点，`hosts()` 返回全部节点，`onEachHost(h -> Result)` 对每个节点执行检查并汇总
- 交互：`confirm(问题)`、`info` / `warn` / `error(消息)`

`Host` 是对目标机的**只读**访问：

- 基本信息：`isRoot`、`canElevate`、`user`、`platform`
- 文件：`exists`、`isDirectory`、`isEmptyDirectory`、`isWritable`、`readText`、`list`
- 程序目录：`installDir`（这个节点的，不要用 `getString("install.dir")`）
- 其他：`isPortInUse`、`commandExists`、`connectError(host, port)`（从这个节点能否连上某个地址）、`exec`

本机和 SSH 远程节点用的是同一套接口。

> **Windows 默认目录**：`SelectSoftwareTargetPage` 默认 `C:\<productId>`，`DataDirectoryPage` 默认
> `C:\<productId>-data`。普通用户在 Windows 上通常没有 `C:\` 根目录写权限；框架暂不修改这两个默认值，
> 产品应使用 `setDefaultTargetDirectory` / `setDefaultDataDirectory` 改到 `%LOCALAPPDATA%` 或
> `%ProgramData%` 下，否则用户会看到“父目录不可写”。

### 4.1 组件与安装类型

如果产品可以分组件安装，在 classpath 根目录放一个 `components.yaml`（或用 `setComponentsResource` 指定位置）：

```yaml
components:
  - id: server
    name: 服务端
    required: true
    payload: ["bin/**", "lib/**"]      # 这个组件包含安装包里的哪些文件
  - id: extras
    name: 附加组件
    children:
      - id: tools
        name: 命令行工具
        dependsOn: [server]
        payload: ["tools/**"]
      - id: docs
        name: 文档
        payload: ["docs/**"]
```

`InstallFilesAction` 只复制选中组件的文件。在动作里可以用 `isComponentSelected("tools")` 判断是否选中了某个组件。

**内部组件**：写了 `internal: true` 的组件不在组件页上显示，也不能在响应文件里选择，由安装程序决定装到哪些节点。
重载 `InstallFilesAction` 的 `extraComponents`，返回当前节点还要安装的内部组件：

```java
public class ProgramFiles extends InstallFilesAction {
    @Override protected List<String> extraComponents(ActionContext ctx) {
        return getList("hello.storage.nodes").contains(ctx.node()) ? List.of("storage") : List.of();
    }
}
```

---

## 5. 自定义页面

```java
public class HelloSettingsPage extends FormPage {
    @Override public void init() {
        setTitle("Hello 设置");
        addTextField("hello.greeting", "问候语").defaultValue("Hello, world");
        addIntegerField("hello.interval", "间隔（秒）").defaultValue(60).range(1, 3600);
        addCheckbox("hello.tls", "启用 TLS");
        addFileField("hello.cert", "证书").visibleWhen(v -> v.getBool("hello.tls"));
    }

    @Override public Result validate() {
        return getString("hello.greeting").length() > 80
                ? Result.error("hello.greeting", "不能超过 80 个字") : Result.ok();
    }

    @Override public boolean isVisible() {
        return !isWindows();               // 按条件跳过整页
    }
}
```

需要连接目标机做检查时，用 `onEachHost`。下面的检查在集群模式下会对每个节点执行：

```java
@Override public Result validate() {
    int port = getInt("hello.port");
    return onEachHost(h -> h.isPortInUse(port) ? Result.error("hello.port", "端口 " + port + " 已被占用") : Result.ok());
}
```

---

## 6. 安装动作

动作写在安装页里，按 `addAction` 的顺序执行；在集群模式下，每个节点各执行一遍。

### 6.1 框架提供的动作

| 动作 | 设置 | 说明 |
|---|---|---|
| `InstallFilesAction` | — | 把安装包里（选中组件）的程序文件复制到安装目录；新建的文件可以回滚，被覆盖的已有文件不会恢复 |
| `RenderTemplateAction` | `setTemplate(classpath模板, 目标相对路径)`、`setOverwrite`、`putVariable` | 用 `${变量}` 模板生成文件 |
| `EditConfigAction` | `setFile`、`put(key, value)` | 修改 `key=value` 格式的配置文件，保留注释 |
| `ExecAction` | `setCommand(...)`、`setUndoCommand(...)`、`setPrivileged` | 执行命令；`setPrivileged(true)` 表示需要 root，没有 root 时写进 root 脚本 |
| `ServiceAction` | `setServiceName`、`setDescription`、`setCommand`、`setUser`、`setWorkDir`、`setEnv`、`setAfter`、`setStartAfterInstall`、`setAlwaysStart`（不管用户是否选择启动）、`setWaitForPort` | 注册 systemd（Linux）或 WinSW（Windows）服务并启动；服务进程必须在前台运行 |

用法：继承一个动作类，在 `init()` 里调用 setter：

```java
public class HelloService extends ServiceAction {
    @Override public void init() {
        setServiceName("hello-server");
        setCommand("${installDir}/bin/hello-server", "${installDir}/conf/hello.conf");
        setWaitForPort("hello.port", Duration.ofSeconds(30));    // 启动后等端口可连
    }
    @Override public boolean isEnabled() {
        return isComponentSelected("server");                    // 按条件跳过
    }
}
```

模板和命令中可以使用的占位符：

- 全部变量（`${hello.port}`）；
- 内置变量 `${installDir}`、`${node}`、`${platform}`、`${user}`、`${product}`、`${version}`。

### 6.2 自己写动作

```java
public class InitDataAction extends InstallAction {
    @Override public void init() { setDisplayName("初始化数据"); }

    @Override public void execute(ActionContext ctx) throws Exception {
        if (ctx.exists("${hello.dataDir}/catalog")) {
            ctx.log("已有数据，跳过初始化");               // 重复安装要幂等
            return;
        }
        ctx.writeText("${hello.dataDir}/catalog", "v1");
        ctx.exec("${installDir}/bin/hello-init", "--data", "${hello.dataDir}");
    }
}
```

`ActionContext` 的文件操作**会自动记录，失败时自动回滚**。路径支持 `${...}`；相对路径相对于安装目录。

| 方法 | 说明 |
|---|---|
| `writeText` / `writeTextIfAbsent` / `copy` / `move` / `delete` / `mkdirs` | 文件操作；新建的对象可回滚，覆盖已有文件**不会**恢复旧内容 |
| `createDataDirectory(path)` | 创建数据目录：失败时**不会**删除 |
| `distribute(源, 目标)` | 把控制机上的文件或目录分发到当前节点（集群时每个节点各一次）。源的相对路径相对安装包目录，目标的相对路径相对安装目录。目录先打成 tar.gz，上传、校验 SHA-256、在节点上解压；本机安装直接复制。新建的目标目录和新出现的顶层文件/目录可回滚 |
| `renderTemplate(resource)` | 渲染 classpath 模板，返回文本 |
| `exec(...)` / `tryExec(...)` | 执行命令：`exec` 非 0 退出时抛异常；`tryExec` 返回结果 |
| `execPrivileged(说明, 命令...)` | 需要 root 的命令：有 root 就执行，没有就写进 root 脚本，安装结束时提示用户执行 |
| `list(dir)` | 目录下的文件名（目录不存在时为空），例如按版本号查找 jar |
| `startService` / `stopService(name)` | 启动（已运行时重启）/ 停止服务；没有权限时写进 root 脚本 |
| `unregisterService(name)` | 停止并注销服务，同时从 `.install/services` 中去掉它（卸载时不再处理）；不会被回滚 |
| `removeInstallation()` | 删除本节点上的整个安装：注销登记的全部服务，删除安装目录（数据目录保留）。没有权限时返回 false（目录等用户执行 root 脚本后再删）。放在最后一个动作 |
| `onRollback(说明, Runnable)` | 登记一个自定义撤销操作（例如 exec 创建的东西） |
| `log` / `warn` | 写节点日志，同时显示在 Web 进度中 |
| `node()` / `installDir()` / `isWindows()` / `canElevate()` / `components()` / `isAborted()` | 运行信息（`isWindows()` 是当前节点的平台；混合平台的集群里各节点不同） |

其他要点：

- 服务的个数在安装时才知道（例如每个数据库实例一个服务）时，可以在 `execute` 里创建 `ServiceAction` 的子类实例并直接调用它的 `execute(ctx)`。
- 动作的 id 默认是类的简单名。可以用 `setId` 修改，测试里的 `runFailingAt(yaml, id)` 就用这个 id。
- 动作依赖其他节点上前面的动作时（例如集群服务要全部节点都启动后才可用），在 `init()` 里调用 `setWaitForAllNodes(true)`：全部节点都完成前面的动作后才开始；在此之前有节点失败时，其余节点也不再继续，并撤销各自本次的修改。
- 需要整体撤销逻辑时，重载 `rollback(ActionContext)`。
- **永远不要在动作里删除数据目录里的内容。** 框架不会替你删，也不要自己删。

---

## 7. 系统检查

```java
public class HelloCheckPage extends SystemCheckPage {
    @Override public void init() {
        addCheck(Checks.diskSpace("install.dir", "1GB"));        // 参数可以是变量 key，也可以是字面值
        addCheck(Checks.portFree("hello.port"));
        addCheck(Checks.memory("4GB"));                           // 内存默认是警告
        addCheck(Checks.commandExists("tar", "systemctl").warnOnly());
        addCheck(Checks.of("ntp", "时间同步", h ->
                h.exec("timedatectl", "show", "-p", "NTPSynchronized").stdout().contains("yes")
                        ? Result.ok() : Result.warn("时间未同步")));
        addCheck(MyCheck.class);                                  // 复杂的检查写成 SystemCheck 子类
    }
}
```

内置检查（`Checks`）：

- `diskSpace`、`memory`、`portFree`、`commandExists`、`glibc`、`ulimitNofile`、`selinux`、`writable`、`tcpReachable`。
- 自定义：`of(id, 说明, 函数)`，或继承 `SystemCheck` 并实现 `check(Host)`。
- 用 `.warnOnly()` 把检查降级为警告，用 `.describedAs(...)` 修改显示名。

框架**总会**额外执行以下检查：平台、权限、安装目录规则、数据目录可写；有服务要注册时，还检查目标平台有没有服务托管方式（systemd / WinSW）。

用户可以在响应文件中豁免**警告**：

```yaml
checks:
  override:
    mem.total: ignore
```

错误不能豁免。

---

## 8. 多个节点与集群安装

添加 `NodesPage` 就可以装到多个节点，再加上 `DeploymentModePage` 让用户选择单机或集群。两种方式的节点处理完全相同，
“集群”只是告诉产品要不要配置节点之间共享的东西（`isCluster()`）。产品代码通常不需要改。

**流程**：安装程序所在的机器（控制机）持有安装包；对每个节点并行地：SSH 登录 → 上传 payload（SFTP）→
校验 SHA-256 → 在节点上解压 → 在节点上逐个执行安装动作（服务注册等）。控制机统一显示进度、汇总结果，
某个节点失败只回滚该节点。控制机本身可以是 Linux 或 Windows，节点也可以是 Linux 或 Windows。

- **节点平台**：框架不限制。Linux，以及开启了 OpenSSH Server 的 **Windows 10 / Server 2016 及以上**都可以作为节点
  （Windows 节点还需要系统自带的 `tar.exe`，Windows 10 1803 起都有）。节点页会拒绝更老的 Windows。
  产品只支持某些平台时，在 `NodesPage.checkNode(Host)` 里拒绝其余的：

  ```java
  public class MyNodesPage extends NodesPage {
      @Override public Result checkNode(Host h) {
          return h.isLinux() ? Result.ok() : Result.error(h.name() + "：本产品的集群只支持 Linux");
      }
  }
  ```
- **节点设置**：节点逐个添加，每个节点有自己的操作系统、登录方式和程序目录。Web 上新添加的节点，除主机名外缺省与上一个节点相同。
  响应文件：

  ```yaml
  install:
    mode: standalone
    nodes:
      - local                       # 本机，不走 SSH
      - host: n1
        os: linux                   # linux | windows；填写后与连接后识别的结果核对
        port: 22
        user: slacker
        keyFile: ~/.ssh/id_ed25519  # 可以带 keyPassphrase
        dir: /opt/hello             # 不写时用 install.dir
      - host: w1
        os: windows
        user: Administrator
        password: ${env:W1_PW}
        dir: D:\hello
  ```

  页面里用 `getNodes()`（主机名）或 `getNodeList(NodesPage.NODES)`（带设置）；检查用 `host.installDir()`，动作用
  `ctx.installDir()`，`${install.dir}` 和 `${installDir}` 在动作里都是当前节点的目录；`isWindows(节点名)` 判断某个节点的系统。
- **认证**：用户在节点设置里填写用户名和密码，或私钥文件（可带口令），两者都填时先试密钥。密码和私钥口令是敏感值：
  不写进保存的响应文件，日志里打码；无人值守时写成 `${env:NAME}`。全部节点的登录和目录都相同时可以简写（节点自己写的项优先）：

  ```yaml
  install:
    mode: cluster
    nodes: [w1, w2]
    ssh: { user: Administrator, password: "${env:NODE_PW}" }   # 或 keyFile: ~/.ssh/id_ed25519, keyPassphrase
    dir: C:\hello
  ```

  不检查主机指纹，请在可信网络中使用。
- **验证**：节点页点“下一步”（终端模式下是同一步检查）时，框架逐个节点验证：能否登录、操作系统是否与设置一致、平台、Windows 版本与
  `tar.exe`、是否同平台（见下），并对不能提权（root / 免密 sudo / 管理员）的节点给出警告——这些节点上需要特权的操作会写入
  脚本，由用户在节点上手工执行。任何一项失败都按节点列出原因，不会开始安装。
- **Windows 节点的准备**（每个节点执行一次，管理员 PowerShell）：

  ```powershell
  Add-WindowsCapability -Online -Name OpenSSH.Server~~~~0.0.1.0
  Start-Service sshd; Set-Service sshd -StartupType Automatic
  ```

  请用管理员账户登录（注册 Windows 服务需要）。用密钥登录管理员账户时，公钥放在
  `C:\ProgramData\ssh\administrators_authorized_keys`。为什么用 SSH 而不是 WinRM：安装包要分发几百 MB
  （JDK、WinSW），WinRM 只能通过 PowerShell 分块 base64 传文件，太慢；SSH 的 SFTP 快，且 Linux 与 Windows 共用一条通道。
- 节点平台是否必须一致由产品决定。缺省要求一致；允许混合平台（例如同时有 `linux-x64` 和 `linux-aarch64`，或 Linux 与 Windows 混合）时，
  在节点页的 `init()` 里调用 `setRequireSamePlatform(false)`：

  ```java
  public class MyNodesPage extends NodesPage {
      @Override public void init() { setRequireSamePlatform(false); }
  }
  ```

  混合平台时每个节点按自己的平台做检查、取平台 payload、过滤只适用于某些平台的组件；安装包里要有所有节点平台的
  payload（`pack.sh --targets linux-x64,linux-aarch64`）。摘要页的安装大小此时不显示（没有统一的平台）。
- **分发其他文件**：payload 之外的文件或目录用 `ActionContext.distribute(源, 目标)` 分发到每个节点（见 6.2）。
- 动作在每个节点上执行。某个节点失败时，只回滚该节点，退出码为 3。
- 想在不同节点上做不同的事：在 `onEnter` / `validate` 里读 `install.nodes`，或在动作里用 `ctx.node()`、`ctx.roles()`。
  - 角色写在响应文件的 `install.roles.<节点>: [角色...]` 下。

### 8.1 安装之后的管理操作

同一个安装程序也可以做安装之后的事（加库、增删节点……），例如 dbInstall 用响应文件里的 `operation` 区分。框架提供：

| 钩子 | 作用 |
|---|---|
| `InstallPage.getTargetNodes()` | 本次只在这些节点上执行（必须都在 `install.nodes` 中）；返回 null 表示全部 |
| `InstallPage.isProgramInstall()` | 返回 false：不新建安装目录、不写安装标记，安装前检查 `dir.installed` 要求目录里已有本产品同平台的安装 |
| `FinishPage.setResponseFileChanged()` | 本次执行改变了部署（如增删节点）：先在完成页 `onEnter` 里用 `set` 更新变量，再调用它。终端模式在原响应文件旁写出 `<原名>.new.yaml`；Web 完成页提示下载更新后的响应文件。敏感值同样不写明文 |
| 未声明的变量 | 页面可以 `set` 任意没有声明为字段的 key（例如 `_internal.xxx`）在页面和动作之间传递数据；它们不写入响应文件和样例 |

所有页面和动作都会在每次运行时执行（终端模式也一样），按 `operation` 决定 `isVisible` / `isEnabled` 即可。

---

## 9. 测试

用 `org.slackerdb.installer.testing.InstallerTester` 在临时目录里**真实执行**安装。它不需要 root、虚拟机或浏览器。目标机是 `TempDirTarget`（本机临时目录），平台和 root 状态都可以模拟。

```java
@TempDir Path tmp;

@Test void installs() throws Exception {
    Path pkg = TestPayloads.builder(tmp.resolve("pkg"))           // 生成一个最小安装包
            .common("bin/hello-server", "#!/bin/sh\n").platform("linux-x64").build();
    InstallerTester t = InstallerTester.of(HelloInstaller.class, tmp.resolve("root")).packageHome(pkg);

    TestRun run = t.run("""
            license: { accepted: true }
            install: { dir: ${root}/hello }
            hello:   { dataDir: ${root}/data }
            """);                                                  // ${root} 替换为临时目录
    assertEquals(0, run.exitCode(), run.output());
    assertTrue(run.read("hello/conf/hello.conf").contains("greeting=Hello, world"));
}
```

| 方法 | 用途 |
|---|---|
| `run(yaml)` / `dryRun(yaml)` | 执行或预演 |
| `runFailingAt(yaml, 动作id)` | 让某个动作失败，用来验证回滚 |
| `validate(yaml)` | 只做页面校验，返回问题列表 |
| `page(页面类, yaml)` | 取得已经填好值的页面实例，单独测试钩子方法 |
| `saved(yaml)` / `sample()` | 保存出的响应文件，以及 `--print-sample` 的输出 |
| `root(false)` / `platform("windows-x64")` / `env(k, v)` / `answerYes(false)` / `unreachable("n2")` | 模拟环境 |
| `language(Language.EN)` | 之后的运行都使用英文界面（缺省中文） |
| `missingMessages()` | 中英文消息文件的 key 是否一致，跑过的场景里有没有未定义的 key；建议每个产品都有一个测试 `assertEquals(List.of(), t.missingMessages())` |
| `target(node).fakeProbe()` | 模拟内存、端口占用等系统信息 |

`TestRun` 提供：`exitCode`、`output`、`exists`、`read`、`checkFailed(id)`、`nodeSucceeded`、`privilegedCommands(node)`、`rootScript(node)`。

完整的例子：

- `example/src/test/.../HelloInstallerTest.java`
- 框架测试中的 `fulldemo/FullDemoTest.java`：用到全部 16 个页面，有 37 个场景。
- `windows/WindowsLocalInstallTest.java`：只在 Windows 上执行，用真实本机目标机验证盘符/中文路径和回滚。

---

## 10. 打包与发布

安装包是一个自包含的离线目录（tar.gz 或 zip）：

```
hello-installer-1.0.0-linux-x64/
├── install.sh / install.bat         启动脚本：用包内的 JDK 运行安装程序
├── installer.jar                    你的安装程序（Spring Boot 可执行 jar）
├── payload/common.tar.gz            与平台无关的程序文件
├── payload/linux-x64.tar.gz         平台相关文件：WinSW 等，由发布者准备（缺省不含 JDK）
├── payload/runtime-linux-x64.tar.gz 安装器自己用的 JDK：只给 install.sh/bat 解压，不会装进产品目录
├── samples/                         响应文件示例
└── SHA256SUMS
```

打包步骤：

1. 在产品模块的 `pom.xml` 中配置 `vaadin-maven-plugin`（`forceProductionBuild`）和 `spring-boot-maven-plugin`（`mainClass`、`repackage`）。照抄 `example/pom.xml` 即可。
2. 准备 `RESOURCE_DIR` 下的平台文件，先按平台、再按种类分目录：

   ```
   resource/
   └── <linux_amd64|linux_arm64|windows_amd64>/
       ├── jdk/                                       JDK 的内容，bin/java（bin/java.exe）必须存在
       ├── winsw/WinSW-x64.exe                        只有 windows_amd64 需要
       └── <PLATFORM_DIRS 或 OPTIONAL_DIRS 里的目录>/   产品附加的文件
   ```

   目录里的 `*.placeholder` 不会打进安装包，可以用来说明要放什么。`pack-hook.sh` 可以检查和调整即将打包的副本
   （环境变量 `PAYLOAD_DIR`，其下每个平台一个目录）。
3. 写 `pack.conf`，参照 `example/pack/pack.conf`，各项含义见 `pack/pack.sh` 文件头。
   **标配不用配置**：每个平台 payload 都带 `jdk/`（既运行安装程序，也安装到 `<安装目录>/jdk` 供产品使用），
   Windows payload 还带 `winsw/`；打包时检查 `jdk/bin/java`（Windows 为 `jdk/bin/java.exe`、`winsw/WinSW-x64.exe`）必须存在。
   `PLATFORM_DIRS` 只写产品附加的目录（如 `extensions`），缺少时不能打包；`OPTIONAL_DIRS` 写可有可无的目录，有实际文件才打进包里。`pack.conf` 旁边的 `README.txt`、`pack-hook.sh` 会被自动使用。
   安装包固定输出到仓库根目录的 `dist/`（需要别处时用 `--out`）。
   旧的 `PRODUCT_JDK`、`REQUIRED_POSIX`、`REQUIRED_WINDOWS`、`OUTPUT_DIR` 写了也会被忽略（打包时提示）。
4. 执行 `mvn package`，然后执行 `pack/pack.sh --conf pack.conf --host linux-x64 [--targets ...]`。

Windows 包：

```bash
# 需要 bash（Linux / macOS / Windows 的 Git Bash 或 WSL）
pack/pack.sh --conf pack.conf --host windows-x64
# 产物：hello-installer-1.0.0-windows-x64.zip
```

平台可以任意组合：`--host` 是运行安装程序的平台，`--targets` 是要安装到的节点平台（host 总会加入）。例如
Linux 控制机安装 Windows 集群：`pack.sh --conf pack.conf --host linux-x64 --targets windows-x64`；
Windows 控制机安装 Linux 集群：`pack.sh --conf pack.conf --host windows-x64 --targets linux-x64`
（要在 Linux / macOS / WSL 上打：Linux JDK 的可执行位在 NTFS 上会丢失）。

- 打 Windows 包不需要额外安装 `zip`：没有 `zip` 时脚本用 Windows 10 / Server 2019+ 自带的 `tar.exe -a` 生成 zip。
- `install.bat` 只需要包内的 JDK；包目录只读（CD、Program Files、只读共享）时，运行时会解压到
  `%LOCALAPPDATA%\<productId>-installer-<version>\windows-x64`。

**Windows 原生打包（不需要 Git Bash / WSL）**：

```powershell
pack\pack.ps1 -Conf pack.conf          # 产物：hello-installer-1.0.0-windows-x64.zip
```

平台可以任意组合：`--host` 是运行安装程序的平台，`--targets` 是要安装到的节点平台（host 总会加入）。例如
Linux 控制机安装 Windows 集群：`pack.sh --conf pack.conf --host linux-x64 --targets windows-x64`；
Windows 控制机安装 Linux 集群：`pack.sh --conf pack.conf --host windows-x64 --targets linux-x64`
（要在 Linux / macOS / WSL 上打：Linux JDK 的可执行位在 NTFS 上会丢失）。

- `pack.ps1` 读同一份 `pack.conf`，但只解析单行的 `KEY=value` / `KEY="value"`（可引用前面的 `$VAR`），
  不支持命令替换：`VERSION` 要写字面值或用 `-Version` 传入。只能打只含 `windows-x64` 的包（含 Linux 平台的包用 `pack.sh`）。
- `HOOK` 是 bash 脚本：机器上没有 `bash` 时 `pack.ps1` 直接报错，不会跳过校验。
- 依赖 Windows 10 / Server 2019+ 自带的 `tar.exe`；zip 也由它生成（`Compress-Archive` 在 PowerShell 5.1 下会写出反斜杠路径）。

**`pack.conf` 的路径**：相对路径相对于 `pack.conf` 所在目录；绝对路径可以写 `/x/y`，也可以写 `C:/x/y` 或 `C:\x\y`。
`COMMON_DIST` 等路径含空格也可以（`pack.sh` 用 `compgen -G` 展开 glob）。

**JDK**：平台 payload 里的 `jdk/` 既供 `install.sh/bat` 运行安装程序，也会装进产品目录。
旧安装包里单独的 `payload/runtime-<host>.tar.gz` 不再生成。

### Windows 注意事项

- **路径限制**：安装前检查 `dir.install` 会拒绝：路径段是保留设备名（`CON`、`NUL`、`COM1`…，含带扩展名的 `nul.txt`）、含 `< > : " | ? *`、
  以点或空格结尾；安装后最长的文件路径超过 259 个字符（MAX_PATH；`tar.exe`、WinSW 等外部程序不支持长路径）；
  安装包里的文件名在 Windows 上不可用；安装目录本身是符号链接 / 联接点。
- **编码**：命令输出先按严格 UTF-8 解码，不是合法 UTF-8 时按系统本地编码（中文 Windows 为 GBK）解码。
  修改**已有**文件（`EditConfigAction`、模板覆盖）时沿用文件原来的编码（GBK、带 BOM 的 UTF-8 都会保留）；
  新文件一律是无 BOM 的 UTF-8。新内容在原编码里无法表示时（例如往 GBK 文件里写 emoji）改用 UTF-8，不会丢字符。
  本机目标和远程 Windows 节点都做这类转换；远程 Linux 节点一律 UTF-8。
- **超时**：命令超时会结束整个进程树（`cmd /c` 启动的孙进程也会被终止），而不只是直接子进程。
- **链接与联接点**：递归删除遇到符号链接 / 联接点只删除链接本身，不进入、不删除目标内容；只读文件会先去掉只读属性再删。

---

## 11. 常见问题

**页面里的值在 `init()` 里读不到？**

`init()` 只执行一次，执行时用户还没有填写任何值。依赖用户输入的逻辑要放在 `onEnter` / `validate` / `onNext` 中。

**完成页的消息要显示用户填的端口？**

用 `setSuccessMessage("服务端口 ${hello.port}")`，框架在进入完成页时替换变量。

**终端模式下 `confirm()` 卡住？**

不会卡住。终端模式从不等待输入：不加 `--yes` 时回答"否"，加了时回答"是"。

**切换语言后，我在页面对象字段里保存的东西丢了？**

切换语言时页面会重新创建。用户数据要用 `set(key, value)` 存进变量表，变量表会保留。

**能不能直接用 Vaadin 组件画自己的界面？**

v1 不能。界面由字段声明生成，所以同一个页面才能同时支撑终端模式。需要新的控件时，请让框架维护者增加字段类型。

**响应文件里多写了一个 key？**

会报"未知配置项"。这是为了防止拼写错误被静默忽略。
