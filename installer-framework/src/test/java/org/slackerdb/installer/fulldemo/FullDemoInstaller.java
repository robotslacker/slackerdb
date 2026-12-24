package org.slackerdb.installer.fulldemo;

import org.slackerdb.installer.ActionContext;
import org.slackerdb.installer.AdminAccountPage;
import org.slackerdb.installer.Checks;
import org.slackerdb.installer.ComponentsPage;
import org.slackerdb.installer.DataDirectoryPage;
import org.slackerdb.installer.DeploymentModePage;
import org.slackerdb.installer.FinishPage;
import org.slackerdb.installer.FormPage;
import org.slackerdb.installer.Host;
import org.slackerdb.installer.InstallAction;
import org.slackerdb.installer.InstallFilesAction;
import org.slackerdb.installer.InstallPage;
import org.slackerdb.installer.InstallTypePage;
import org.slackerdb.installer.InstallerApp;
import org.slackerdb.installer.LicensePage;
import org.slackerdb.installer.NodesPage;
import org.slackerdb.installer.ReadmePage;
import org.slackerdb.installer.RenderTemplateAction;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.SelectSoftwareTargetPage;
import org.slackerdb.installer.ServiceAction;
import org.slackerdb.installer.ServiceOptionsPage;
import org.slackerdb.installer.SummaryPage;
import org.slackerdb.installer.SystemCheckPage;
import org.slackerdb.installer.WelcomePage;

import java.time.Duration;

/** 用到全部 16 个默认页面的测试安装程序。 */
public class FullDemoInstaller extends InstallerApp {

    public static void main(String[] args) {
        launch(FullDemoInstaller.class, args);
    }

    @Override
    public void configure() {
        setProductId("demo");
        setProductName("Demo Server");
        setVersion("1.0.0");
        addWelcomePage(DemoWelcomePage.class);
        addLicensePage(DemoLicensePage.class);
        addReadmePage(DemoReadmePage.class);
        addDeploymentModePage(DeploymentModePage.class);
        addNodesPage(nodesPage());
        addSelectSoftwareTargetPage(DemoTargetPage.class);
        addInstallTypePage(DemoTypePage.class);
        addComponentsPage(ComponentsPage.class);
        addDataDirectoryPage(DataDirectoryPage.class);
        addAdminAccountPage(AdminAccountPage.class);
        addPage(settingsPage());
        addServiceOptionsPage(ServiceOptionsPage.class);
        addSystemCheckPage(DemoCheckPage.class);
        addSummaryPage(SummaryPage.class);
        addInstallPage(installPage());
        addFinishPage(DemoFinishPage.class);
    }

    /** 安装页的类；{@link DistributeDemoInstaller} 换成多一个分发动作的版本。 */
    protected Class<? extends InstallPage> installPage() {
        return DemoInstallPage.class;
    }

    /** 设置页的类；{@link NodeDirsDemoInstaller} 换成多几个字段的版本。 */
    protected Class<? extends FormPage> settingsPage() {
        return DemoSettingsPage.class;
    }

    /** 节点页的类；{@link MixedPlatformDemoInstaller} 换成允许混合平台的版本。 */
    protected Class<? extends NodesPage> nodesPage() {
        return NodesPage.class;
    }

    public static class DemoWelcomePage extends WelcomePage {
        @Override
        public void init() {
            setMessage("本向导将安装 Demo Server。");
            enableFinish(false, false);
        }
    }

    public static class DemoLicensePage extends LicensePage {
        @Override
        public void init() {
            setLicenseText("Demo License\n\n随便用。");
        }
    }

    public static class DemoReadmePage extends ReadmePage {
        @Override
        public void init() {
            setTitle("安装须知");
            setText("需要 1 GB 磁盘空间。");
        }
    }

    public static class DemoTargetPage extends SelectSoftwareTargetPage {
        @Override
        public void init() {
            setDefaultTargetDirectory("/opt/demo");
        }

        @Override
        public Result checkUid(Host host) {
            return host.isRoot() ? Result.warn("以 root 运行：服务将以 root 身份注册") : Result.ok();
        }

        @Override
        public Result checkAccess(Host host, String dir) {
            Result r = super.checkAccess(host, dir);
            if (!r.isOk()) {
                return r;
            }
            return dir.contains(" ") ? Result.error(DIR, "路径不能包含空格") : Result.ok();
        }

        @Override
        public boolean onNext() {
            String marker = getTargetDirectory() + "/.installed";
            for (Host h : hosts()) {
                if (h.exists(marker)) {
                    return confirm("该目录已安装过 Demo Server，将覆盖程序文件（数据不受影响）。继续？");
                }
            }
            return true;
        }
    }

    public static class DemoTypePage extends InstallTypePage {
        @Override
        public void init() {
            addType("typical", "典型：服务端 + 文档", "server", "docs");
            addType("minimal", "最小：只装服务端", "server");
            addCustomType("自定义");
        }
    }

    public static class DemoSettingsPage extends FormPage {
        @Override
        public void init() {
            setTitle(msg("demo.settings.title"));           // 文字来自 i18n/messages*.properties
            addPortField("demo.port").defaultValue(7000);    // 标签取 demo.port.label，说明取 demo.port.help
            addCheckbox("demo.tls");
            addFileField("demo.certFile").visibleWhen(v -> v.getBool("demo.tls"));
        }

        @Override
        public Result validate() {
            return getInt("demo.port") == 22 ? Result.error("demo.port", msg("demo.port.ssh")) : Result.ok();
        }
    }

    public static class DemoCheckPage extends SystemCheckPage {
        @Override
        public void init() {
            addCheck(Checks.portFree("demo.port"));
            addCheck(Checks.diskSpace("install.dir", "1GB"));
            addCheck(Checks.memory("8GB"));
        }
    }

    public static class DemoInstallPage extends InstallPage {
        @Override
        public void init() {
            addAction(InstallFilesAction.class);
            addAction(DemoConfig.class);
            addAction(InitDataAction.class);
            addAction(DemoService.class);
        }
    }

    public static class DemoConfig extends RenderTemplateAction {
        @Override
        public void init() {
            setTemplate("demo/demo.conf.tmpl", "conf/demo.conf");
        }
    }

    /** 自定义动作：第一次安装时初始化数据目录。 */
    public static class InitDataAction extends InstallAction {
        @Override
        public void init() {
            setDisplayName("初始化数据");
        }

        @Override
        public void execute(ActionContext ctx) {
            if (ctx.exists("${data.dir}/catalog")) {
                ctx.log("已有数据，跳过初始化");
                return;
            }
            ctx.writeText("${data.dir}/catalog", "v1");
        }
    }

    public static class DemoService extends ServiceAction {
        @Override
        public void init() {
            setServiceName("demo-server");
            setDescription("Demo Server");
            setCommand("${installDir}/bin/demo", "--port", "${demo.port}");
            setWaitForPort("demo.port", Duration.ofSeconds(1));
        }

        @Override
        public boolean isEnabled() {
            return isComponentSelected("server");
        }
    }

    public static class DemoFinishPage extends FinishPage {
        @Override
        public void init() {
            setSuccessMessage("安装完成，服务端口 ${demo.port}。");
        }
    }
}
