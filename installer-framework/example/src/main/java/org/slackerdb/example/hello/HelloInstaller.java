package org.slackerdb.example.hello;

import org.slackerdb.installer.DeploymentModePage;
import org.slackerdb.installer.FinishPage;
import org.slackerdb.installer.InstallerApp;
import org.slackerdb.installer.LicensePage;
import org.slackerdb.installer.NodesPage;
import org.slackerdb.installer.SummaryPage;

/**
 * 最简单的安装程序：安装一个虚构的 “Hello Server”。
 *
 * <p>这个类只做两件事：声明产品信息，按顺序列出页面。每个页面要么直接用框架的默认类，
 * 要么继承默认类、只重载需要改的地方。</p>
 *
 * <pre>
 * 欢迎 → 许可协议 → 程序目录 → Hello 设置 → 系统检查 → 摘要 → 安装 → 完成
 * </pre>
 */
public class HelloInstaller extends InstallerApp {

    public static void main(String[] args) {
        launch(HelloInstaller.class, args);
    }

    @Override
    public void configure() {
        setProductId("hello");
        setProductName("Hello Server");      // 消息文件里的 product.name 优先
        setVersion("1.0.0");
        // 界面文字都在 src/main/resources/i18n/messages.properties（中文）和 messages_en.properties（英文）。
        // 这是缺省位置，不用调用 setMessageBundle。用户可以在 Web 向导右上角切换语言，终端用 --lang en。

        addWelcomePage(HelloWelcomePage.class);                  // 继承 WelcomePage：改欢迎语
        addLicensePage(HelloLicensePage.class);                  // 继承 LicensePage：指定协议文件
        addDeploymentModePage(DeploymentModePage.class);         // 本机或集群（节点可以是 Linux / Windows 10+）
        addNodesPage(NodesPage.class);                           // 集群模式才显示：节点与登录凭据
        addSelectSoftwareTargetPage(HelloTargetPage.class);      // 继承 SelectSoftwareTargetPage：默认目录与检查
        addPage(HelloSettingsPage.class);                        // 自定义页：继承 FormPage
        addSystemCheckPage(HelloCheckPage.class);                // 继承 SystemCheckPage：要检查什么
        addSummaryPage(SummaryPage.class);                       // 不需要改：直接用默认类
        addInstallPage(HelloInstallPage.class);                  // 继承 InstallPage：要做哪些安装动作
        addFinishPage(FinishPage.class);                         // 不需要改：直接用默认类
    }

    /** 许可页只需要告诉框架协议文件在哪里（classpath 资源；英文界面自动使用 LICENSE_en.txt）。 */
    public static class HelloLicensePage extends LicensePage {
        @Override
        public void init() {
            setLicenseResource("LICENSE.txt");
        }
    }
}
