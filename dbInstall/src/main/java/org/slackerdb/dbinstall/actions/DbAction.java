package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.dbinstall.model.Parameters;
import org.slackerdb.dbinstall.model.SharedSettings;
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

    protected final SharedSettings shared() {
        return SharedSettings.fromVars(this::getString);
    }

    protected final Parameters catalog() {
        return Parameters.defaults();
    }
}
