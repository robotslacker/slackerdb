package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.config.Templates;

/**
 * 说明页：显示一段只读文字，如安装前须知、发行说明、系统要求。
 *
 * <pre>
 * public class ReleaseNotesPage extends ReadmePage {
 *     public void init() { setTitle("发行说明"); setTextResource("RELEASE-NOTES.txt"); }
 * }
 * </pre>
 */
public class ReadmePage extends InstallerPage {

    private String text;
    private String resource;

    @Override
    protected String defaultTitle() {
        return I18n.t("page.readme.title");
    }

    protected final void setText(String text) {
        this.text = text;
    }

    /** 文本（classpath 资源，UTF-8）。英文界面时优先使用同名的 {@code _en} 文件（如 {@code LICENSE_en.txt}）。 */
    protected final void setTextResource(String resource) {
        this.resource = resource;
    }

    public final String getText() {
        if (text == null && resource != null) {
            ClassLoader loader = flow().runtime().resourceLoader();
            text = Templates.load(loader, I18n.localizedResource(loader, resource));
        }
        return text == null ? "" : text;
    }
}
