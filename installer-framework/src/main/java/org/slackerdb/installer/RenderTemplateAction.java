package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 用 classpath 上的模板生成文件（如配置文件），模板里用 {@code ${变量}} 引用安装变量。
 *
 * <pre>
 * public class DbConfigAction extends RenderTemplateAction {
 *     public void init() {
 *         setTemplate("templates/server.conf.tmpl", "conf/server.conf");
 *         putVariable("memoryLimit", getString("db.memoryLimit").toLowerCase());
 *     }
 * }
 * </pre>
 *
 * <p>默认覆盖已有文件；{@code setOverwrite(false)} 时已存在就保留（保护用户改过的配置）。</p>
 */
public class RenderTemplateAction extends InstallAction {

    private String template;
    private String destination;
    private boolean overwrite = true;
    private final Map<String, Object> extra = new LinkedHashMap<>();

    /**
     * @param template    classpath 资源名
     * @param destination 目标路径，可以相对安装目录
     */
    protected final void setTemplate(String template, String destination) {
        this.template = template;
        this.destination = destination;
    }

    protected final void setOverwrite(boolean overwrite) {
        this.overwrite = overwrite;
    }

    /** 额外的模板变量（覆盖同名安装变量）。 */
    protected final void putVariable(String name, Object value) {
        extra.put(name, value);
    }

    @Override
    public String describe() {
        return super.describe().equals(getId()) && destination != null ? I18n.t("action.template.describe", destination) : super.describe();
    }

    @Override
    public void execute(ActionContext ctx) {
        if (template == null) {
            throw new IllegalStateException(I18n.t("action.template.noTemplate", getId()));
        }
        Map<String, Object> vars = ctx.templateVars();
        vars.putAll(extra);
        String content = org.slackerdb.installer.internal.config.Templates.render(
                org.slackerdb.installer.internal.config.Templates.load(getClass().getClassLoader(), template), vars);
        if (overwrite) {
            ctx.writeText(destination, content);
            ctx.log(I18n.t("action.generated", ctx.expand(destination)));
        } else if (ctx.writeTextIfAbsent(destination, content)) {
            ctx.log(I18n.t("action.generated", ctx.expand(destination)));
        } else {
            ctx.log(I18n.t("action.keptExisting", ctx.expand(destination)));
        }
    }
}
