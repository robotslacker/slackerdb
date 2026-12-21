package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
/**
 * 欢迎页：显示产品名称、版本和一段说明；可以从响应文件继续（加载后自动跳到第一个需要补填的页面）。
 *
 * <pre>
 * public class MyWelcomePage extends WelcomePage {
 *     public void init() {
 *         setMessage("本向导将安装 Demo Server。");
 *         setAllowLoadResponseFile(true);
 *     }
 * }
 * </pre>
 */
public class WelcomePage extends InstallerPage {

    private boolean allowLoadResponseFile = true;

    public WelcomePage() {
        setMessage(I18n.t("page.welcome.message", getProductName(), getVersion()));
        enablePrev(false, false);
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.welcome.title");
    }

    /** 是否显示“从响应文件继续”（默认显示）。 */
    protected final void setAllowLoadResponseFile(boolean allow) {
        this.allowLoadResponseFile = allow;
    }

    public final boolean isAllowLoadResponseFile() {
        return allowLoadResponseFile;
    }

    private boolean allowUninstall = true;

    /** Web 向导的欢迎页是否提供“卸载已有的安装”入口（默认提供；终端卸载用 {@code --uninstall}，不受影响）。 */
    protected final void setAllowUninstall(boolean allow) {
        this.allowUninstall = allow;
    }

    public final boolean isAllowUninstall() {
        return allowUninstall;
    }
}
