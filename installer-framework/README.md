# installer-framework

一个简化版的 install4j 式安装程序框架。产品开发者只写业务逻辑：列出页面、声明字段、列出安装动作和检查。框架负责其余全部工作：

- **两种运行方式，一套页面**：
  - Web 向导（Vaadin，浏览器访问，适合没有图形界面的服务器）；
  - 终端安装（`install.sh -f 响应文件`，用于批量和自动化）。
  - 页面回调在两种方式下都会执行。
- **响应文件**：向导里填写的值可以保存成 YAML，之后重放；`--print-sample` 输出带注释的样例；敏感值支持 `${env:NAME}`。
- **16 个默认页面**：
  - 欢迎、许可、说明；
  - 部署方式、集群节点；
  - 程序目录、安装类型、组件选择、数据目录、管理员账号、服务选项；
  - 自定义表单、系统检查、摘要、安装进度、完成。
- **安装动作**：复制程序文件（按组件）、模板生成配置、修改配置、执行命令、注册 systemd / WinSW 服务。自定义动作的文件操作会自动登记，失败时自动回滚。
- **安全**：
  - 修改目标机之前，先完成全部检查；
  - 失败时只撤销本次新建的内容（覆盖已有文件不会恢复旧内容），**永远不删除数据目录**；
  - 不要求 root：需要 root 的命令写进 root 脚本；
  - 敏感值不落盘。
- **集群**：通过 SSH（密码或密钥）在多台 Linux / Windows 10+ 节点上并行安装：分发安装包、校验、在各节点上执行安装；单个节点失败只回滚该节点。
- **中文 / 英文**：Web 向导每页右上角可以切换语言，终端安装用 `--lang`。框架的全部文字都来自消息资源；产品用同样的方式（`msg(key)`、`i18n/messages*.properties`）提供自己的文字，也可以覆盖框架的文字。
- **测试工具**：`InstallerTester` 在临时目录里真实执行安装，不需要 root、虚拟机或浏览器；Windows 上另外用 `WindowsLocalInstallTest` 走真实的 `LocalTarget` / `WindowsProbe`。
- **打包**：`pack/pack.sh` + `pack.conf` 打出自带 JDK 的离线安装包；打 Windows 包时如果没有 `zip`，用 Windows 自带的 `tar.exe` 生成 zip。

## 文档

| 文档 | 读者 |
|---|---|
| [example/README.md](example/README.md) | 第一次使用：最简单的完整安装程序，复制即可开始 |
| [docs/USER-GUIDE.md](docs/USER-GUIDE.md) | 使用手册：用框架做安装程序的人（页面、字段、动作、检查、测试、打包） |
| [docs/DEV-GUIDE.md](docs/DEV-GUIDE.md) | 维护手册：继续完善框架的人（架构、数据流、扩展方法、约束、待办） |
| [docs/NODE-COMPONENT-CURRENT.md](docs/NODE-COMPONENT-CURRENT.md) | 节点与组件的现状：讨论 Node / Component 抽象的起点 |
| [docs/WINDOWS-REVIEW.md](docs/WINDOWS-REVIEW.md) | Windows 实测记录、已修问题与改进建议 |
| [docs/LINUX-REVIEW.md](docs/LINUX-REVIEW.md) | Linux（Rocky 9 / aarch64）实测记录与打包问题修复 |

## 最小示例

```java
public class HelloInstaller extends InstallerApp {
    public static void main(String[] args) { launch(HelloInstaller.class, args); }

    @Override public void configure() {
        setProductId("hello");
        setProductName("Hello Server");
        setVersion("1.0.0");
        addWelcomePage(WelcomePage.class);
        addSelectSoftwareTargetPage(HelloTargetPage.class);
        addSummaryPage(SummaryPage.class);
        addInstallPage(HelloInstallPage.class);
        addFinishPage(FinishPage.class);
    }
}

public class HelloTargetPage extends SelectSoftwareTargetPage {
    @Override public void init() { setDefaultTargetDirectory("/opt/hello"); }
}

public class HelloInstallPage extends InstallPage {
    @Override public void init() { addAction(InstallFilesAction.class); }
}
```

## 构建与测试

```bash
# 仓库根目录
mvn -o test -pl installer-framework,installer-framework/example -Dvaadin.skip=true
```
