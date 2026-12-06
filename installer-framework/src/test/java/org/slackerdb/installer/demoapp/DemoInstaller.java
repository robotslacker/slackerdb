package org.slackerdb.installer.demoapp;

import org.slackerdb.installer.framework.Installer;
import org.slackerdb.installer.framework.InstallerApplication;
import org.slackerdb.installer.framework.ProductInfo;
import org.slackerdb.installer.framework.Registry;
import org.slackerdb.installer.framework.ui.StandardPages;
import org.slackerdb.installer.framework.ui.Wizard;

/** 用框架写的最小安装程序：一个动作、一个自定义向导页。开发手册中的示例就是它。 */
public class DemoInstaller extends InstallerApplication {

    public static void main(String[] args) {
        Installer.launch(new DemoInstaller(), args);
    }

    @Override
    public ProductInfo product() {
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
    }
}
