package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.Inventory;
import org.slackerdb.installer.ActionContext;

import java.util.List;

/** alterDatabase：修改实例配置，不重启服务（完成页给出重启命令）。 */
public class AlterDatabaseAction extends DbAction {

    @Override
    public void init() {
        setId("AlterDatabase");
        setDisplayName(msg("action.alter.name"));
    }

    @Override
    public boolean isEnabled() {
        return operation() == Operation.ALTER_DATABASE;
    }

    @Override
    public void execute(ActionContext ctx) {
        String name = getString(Keys.DB_NAME);
        Instance have = Inventory.read(ctx).get(name);
        if (have == null) {
            ctx.log(msg("action.db.notHere", name, ctx.node()));
            return;
        }
        Instance want = Instance.fromVars(this::getString, catalog(), have.type());
        if (InstanceOps.alter(ctx, have, want, shared(ctx))) {
            ctx.warn(msg("action.alter.restart", name));
        }
        InstanceOps.syncDesk(ctx, List.of());
    }
}
