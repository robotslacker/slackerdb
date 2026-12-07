package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.Inventory;
import org.slackerdb.installer.ActionContext;

import java.util.List;

/** dropDatabase：注销服务、配置移到 .dropped/；数据（本地目录、共享存储、元数据库）全部保留。 */
public class DropDatabaseAction extends DbAction {

    @Override
    public void init() {
        setId("DropDatabase");
        setDisplayName(msg("action.drop.name"));
    }

    @Override
    public boolean isEnabled() {
        return operation() == Operation.DROP_DATABASE;
    }

    @Override
    public void execute(ActionContext ctx) {
        String name = getString(Keys.DB_NAME);
        Instance have = Inventory.read(ctx).get(name);
        if (have == null) {
            ctx.log(msg("action.db.notHere", name, ctx.node()));
            return;
        }
        InstanceOps.drop(ctx, have);
        InstanceOps.syncDesk(ctx, List.of(name));
    }
}
