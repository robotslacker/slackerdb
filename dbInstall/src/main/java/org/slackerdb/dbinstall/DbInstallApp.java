package org.slackerdb.dbinstall;

import org.slackerdb.dbinstall.pages.AddNodesPage;
import org.slackerdb.dbinstall.pages.ConsolePage;
import org.slackerdb.dbinstall.pages.DatabasePage;
import org.slackerdb.dbinstall.pages.DbCheckPage;
import org.slackerdb.dbinstall.pages.DbComponentsPage;
import org.slackerdb.dbinstall.pages.DbFinishPage;
import org.slackerdb.dbinstall.pages.DbInstallPage;
import org.slackerdb.dbinstall.pages.DbNodesPage;
import org.slackerdb.dbinstall.pages.DbServerPage;
import org.slackerdb.dbinstall.pages.DbSummaryPage;
import org.slackerdb.dbinstall.pages.DbTargetPage;
import org.slackerdb.dbinstall.pages.DbWelcomePage;
import org.slackerdb.dbinstall.pages.DeploymentInfoPage;
import org.slackerdb.dbinstall.pages.OperationPage;
import org.slackerdb.dbinstall.pages.ProxyPage;
import org.slackerdb.dbinstall.pages.RemoveNodesPage;
import org.slackerdb.dbinstall.pages.SharedStoragePage;
import org.slackerdb.installer.DeploymentModePage;
import org.slackerdb.installer.InstallerApp;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * SlackerDB 安装器（docs/DBINSTALL-DESIGN.md）。同一个程序完成全新安装和之后的全部管理操作，
 * 由响应文件的 {@code operation} 决定（D2）：
 *
 * <pre>
 * 欢迎 → 操作 → 部署模式 → 节点 → 程序目录 → 组件 → 共享存储 → 控制台
 *      → 当前部署 → 添加节点 / 移除节点 → 数据库 → 实例设置 → 代理
 *      → 系统检查 → 摘要 → 执行 → 完成
 * </pre>
 *
 * 每页按操作决定是否显示。
 */
public class DbInstallApp extends InstallerApp {

    public static void main(String[] args) {
        launch(DbInstallApp.class, args);
    }

    @Override
    public void configure() {
        setProductId("slackerdb");
        setProductName("SlackerDB");
        setVersion(version());
        setComponentsResource("components.yaml");

        addWelcomePage(DbWelcomePage.class);
        addPage(OperationPage.class);
        addDeploymentModePage(DeploymentModePage.class);
        addNodesPage(DbNodesPage.class);
        addSelectSoftwareTargetPage(DbTargetPage.class);
        addComponentsPage(DbComponentsPage.class);
        addPage(SharedStoragePage.class);
        addPage(ConsolePage.class);
        addPage(DeploymentInfoPage.class);
        addPage(AddNodesPage.class);
        addPage(RemoveNodesPage.class);
        addPage(DatabasePage.class);
        addPage(DbServerPage.class);
        addPage(ProxyPage.class);
        addSystemCheckPage(DbCheckPage.class);
        addSummaryPage(DbSummaryPage.class);
        addInstallPage(DbInstallPage.class);
        addFinishPage(DbFinishPage.class);
    }

    /** 安装器版本：构建时写入 dbinstall.properties（与产品版本一致）。 */
    static String version() {
        try (InputStream in = DbInstallApp.class.getClassLoader().getResourceAsStream("dbinstall.properties")) {
            if (in != null) {
                Properties p = new Properties();
                p.load(in);
                String v = p.getProperty("version");
                if (v != null && !v.isBlank() && !v.startsWith("${")) {
                    return v.trim();
                }
            }
        } catch (IOException ignored) {
            // 用缺省值
        }
        return "dev";
    }
}
