package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
/**
 * 部署方式页：本机，或通过 SSH 安装到多台节点（集群；节点可以是 Linux 或 Windows 10+）。
 * 变量：{@code install.mode}（local / cluster）。
 *
 * <p>不加这一页、或 {@code setAllowCluster(false)} 时就是本机安装。</p>
 */
public class DeploymentModePage extends InstallerPage {

    public static final String MODE = "install.mode";

    private boolean allowCluster = true;
    private final Field mode;

    public DeploymentModePage() {
        setMessage(I18n.t("page.mode.message"));
        mode = addChoice(MODE, I18n.t("page.mode.field"))
                .choice("local", I18n.t("page.mode.local"))
                .choice("cluster", I18n.t("page.mode.cluster"))
                .defaultValue("local");
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.mode.title");
    }

    /** 默认选项：{@code local} 或 {@code cluster}。 */
    protected final void setDefaultMode(String value) {
        mode.defaultValue(value);
    }

    /** 不允许集群时本页不显示。 */
    protected final void setAllowCluster(boolean allow) {
        this.allowCluster = allow;
    }

    @Override
    public boolean isVisible() {
        return allowCluster;
    }
}
