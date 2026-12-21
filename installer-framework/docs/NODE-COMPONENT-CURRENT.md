# 节点与组件：现状（2026-12-20）

本文记录 installer-framework 中“节点”和“组件”目前是怎么表达的，作为讨论新的 Node / Component 抽象的起点。
只描述现状，不包含设计决定。新设计的诉求（原话）：

> node（安装部署节点）需要抽象成一个类，可以重载，便于调用；方法包括 check、prepare、upload、download、execute、ping 等。
> component（安装组件）需要抽象成一个类，可以重载，便于调用；按照 precheck、setup、start、stop 等。
> 即上层应用能够通过这种方法来定义安装过程，安装的内容。

已确定的一点：每个产品一个 Node 类（`InstallerApp.setNodeClass(MyNode.class)`），按角色的差异在类内部用
`node.roles()` 区分。其余（与现有 API 的关系、start/stop 的范围、Component 还要哪些方法）待讨论。

## 1. 总体结构

```
InstallerApp（产品入口：产品 id、页面顺序、components.yaml 位置）
 └─ 页面（InstallerPage 子类，按顺序；Web 向导和终端用同一套）
     ├─ 采集输入的页面：部署方式、节点、目录、组件、产品自己的配置……
     │    每个值是一个变量（如 install.dir），可以保存/加载为响应文件
     ├─ SystemCheckPage：登记 SystemCheck（只读，每个节点各执行一次）
     └─ InstallPage：按顺序登记 InstallAction（修改目标机，每个节点各执行一次）
          ↓ PagesAction 把页面换算成引擎的计划
引擎 Engine（internal，产品代码不接触）
  校验 → 计划 → 连接全部节点 → 安装前检查 → 各节点并行执行步骤
  每个节点的步骤：准备安装目录 → 创建数据目录 → [产品的动作] → 写安装标记
  所有新建内容记入 journal，失败时撤销本节点本次新建的内容（数据目录永不删除）
Target（internal）：LocalTarget / SshTarget（Linux，或 Windows 经 PowerShell）
```

代码位置：页面与动作 API 在 `org.slackerdb.installer`；换算在 `internal/flow/PagesAction.java`；
引擎在 `internal/engine/Engine.java`；目标机在 `internal/target/`。

## 2. 节点在产品代码里的样子

产品代码看不到 Target，只能看到框架创建的两个对象：

| 对象 | 在哪里出现 | 能做什么 |
|---|---|---|
| `Host`（接口） | 检查回调：`SystemCheck.check(Host)`、`NodesPage.checkNode(Host)`、页面的 `checkXxx(Host, …)` | **只读**：name、platform、osVersion、isRoot/canElevate、user、exists/isDirectory/readText/list、freeSpace、totalMemory、isPortInUse、commandExists、`exec`（约定只执行只读命令） |
| `ActionContext` | `InstallAction.execute(ctx)` | **修改**：mkdirs/createDataDirectory/writeText/copy/move/delete、`distribute`（把文件或目录发送到节点）、`exec`/`tryExec`/`execPrivileged`、startService/stopService/unregisterService、`onRollback`、log/warn；读变量、`${…}` 展开 |

与诉求对照：

| 诉求中的节点方法 | 现状 |
|---|---|
| check | `Host` 上的只读查询 + `SystemCheck`；`NodesPage.checkNode(Host)` 可以加产品自己的节点检查 |
| prepare | 框架固定的步骤（准备安装目录、创建数据目录），产品不能扩展；产品要做的准备只能写成一个 InstallAction |
| upload | `ActionContext.distribute(source, dest)`：文件直接上传；目录打成 tar.gz 上传、校验 sha256、在节点上解开；记入 journal，失败时撤销 |
| download | 没有 |
| execute | `ActionContext.exec / tryExec / execPrivileged`；`Host.exec` 只用于只读命令 |
| ping | 没有单独的方法；连接节点时（节点页“下一步”、引擎连接阶段）验证登录、平台、权限 |

两个对象都由框架创建，**不能继承或替换**：产品无法按自己的需要扩展节点行为（例如安装前先装依赖、改变连接检查）。

## 3. 组件在产品代码里的样子

组件目前**不是一个类**，一个组件的定义分散在四五处。

### 3.1 components.yaml：是什么、包含哪些文件

```yaml
components:
  - id: agent
    name: 监控代理               # 显示名；也可以写在消息文件 component.agent.name
    dependsOn: [server]          # 依赖
    required: false
    platforms: [linux-x64]       # 只在这些平台（可选）
    roles: [monitor]             # 只装到带这个角色的节点（可选）
    payload: ["bin/agent*", "lib/agent-*.jar", "conf/agent.conf"]   # 安装包中属于它的文件
```

`InstallerApp.setComponentsResource(...)` 指定位置。`ComponentsPage` 据此显示勾选框、处理依赖和必选；
`InstallFilesAction` 复制 payload 后删掉未选组件的文件。yaml 只描述“文件归属”，没有行为。

### 3.2 安装前检查：SystemCheck

```java
public class AgentPortCheck extends SystemCheck {
    public void init() { setDescription("监控代理端口空闲"); }
    public Result check(Host host) {
        return host.isPortInUse(9100) ? Result.error("9100 已被占用") : Result.ok();
    }
}
// MySystemCheckPage.init() 里：addCheck(AgentPortCheck.class);
```

常用检查在 `Checks` 中：diskSpace、memory、portFree、commandExists、glibc、ulimitNofile、selinux、writable、
tcpReachable。检查和组件没有关联：没选这个组件时检查照样执行，除非自己判断。

### 3.3 安装步骤：InstallAction

```java
public class AgentConfigAction extends InstallAction {
    public boolean isEnabled() { return isComponentSelected("agent"); }   // 自己判断是否选中
    public void execute(ActionContext ctx) {
        ctx.writeText("${installDir}/conf/agent.conf", "port=9100\n");
        ctx.exec("${installDir}/bin/agent", "--init");
    }
}
```

框架提供的动作：`InstallFilesAction`（复制程序文件）、`RenderTemplateAction`、`EditConfigAction`、`ExecAction`、
`ServiceAction`。需要框架不知道的撤销逻辑时，重载 `rollback(ctx)` 或调用 `ctx.onRollback(...)`。

### 3.4 服务注册与启动：ServiceAction

```java
public class AgentService extends ServiceAction {
    public boolean isEnabled() { return isComponentSelected("agent"); }
    public void init() {
        setServiceName("hello-agent");
        setCommand("${installDir}/jdk/bin/java", "-jar", "${installDir}/lib/agent.jar");
        setStartAfterInstall(true);
        setWaitForPort(9100, Duration.ofSeconds(60));   // 注册 → 启动 → 等端口
    }
}
// MyInstallPage.init() 里按顺序：
//   addAction(InstallFilesAction.class); addAction(AgentConfigAction.class); addAction(AgentService.class);
```

Linux 用 systemd，Windows 用 WinSW；没有 root/管理员时命令写入 root 脚本。

### 3.5 需要时：组件自己的配置页（FormPage），以及消息文件里的显示名

### 3.6 这种方式的问题

- 一个组件的定义分散在 yaml、检查页、安装页（可能还有配置页）；
- 每个检查、动作都要自己写 `isComponentSelected`；
- 执行顺序由安装页的登记顺序决定，不按组件依赖推导；
- 实例：dbInstall 在安装页登记了 9 个动作（ProgramFiles、PrepareNode、SharedProbe、Console、ReplicateDatabases、
  CreateDatabase、DropDatabase、AlterDatabase、RemoveNode），彼此通过 `isEnabled()` 里的条件衔接；
  每个数据库的两个服务是执行时动态创建的 ServiceAction。

## 4. 启动与停止（start / stop）的现状

| 时机 | 现状 |
|---|---|
| 安装时 | `ServiceAction` 注册服务；`setStartAfterInstall(true)` 时启动，并可等待端口 |
| 动作里 | `ctx.startService` / `stopService` / `unregisterService`。dbInstall 用它们：建库时注册并启动、删库时注销、改库时重新注册但不重启（完成页给出重启命令） |
| 卸载时 | 停止并注销安装目录 `.install/services` 里登记的全部服务（Windows 另外扫描 `service/*.exe`） |
| 单独的启动/停止/状态 | **没有**：没有命令行参数、没有 Web 按钮 |
| 按组件 | **没有**：start/stop 针对服务名，不针对组件；没有组件级的状态 |
| 启动后的验证 | 只有“等端口”，没有其他健康检查 |

内部的 `ServiceManager`（`internal/service/`）已有 install / uninstall / start / stop / status，
只是没有暴露成产品或用户可以单独调用的操作。

## 5. 现有的卸载

- 命令行：`--uninstall --install-dir <目录>`（本机）或 `--uninstall -f <安装用的响应文件>`（本机或集群）；
- Web 向导：欢迎页的“卸载…”；
- 步骤固定：停止并注销服务 → 处理数据目录（默认保留）→ 删除程序目录；产品不能按组件扩展卸载过程。

## 6. 诉求与现状对照（汇总）

| 诉求 | 现状 |
|---|---|
| **Node**：可继承的类，check / prepare / upload / download / execute / ping | `Host`（只读）+ `ActionContext`（修改），不可继承；upload ≈ `distribute`；没有 download、ping；prepare 是框架固定步骤 |
| **Component**：类，precheck / setup / start / stop | yaml 条目 + `SystemCheck` + `InstallAction` + `ServiceAction`；start/stop 只在安装和卸载过程里发生 |
| 上层应用用这两个类定义安装过程和内容 | 上层应用通过页面登记检查和动作来定义；顺序和组件归属靠登记顺序和 `isEnabled()` |
