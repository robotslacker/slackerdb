package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.config.Templates;

import java.util.List;

/**
 * 许可协议页：显示协议全文，必须勾选“接受”才能继续。变量：{@code license.accepted}（响应文件中写 true）。
 *
 * <pre>
 * public class MyLicensePage extends LicensePage {
 *     public void init() { setLicenseResource("LICENSE.txt"); }
 * }
 * </pre>
 */
public class LicensePage extends InstallerPage {

    public static final String ACCEPTED = "license.accepted";

    private String text;
    private String resource;

    public LicensePage() {
        setMessage(I18n.t("page.license.message"));
        addCheckbox(ACCEPTED, I18n.t("page.license.accept")).help(I18n.t("page.license.acceptHelp"));
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.license.title");
    }

    /** 协议文本（classpath 资源，UTF-8）。英文界面时优先使用同名的 {@code _en} 文件（如 {@code LICENSE_en.txt}）。 */
    protected final void setLicenseResource(String resource) {
        this.resource = resource;
    }

    protected final void setLicenseText(String text) {
        this.text = text;
    }

    public final String getLicenseText() {
        if (text == null && resource != null) {
            ClassLoader loader = flow().runtime().resourceLoader();
            text = Templates.load(loader, I18n.localizedResource(loader, resource));
        }
        return text == null ? I18n.t("page.license.noText") : text;
    }

    @Override
    public List<Result> frameworkChecks() {
        return getBool(ACCEPTED) ? List.of()
                : List.of(Result.error(ACCEPTED, I18n.t("page.license.required")));
    }
}
