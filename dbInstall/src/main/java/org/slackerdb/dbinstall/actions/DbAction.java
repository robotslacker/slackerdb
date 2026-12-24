package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.dbinstall.model.Parameters;
import org.slackerdb.dbinstall.model.SharedSettings;
import org.slackerdb.dbinstall.model.SiloSettings;
import org.slackerdb.installer.ActionContext;
import org.slackerdb.installer.InstallAction;

/** dbInstall 动作的公共部分：当前操作、节点布局、共享存储设置。 */
public abstract class DbAction extends InstallAction {

    protected final Operation operation() {
        return Operation.of(getString(Keys.OPERATION));
    }

    protected static NodeLayout layout(ActionContext ctx) {
        return new NodeLayout(ctx.installDir(), ctx.isWindows());
    }

    /** 当前节点使用的共享存储设置：部署 silo 时，endpoint 是这个节点要用的那个 silo 节点。 */
    protected final SharedSettings shared(ActionContext ctx) {
        return SharedSettings.fromVars(this::getString).on(silo(), ctx.node());
    }

    /** 没有选择部署 silo 时为 null。 */
    protected final SiloSettings silo() {
        return SiloSettings.fromVars(this::getString, this::getNodeDirs);
    }

    protected final Parameters catalog() {
        return Parameters.defaults();
    }
}
