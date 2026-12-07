package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.installer.ActionContext;

/** 建好节点上的固定目录（databases/、node/、logs/），给 bin/*.sh 加上执行权限。 */
public class PrepareNodeAction extends DbAction {

    @Override
    public void init() {
        setDisplayName(msg("action.prepare.name"));
    }

    @Override
    public boolean isEnabled() {
        return operation().installsProgram();
    }

    @Override
    public void execute(ActionContext ctx) {
        NodeLayout l = layout(ctx);
        ctx.mkdirs(l.databasesDir());
        ctx.mkdirs(l.path("node"));
        ctx.mkdirs(l.path("logs"));
        if (!ctx.isWindows()) {
            for (String f : ctx.list(l.path("bin"))) {
                if (f.endsWith(".sh")) {
                    ctx.tryExec("chmod", "755", l.path("bin/" + f));
                }
            }
            if (ctx.exists(l.java())) {
                ctx.tryExec("chmod", "-R", "u+x", l.path("jdk/bin"));
            }
        }
    }
}
