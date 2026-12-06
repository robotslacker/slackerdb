package org.slackerdb.installer.framework.ui;

import org.slackerdb.installer.framework.response.ActionSpec;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * 某个动作的 Web 向导：页面的顺序与显示条件（F-WEB-03）。
 *
 * <pre>
 * registry.wizard("install", Wizard.create()
 *     .page(StandardPages.deploymentMode())
 *     .page(StandardPages.nodes(), spec -&gt; spec.getDeployment().isCluster())
 *     .page(StandardPages.components())
 *     .page(StandardPages.installDir())
 *     .page(new DemoPortPage()));
 * </pre>
 *
 * <p>框架在最后自动追加“环境检查”和“摘要”两页；执行与完成页由框架提供，不属于向导。</p>
 */
public final class Wizard {

    private record Entry(WizardPage page, Predicate<ActionSpec> when) {
    }

    private final List<Entry> entries = new ArrayList<>();
    private boolean checksPage = true;
    private final WizardPage checks = StandardPages.checks();
    private final WizardPage summary = StandardPages.summary();

    public static Wizard create() {
        return new Wizard();
    }

    public Wizard page(WizardPage page) {
        return page(page, s -> true);
    }

    /** 只在条件成立时显示的页面（条件随用户输入实时生效）。 */
    public Wizard page(WizardPage page, Predicate<ActionSpec> when) {
        entries.add(new Entry(page, when));
        return this;
    }

    /** 不追加“环境检查”页（不需要连接节点的动作）。 */
    public Wizard withoutChecksPage() {
        this.checksPage = false;
        return this;
    }

    /** 当前模型下可见的全部页面（含自动追加的页面）。 */
    public List<WizardPage> visiblePages(ActionSpec spec) {
        List<WizardPage> out = new ArrayList<>();
        for (Entry e : entries) {
            boolean show;
            try {
                show = e.when().test(spec);
            } catch (RuntimeException ex) {
                show = false;
            }
            if (show) {
                out.add(e.page());
            }
        }
        if (checksPage) {
            out.add(checks);
        }
        out.add(summary);
        return out;
    }

    /** 某个响应文件路径由哪一页负责（没有页面负责时为 -1）。 */
    public int pageOwning(ActionSpec spec, String path) {
        List<WizardPage> pages = visiblePages(spec);
        for (int i = 0; i < pages.size(); i++) {
            if (pages.get(i).owns(path)) {
                return i;
            }
        }
        return -1;
    }
}
