package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.component.ComponentDef;
import org.slackerdb.installer.internal.component.ComponentManifest;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 组件页：按组件清单（classpath 上的 {@code components.yaml}）显示可选组件，处理必选与依赖，显示大小。
 * 变量：{@code install.components}。
 *
 * <p>没有组件清单时不显示；有 {@link InstallTypePage} 且没有选“自定义”时也不显示。</p>
 */
public class ComponentsPage extends InstallerPage {

    public static final String COMPONENTS = "install.components";

    private final Field components;

    public ComponentsPage() {
        setMessage(I18n.t("page.components.message"));
        components = addListField(COMPONENTS, I18n.t("page.components.field"));
        components.defaultValue(flow().defaultComponents(null));
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.components.title");
    }

    /** 默认选中的组件（不调用时全选）。 */
    protected final void setDefaultSelected(String... ids) {
        components.defaultValue(List.of(ids));
    }

    @Override
    public boolean isVisible() {
        if (flow().runtime().components().isEmpty()) {
            return false;
        }
        InstallTypePage t = flow().page(InstallTypePage.class);
        return t == null || !flow().isVisible(t) || t.isCustom();
    }

    @Override
    public Result validate() {
        ComponentManifest m = flow().runtime().components();
        List<String> sel = getList(COMPONENTS);
        for (String id : sel) {
            if (m.find(id).isEmpty()) {
                return Result.error(COMPONENTS, I18n.t("page.components.unknown", id));
            }
        }
        Set<String> withRequired = new LinkedHashSet<>(sel);
        for (ComponentDef c : m.components()) {
            if (c.isRequired() && !c.isGroup()) {
                withRequired.add(c.getId());
            }
        }
        List<String> closed = new ArrayList<>(m.closure(withRequired, null));
        if (!closed.equals(sel)) {
            set(COMPONENTS, closed);
        }
        return Result.ok();
    }
}
