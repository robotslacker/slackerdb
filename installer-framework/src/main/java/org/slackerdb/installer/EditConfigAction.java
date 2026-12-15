package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.config.KvConf;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 修改 {@code key=value} 格式的配置文件中的若干项，保留其余内容、注释和顺序；文件不存在时新建。
 *
 * <pre>
 * public class DbPortConfig extends EditConfigAction {
 *     public void init() {
 *         setFile("conf/server.conf");
 *         put("port", "${db.port}");
 *         put("data_dir", "${db.dataDir}");
 *     }
 * }
 * </pre>
 */
public class EditConfigAction extends InstallAction {

    private String file;
    private final Map<String, String> changes = new LinkedHashMap<>();

    /** 配置文件路径，可以相对安装目录。 */
    protected final void setFile(String file) {
        this.file = file;
    }

    /** 设置一项；值中可以用 {@code ${变量}}。 */
    protected final void put(String key, String value) {
        changes.put(key, value);
    }

    @Override
    public String describe() {
        return super.describe().equals(getId()) && file != null ? I18n.t("action.editConfig.describe", file) : super.describe();
    }

    @Override
    public void execute(ActionContext ctx) {
        if (file == null) {
            throw new IllegalStateException(I18n.t("action.editConfig.noFile", getId()));
        }
        String path = abs(ctx);
        KvConf conf = ctx.exists(path) ? KvConf.parse(ctx.readText(path)) : KvConf.empty();
        Map<String, String> expanded = new LinkedHashMap<>();
        changes.forEach((k, v) -> expanded.put(k, ctx.expand(v)));
        conf.setAll(expanded);
        ctx.writeText(path, conf.render());
        ctx.log(I18n.t("action.updated", path));
    }

    private String abs(ActionContext ctx) {
        String p = ctx.expand(file);
        return org.slackerdb.installer.internal.target.TargetPaths.isAbsolute(p) ? p : ctx.path(p);
    }
}
