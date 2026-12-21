# installer-framework 示例：Hello Server 安装程序

这是基于 `installer-framework` 能写出的最简单、但完整的安装程序。要做自己的安装程序时，**复制这个目录**，改包名、产品信息和页面即可。

被安装的 "Hello Server" 是个虚构的小程序（`dist/common/bin/hello-server`）：按配置的间隔把一句问候语写进数据目录。

## 1. 目录结构

```
example/
├── pom.xml                         只依赖 installer-framework；打包插件照抄即可
├── src/main/java/org/slackerdb/example/hello/
│   ├── HelloInstaller.java         入口：产品信息 + 页面顺序（约 40 行）
│   ├── HelloWelcomePage.java       继承 WelcomePage：改欢迎语
│   ├── HelloTargetPage.java        继承 SelectSoftwareTargetPage：默认目录、checkUid、checkAccess、onNext
│   ├── HelloSettingsPage.java      继承 FormPage：自定义字段和业务校验
│   ├── HelloCheckPage.java         继承 SystemCheckPage：磁盘空间检查
│   ├── HelloInstallPage.java       继承 InstallPage：列出安装动作
│   ├── HelloConfigAction.java      继承 RenderTemplateAction：用模板生成配置文件
│   └── HelloService.java           继承 ServiceAction：注册 systemd / WinSW 服务
├── src/main/resources/
│   ├── i18n/messages.properties    界面文字（中文）
│   ├── i18n/messages_en.properties 界面文字（英文）
│   ├── LICENSE.txt / LICENSE_en.txt 许可页显示的协议（英文界面自动用 _en）
│   └── templates/hello.conf.tmpl   配置文件模板
├── src/test/java/.../HelloInstallerTest.java   测试：在临时目录里真实执行安装
├── dist/common/                    被安装的程序文件（打包时成为 payload/common.tar.gz）
├── samples/hello.yaml              响应文件示例（打包时复制到安装包的 samples/）
├── samples/hello-windows-cluster.yaml  集群安装到 Windows 节点的示例
└── pack/pack.conf                  打包配置
```

## 2. 向导流程

```
欢迎 → 许可协议 → 部署方式 →（集群：节点）→ 程序目录 → Hello 设置 → 系统检查 → 摘要 → 安装 → 完成
```

部署方式页和节点页直接用框架的默认类：选“集群”后，安装程序通过 SSH（密码或密钥）把安装包分发到每个节点并在节点上安装，
节点可以是 Linux 或 Windows 10+。`samples/hello-windows-cluster.yaml` 是装到 Windows 节点的响应文件示例，
实机验证步骤见 `../docs/WINDOWS-CLUSTER-TEST.md`。

`HelloInstaller.configure()` 中 `addXxxPage(...)` 的调用顺序就是页面顺序。摘要页和完成页直接用框架的默认类；其他页面继承默认类，只重载要改的方法。

同一套页面同时支撑两种安装方式，开发者不需要写两遍：

| 方式 | 命令 | 页面回调 |
|---|---|---|
| Web 向导 | `./install.sh` | 用户逐页点击时执行 |
| 终端安装 | `./install.sh -f samples/hello.yaml` | 按页面顺序自动执行；`confirm()` 问题需要 `--yes` 才回答"是" |

### 界面文字与多语言

代码里不写界面文字，只写 key，例如 `msg("hello.settings.title")`、`addTextField("hello.greeting")`。文字放在 `src/main/resources/i18n/` 下的两个消息文件里。

- 用户可以在 Web 向导右上角切换"中文 | English"；
- 终端安装用 `--lang en`。

## 3. 运行测试

```bash
# 在仓库根目录
mvn -o test -pl installer-framework,installer-framework/example -Dvaadin.skip=true
```

`HelloInstallerTest` 用 `InstallerTester` 在临时目录里跑真实的安装引擎，不需要 root、虚拟机或浏览器。它验证了：

- 安装成功：文件、配置和服务命令都正确；
- 失败回滚：本次新建的程序目录被删除，已有的数据保留；
- 许可协议必须接受；
- 页面钩子（`checkAccess`、`checkUid`）可以单独测试；
- 响应文件样例完整；
- 英文界面正常，中英文消息文件的 key 一致（`missingMessages()`）。

## 4. 在开发机上试 Web 向导

先在 IDE 里运行 `HelloInstaller.main`，参数为 `--package-home <安装包目录> --port 18088`，然后打开 http://127.0.0.1:18088/。

安装包目录可以用 `pack.sh` 打出来（见第 5 节），也可以用测试工具 `TestPayloads` 生成一个最小包。

> 在 macOS 上可以走完全部页面，但系统检查会报"没有可用的服务托管方式"：注册服务只支持 Linux（systemd）和 Windows（WinSW）。

## 5. 打安装包

```bash
# 1. 构建可执行 jar（含 Vaadin 生产模式前端），在仓库根目录执行
mvn -pl installer-framework,installer-framework/example package -DskipTests

# 2. 准备 JDK（发布者自备）：example/resource/linux-x64/jdk/bin/java

# 3. 打包
cd installer-framework/example/pack
../../pack/pack.sh --conf pack.conf --host linux-x64
# 产物：example/target/dist/hello-installer-1.0.0-linux-x64.tar.gz
```

## 6. 下一步

- 想加页面（安装类型、组件选择、数据目录、管理员账号、集群节点……）：看 [使用手册](../docs/USER-GUIDE.md) 第 4 节，框架提供 16 个默认页面。
- 想看用到全部页面的安装程序：`src/test/java/org/slackerdb/installer/fulldemo/FullDemoInstaller.java`。
