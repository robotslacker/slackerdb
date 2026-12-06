package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 安装类型页：典型 / 最小 / 自定义……每种类型对应一组组件。选择“自定义”时才显示组件页。
 * 变量：{@code install.type}。
 *
 * <pre>
 * public class MyTypePage extends InstallTypePage {
 *     public void init() {
 *         addType("typical", "典型：服务器 + 控制台", "server", "console");
 *         addType("minimal", "最小：只装服务器", "server");
 *         addCustomType("自定义：自己选择组件");
 *     }
 * }
 * </pre>
 */
public class InstallTypePage extends InstallerPage {

    public static final String TYPE = "install.type";
    public static final String CUSTOM = "custom";

    private final Field type;
    private final Map<String, List<String>> presets = new LinkedHashMap<>();

    public InstallTypePage() {
        setMessage(I18n.t("page.type.message"));
        type = addChoice(TYPE, I18n.t("page.type.field"));
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.type.title");
    }

    /** 增加一种类型；第一种是默认选项。 */
    protected final void addType(String value, String label, String... components) {
        type.choice(value, label);
        presets.put(value, List.of(components));
        if (type.getDefaultValue() == null) {
            type.defaultValue(value);
        }
    }

    /** 增加“自定义”：选择它时显示组件页。 */
    protected final void addCustomType(String label) {
        type.choice(CUSTOM, label);
        if (type.getDefaultValue() == null) {
            type.defaultValue(CUSTOM);
        }
    }

    public final boolean isCustom() {
        return CUSTOM.equals(getString(TYPE));
    }

    /** 所选类型的组件；自定义时为 null。 */
    public final List<String> getSelectedComponents() {
        String t = getString(TYPE);
        return t == null || CUSTOM.equals(t) ? null : presets.get(t);
    }

    @Override
    public boolean isVisible() {
        return !type.getChoices().isEmpty();
    }
}
